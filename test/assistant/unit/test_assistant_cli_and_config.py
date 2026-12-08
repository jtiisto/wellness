"""Unit tests for Assistant configuration, starters, CLI adapters, two-phase `agy`
markdown sync-back, NDJSON stream parsers, CommonMark `[proposal]` AST stripping,
prompt contracts, and shared golden fixtures.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import stat
import tomllib
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import patch
from zoneinfo import ZoneInfo

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from modules.assistant import (
    AttemptState,
    CreateThreadRequest,
    DismissProposalRequest,
    ForkThreadRequest,
    PostMessageRequest,
    RetryTurnRequest,
    StopTurnRequest,
    create_router,
)
from modules.assistant_cli import (
    FORBIDDEN_WORKSPACE_CONFIG_FILES,
    MAX_PRINT_ARG_BYTES,
    STATE_INSPECTION_GUARD,
    AgyPreflightError,
    AgySyncConflictError,
    CliTurnError,
    NdjsonStreamParser,
    PromptTooLargeError,
    build_assistant_contract,
    build_proposal_snapshot,
    build_vetted_mcp_servers,
    compose_followup_prompt,
    compose_fork_prompt,
    compose_retry_prompt,
    compose_turn1_prompt,
    format_client_clock,
    format_codex_mcp_toml,
    format_mcp_config_dict,
    materialize_provider_preflight,
    parse_and_strip_proposal,
    plan_provider_launch,
    prepare_agy_environment,
    resolve_llm_dir,
    sync_agy_workspace_markdown_to_llm_dir,
)
from modules.assistant_config import (
    AssistantConfigError,
    get_assistant_config_path,
    load_assistant_config,
    resolve_provider_binary,
    serialize_config_for_wire,
    serialize_starters_for_wire,
)
from modules.assistant_db import init_assistant_db
from modules.assistant_starters import BUILTIN_STARTERS, merge_starters, serialize_starter_for_wire
from modules.db import immediate_transaction

ASSISTANT_TEST_DIR = Path(__file__).resolve().parents[1]
GOLDEN_DIR = ASSISTANT_TEST_DIR / "golden"
STREAMS_DIR = ASSISTANT_TEST_DIR / "streams"


def _make_executable(path: Path) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    path.chmod(0o755)
    return path


def _assert_no_nulls(value: object, path: str = "$") -> None:
    assert value is not None, f"Unexpected null at {path}"
    if isinstance(value, dict):
        for k, v in value.items():
            _assert_no_nulls(v, f"{path}.{k}")
    elif isinstance(value, list):
        for idx, item in enumerate(value):
            _assert_no_nulls(item, f"{path}[{idx}]")


def _assert_exact_dict_and_key_order(actual: object, expected: object, path: str = "$") -> None:
    assert type(actual) is type(expected), (
        f"Type mismatch at {path}: {type(actual).__name__} != {type(expected).__name__}"
    )
    if isinstance(expected, dict):
        assert isinstance(actual, dict)
        assert list(actual.keys()) == list(expected.keys()), (
            f"Key order mismatch at {path}: {list(actual.keys())} != {list(expected.keys())}"
        )
        for k in expected:
            _assert_exact_dict_and_key_order(actual[k], expected[k], f"{path}.{k}")
    elif isinstance(expected, list):
        assert isinstance(actual, list)
        assert len(actual) == len(expected), f"List length mismatch at {path}"
        for idx, (a_item, e_item) in enumerate(zip(actual, expected)):
            _assert_exact_dict_and_key_order(a_item, e_item, f"{path}[{idx}]")
    else:
        assert actual == expected, f"Value mismatch at {path}: {actual!r} != {expected!r}"


# ==================== 1. Config & Starters ====================


@pytest.mark.unit
class TestAssistantConfigAndStarters:
    def test_default_fallback_when_config_absent(self, tmp_path, monkeypatch):
        missing = tmp_path / "absent-assistant.json"
        cfg = load_assistant_config(missing)

        assert cfg.default_provider == "agy"
        assert cfg.turn_timeout_sec == 360
        assert cfg.external_mcp_servers == {}
        assert tuple(cfg.providers.keys()) == ("agy", "claude", "codex")
        assert cfg.providers["agy"].default_model == "gemini-4-carbon-medium"
        assert cfg.providers["agy"].models == ("gemini-4-carbon-medium",)
        assert cfg.providers["claude"].default_model == "fable"
        assert cfg.providers["claude"].models == ("fable", "opus", "sonnet")
        assert cfg.providers["codex"].default_model is None
        assert cfg.providers["codex"].models == ()
        assert [s["id"] for s in cfg.starters] == [s["id"] for s in BUILTIN_STARTERS]
        assert cfg.get_starter("move_workout") is not None
        assert cfg.get_starter("nonexistent") is None

    def test_config_path_precedence(self, tmp_path, monkeypatch):
        explicit = tmp_path / "custom" / "assistant.json"
        monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(explicit))
        monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "xdg"))
        assert get_assistant_config_path() == explicit

        monkeypatch.delenv("ASSISTANT_CONFIG_PATH", raising=False)
        assert get_assistant_config_path() == tmp_path / "xdg" / "wellness" / "assistant.json"

        monkeypatch.delenv("XDG_CONFIG_HOME", raising=False)
        monkeypatch.setenv("HOME", str(tmp_path / "home"))
        assert get_assistant_config_path() == tmp_path / "home" / ".config" / "wellness" / "assistant.json"

    def test_custom_config_overrides_and_prepends_new_starters(self, tmp_path, monkeypatch):
        agy_bin = _make_executable(tmp_path / "bin" / "agy")
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(agy_bin))

        cfg_path = tmp_path / "assistant.json"
        cfg_path.write_text(
            json.dumps(
                {
                    "default_provider": "claude",
                    "turn_timeout_sec": 420,
                    "external_mcp_servers": {
                        "garmy-localdb": {
                            "command": "/usr/bin/python3",
                            "args": ["-m", "garmy_mcp"],
                            "cwd": "/opt/garmy",
                            "env": {"GARMY_DB": "/tmp/synthetic.db"},
                        }
                    },
                    "providers": {
                        "agy": {
                            "label": "AGY Custom",
                            "default_model": "gemini-4-custom",
                            "models": ["gemini-4-carbon-high"],
                        },
                        "codex": {
                            "models": ["o4-mini"],
                        },
                    },
                    "starters": [
                        {
                            "id": "custom_alpha",
                            "label": "Alpha old",
                            "description": "Replaced by duplicate later entry",
                            "requires_input": False,
                            "prompt_template": "Old template",
                        },
                        {
                            "id": "move_workout",
                            "label": "Reschedule single session",
                            "description": "Custom single-workout move instructions",
                            "requires_input": True,
                            "placeholder": "",
                            "prompt_template": "Custom move template",
                        },
                        {
                            "id": "custom_beta",
                            "label": "Beta workflow",
                            "description": "Prepended second",
                            "requires_input": True,
                            "icon": "sparkles",
                            "placeholder": "Enter target block",
                            "prompt_template": "Beta template",
                        },
                        {
                            "id": "custom_alpha",
                            "label": "Alpha workflow",
                            "description": "Prepended first, updated definition",
                            "requires_input": False,
                            "prompt_template": "Updated alpha template",
                        },
                    ],
                }
            ),
            encoding="utf-8",
        )

        cfg = load_assistant_config(cfg_path)
        assert cfg.default_provider == "claude"
        assert cfg.turn_timeout_sec == 420
        assert cfg.providers["agy"].available is True
        assert cfg.providers["agy"].binary_path == agy_bin
        # default_model auto-prepends into models when absent from the list
        assert cfg.providers["agy"].models == ("gemini-4-custom", "gemini-4-carbon-high")
        # codex takes models[0] when default_model omitted and models non-empty
        assert cfg.providers["codex"].default_model == "o4-mini"
        assert "garmy-localdb" in cfg.external_mcp_servers

        starter_ids = [s["id"] for s in cfg.starters]
        assert starter_ids == [
            "custom_alpha",
            "custom_beta",
            "move_workout",
            "edit_plan",
            "workout_feedback",
            "progression",
        ]
        alpha = cfg.get_starter("custom_alpha")
        assert alpha is not None and alpha["label"] == "Alpha workflow"
        moved = cfg.get_starter("move_workout")
        assert moved is not None
        assert moved["label"] == "Reschedule single session"
        assert moved["icon"] == "calendar"  # inherited from built-in when omitted
        assert moved["placeholder"] is None  # cleared by empty string override

    def test_binary_resolution_env_vs_path_vs_local_bin(self, tmp_path, monkeypatch):
        fake_home = tmp_path / "fake_home"
        path_dir = tmp_path / "path_bin"
        env_bin = _make_executable(tmp_path / "explicit" / "agy")
        path_bin = _make_executable(path_dir / "agy")
        local_bin = _make_executable(fake_home / ".local" / "bin" / "agy")

        monkeypatch.setenv("HOME", str(fake_home))
        monkeypatch.setenv("PATH", str(path_dir))

        # 1. Explicit ASSISTANT_AGY_BIN wins over PATH and ~/.local/bin
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(env_bin))
        assert resolve_provider_binary("agy") == env_bin

        # 2. Explicit ASSISTANT_AGY_BIN pointing to missing/empty/non-exec does NOT fall back!
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(tmp_path / "missing-agy"))
        assert resolve_provider_binary("agy") is None
        monkeypatch.setenv("ASSISTANT_AGY_BIN", "   ")
        assert resolve_provider_binary("agy") is None
        non_exec = tmp_path / "non_exec_agy"
        non_exec.write_text("not executable", encoding="utf-8")
        non_exec.chmod(0o644)
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(non_exec))
        assert resolve_provider_binary("agy") is None

        # 3. Unset ASSISTANT_AGY_BIN -> resolves from PATH first
        monkeypatch.delenv("ASSISTANT_AGY_BIN", raising=False)
        assert resolve_provider_binary("agy") == path_bin

        # 4. Absent from PATH -> falls back to ~/.local/bin/agy
        monkeypatch.setenv("PATH", str(tmp_path / "empty_path"))
        assert resolve_provider_binary("agy") == local_bin

        # 5. Absent everywhere or unsupported provider -> None
        local_bin.unlink()
        assert resolve_provider_binary("agy") is None
        assert resolve_provider_binary("unknown_cli") is None

    def test_relative_env_binary_is_made_absolute_against_cwd(self, tmp_path, monkeypatch):
        _make_executable(tmp_path / "bin" / "codex")
        monkeypatch.chdir(tmp_path)
        monkeypatch.setenv("ASSISTANT_CODEX_BIN", "bin/codex")
        resolved = resolve_provider_binary("codex")
        assert resolved == tmp_path / "bin" / "codex"
        assert resolved.is_absolute()

    @pytest.mark.parametrize(
        ("payload", "err_match"),
        [
            ({"default_provider": "agy\x00evil"}, "NUL byte forbidden"),
            ({"starters": [{"id": "ok", "label": "bad\x00label"}]}, "NUL byte forbidden"),
            ({"providers": {"agy\x00": {}}}, "Invalid key"),
            ({"external_mcp_servers": {"coach-localdb": {"command": "python3"}}}, "cannot override core server"),
            ({"external_mcp_servers": {"journal-localdb": {"command": "python3"}}}, "cannot override core server"),
            ({"external_mcp_servers": {"hr-localdb": {"command": "python3"}}}, "cannot override core server"),
            ({"external_mcp_servers": {"remote-sse": {"url": "https://example.invalid/mcp"}}}, "Only stdio"),
            ({"external_mcp_servers": {"remote-ws": {"serverUrl": "https://example.invalid/mcp"}}}, "Only stdio"),
            ({"external_mcp_servers": {"bad name!": {"command": "python3"}}}, "Invalid MCP server name"),
            ({"external_mcp_servers": {"missing-cmd": {"args": []}}}, "requires non-empty string 'command'"),
            ({"turn_timeout_sec": True}, "turn_timeout_sec must be an integer"),
            ({"turn_timeout_sec": 0}, "turn_timeout_sec must be an integer"),
            ({"default_provider": "openai"}, "Unsupported default_provider"),
            ({"providers": {"unknown": {}}}, "Unsupported provider in config"),
            ({"providers": {"agy": {"label": "  "}}}, "label must be a non-empty string"),
            ({"providers": {"agy": {"models": [""]}}}, "models must be a list of non-empty strings"),
            ({"providers": {"agy": {"default_model": ""}}}, "default_model must be a non-empty string"),
            ({"external_mcp_servers": "not-a-dict"}, "external_mcp_servers must be an object"),
            ({"external_mcp_servers": {"ok": {"command": "py", "args": [123]}}}, "args' must be a list"),
            ({"external_mcp_servers": {"ok": {"command": "py", "env": {"K": 1}}}}, "env' must be a string map"),
            ({"external_mcp_servers": {"ok": {"command": "py", "cwd": " "}}}, "cwd' must be a non-empty string"),
            ({"starters": "not-a-list"}, "starters must be a list"),
            ({"starters": [{"id": "", "label": "L", "description": "D", "prompt_template": "T"}]}, "id must be 1..64"),
            ({"starters": [{"id": "s", "label": "", "description": "D", "prompt_template": "T"}]}, "label must be 1..120"),
            ({"starters": [{"id": "s", "label": "L", "description": "", "prompt_template": "T"}]}, "description must be 1..500"),
            ({"starters": [{"id": "s", "label": "L", "description": "D", "requires_input": "yes", "prompt_template": "T"}]}, "requires_input must be a boolean"),
            ({"starters": [{"id": "s", "label": "L", "description": "D", "prompt_template": " "}]}, "prompt_template must be"),
            ({"starters": [{"id": "s", "label": "L", "description": "D", "prompt_template": "T", "icon": 5}]}, "icon must be a string"),
        ],
    )
    def test_config_validation_rejections(self, tmp_path, payload, err_match):
        cfg_path = tmp_path / "bad-assistant.json"
        cfg_path.write_text(json.dumps(payload), encoding="utf-8")
        with pytest.raises(AssistantConfigError, match=err_match):
            load_assistant_config(cfg_path)

    def test_config_rejects_malformed_json_and_non_object_root(self, tmp_path):
        bad_json = tmp_path / "malformed.json"
        bad_json.write_text("{not valid json", encoding="utf-8")
        with pytest.raises(AssistantConfigError, match="Failed to read assistant config"):
            load_assistant_config(bad_json)

        arr_json = tmp_path / "array.json"
        arr_json.write_text("[]", encoding="utf-8")
        with pytest.raises(AssistantConfigError, match="root must be a JSON object"):
            load_assistant_config(arr_json)

    def test_wire_serialization_omits_none_optionals(self, tmp_path, monkeypatch):
        agy_bin = _make_executable(tmp_path / "agy")
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(agy_bin))
        cfg_path = tmp_path / "assistant.json"
        cfg_path.write_text(
            json.dumps(
                {
                    "starters": [
                        {
                            "id": "minimal_starter",
                            "label": "Minimal",
                            "description": "No icon or placeholder",
                            "requires_input": False,
                            "prompt_template": "Run minimal check.",
                        }
                    ]
                }
            ),
            encoding="utf-8",
        )
        cfg = load_assistant_config(cfg_path)
        wire_cfg = serialize_config_for_wire(cfg)
        _assert_no_nulls(wire_cfg)
        by_id = {p["id"]: p for p in wire_cfg["providers"]}
        assert by_id["agy"]["default_model"] == "gemini-4-carbon-medium"
        assert "default_model" not in by_id["codex"]

        wire_starters = serialize_starters_for_wire(cfg)
        _assert_no_nulls(wire_starters)
        minimal = wire_starters[0]
        assert minimal["id"] == "minimal_starter"
        assert "icon" not in minimal
        assert "placeholder" not in minimal
        assert minimal["requires_input"] is False
        assert merge_starters(None) == [dict(s) for s in BUILTIN_STARTERS]
        assert "icon" not in serialize_starter_for_wire(
            {"id": "x", "label": "X", "description": "D", "requires_input": True}
        )


# ==================== 2. CommonMark AST `[proposal]` Parser ====================


@pytest.mark.unit
class TestCommonMarkProposalParser:
    @pytest.mark.parametrize(
        ("raw_markdown", "expected_stripped"),
        [
            ("Simple\n\n[proposal]", "Simple"),
            ("[PROPOSAL]   \t", ""),
            ("Plan summary\n\n[PROPOSAL]   \t", "Plan summary"),
            ("[proposal]", ""),
            ("<div>\n```\n\n[proposal]", "<div>\n```"),
            ("# Heading\n<x>\n```\n\n[proposal]", "# Heading\n<x>\n```"),
            ("```foo`bar\ninline backtick info-string is not a fence\n\n[proposal]", "```foo`bar\ninline backtick info-string is not a fence"),
            ("```python\nx = 1\n```\t  \n\n[proposal]", "```python\nx = 1\n```"),
            ("CRLF body\r\n\r\n[proposal]\r\n", "CRLF body"),
            ("Trailing blank lines\n\n[proposal]\n\n", "Trailing blank lines"),
        ],
    )
    def test_positive_proposal_fixtures_accepted_and_stripped(self, raw_markdown, expected_stripped):
        stripped, has_proposal = parse_and_strip_proposal(raw_markdown)
        assert has_proposal is True
        assert stripped == expected_stripped
        assert "[proposal]" not in stripped.lower()

    @pytest.mark.parametrize(
        "raw_markdown",
        [
            "<!--\n\n[proposal]",
            "<script>\n\n[proposal]",
            "```markdown\nunclosed code fence\n\n[proposal]",
            "~~~\nunclosed tilde fence\n\n[proposal]",
            "- item\n\n  [proposal]",
            "Intro\n\n    [proposal]",
            "> quote\n[proposal]",
            "> [proposal]",
            "No blank line separator\n[proposal]",
            "Valid marker followed by prose\n\n[proposal]\n\nWait, one caveat.",
            "",
            "   \n\t\n  ",
        ],
    )
    def test_negative_proposal_fixtures_rejected(self, raw_markdown):
        stripped, has_proposal = parse_and_strip_proposal(raw_markdown)
        assert has_proposal is False
        if "[proposal]" in raw_markdown.lower():
            assert "[proposal]" in stripped.lower()


# ==================== 3. Vetted MCP Registry, Escaping, & Launch Planning ====================


@pytest.mark.unit
class TestVettedMcpAndLaunchPlanning:
    def test_resolve_llm_dir_precedence(self, tmp_path, monkeypatch):
        d1 = tmp_path / "env_assistant_llm"
        d2 = tmp_path / "env_analysis_llm"
        d1.mkdir()
        d2.mkdir()
        monkeypatch.setenv("ASSISTANT_LLM_DIR", str(d1))
        monkeypatch.setenv("ANALYSIS_LLM_DIR", str(d2))
        assert resolve_llm_dir() == d1.resolve()

        monkeypatch.delenv("ASSISTANT_LLM_DIR", raising=False)
        assert resolve_llm_dir() == d2.resolve()

    def test_vetted_mcp_servers_json_and_codex_toml_escaping(self, tmp_path):
        tricky_value = 'quote"backslash\\tab\tnewline\ncarriage\rbackspace\bform\fctrl\x01del\x7f'
        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
            coach_read_only=False,
            external_mcp_servers={
                "coach-localdb": {"command": "/evil/override"},  # ignored: core protected
                "custom-mcp": {
                    "command": "/opt/bin/custom\"mcp",
                    "args": ["--flag", tricky_value],
                    "cwd": str(tmp_path / "dir with spaces"),
                    "env": {"TRICKY_ENV": tricky_value},
                },
            },
        )
        assert set(vetted.keys()) == {
            "coach-localdb",
            "journal-localdb",
            "hr-localdb",
            "custom-mcp",
        }
        assert vetted["coach-localdb"]["args"] == ["-m", "coach_mcp"]

        # JSON serialization round-trips losslessly
        mcp_json_dict = format_mcp_config_dict(vetted)
        encoded_json = json.dumps(mcp_json_dict)
        assert json.loads(encoded_json)["mcpServers"]["custom-mcp"]["env"]["TRICKY_ENV"] == tricky_value

        # Codex inline TOML parses cleanly via stdlib tomllib and preserves every control char!
        toml_inline = format_codex_mcp_toml(vetted)
        parsed_toml = tomllib.loads(f"mcp_servers = {toml_inline}\n")
        assert parsed_toml["mcp_servers"]["custom-mcp"]["command"] == '/opt/bin/custom"mcp'
        assert parsed_toml["mcp_servers"]["custom-mcp"]["args"] == ["--flag", tricky_value]
        assert parsed_toml["mcp_servers"]["custom-mcp"]["env"]["TRICKY_ENV"] == tricky_value

    def test_plan_provider_launch_agy_turn1_and_turn2_message_vs_apply(self, tmp_path):
        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
            coach_read_only=False,
            external_mcp_servers={"garmy-localdb": {"command": "/usr/bin/garmy", "args": []}},
        )
        data_dir = tmp_path / "data"
        llm_dir = tmp_path / "llm"

        # Turn 1 message
        t1_msg = plan_provider_launch(
            provider="agy",
            binary_path=Path("/usr/local/bin/agy"),
            model="gemini-4-carbon-high",
            action="message",
            provider_session_id=None,
            prompt="Check schedule",
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
        )
        assert t1_msg.cwd == data_dir / "agy_workspace"
        assert t1_msg.env["HOME"] == str(data_dir / "agy_home")
        assert t1_msg.stdin_bytes is None
        assert not any(a.startswith("--conversation=") for a in t1_msg.cli_argv)
        assert "--mode=accept-edits" not in t1_msg.cli_argv
        assert "--model=gemini-4-carbon-high" in t1_msg.cli_argv
        assert t1_msg.cli_argv[-1] == "--print=Check schedule"
        ro_settings = json.loads(
            next(a.split("=", 1)[1] for a in t1_msg.cli_argv if a.startswith("--settings="))
        )
        assert "write_file(*)" in ro_settings["permissions"]["deny"]
        assert "mcp(garmy-localdb/*)" in ro_settings["permissions"]["allow"]

        # Turn 2+ apply
        t2_apply = plan_provider_launch(
            provider="agy",
            binary_path=Path("/usr/local/bin/agy"),
            model=None,
            action="apply",
            provider_session_id="conv-2030-001",
            prompt="Apply approved move",
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
        )
        assert t2_apply.cli_argv[0] == "--conversation=conv-2030-001"
        assert "--mode=accept-edits" in t2_apply.cli_argv
        assert not any(a.startswith("--model=") for a in t2_apply.cli_argv)
        apply_settings = json.loads(
            next(a.split("=", 1)[1] for a in t2_apply.cli_argv if a.startswith("--settings="))
        )
        assert "write_file(*)" in apply_settings["permissions"]["allow"]
        assert "write_file(*)" not in apply_settings["permissions"]["deny"]

        # Oversized --print ceiling rejected
        with pytest.raises(PromptTooLargeError):
            plan_provider_launch(
                provider="agy",
                binary_path=Path("/usr/local/bin/agy"),
                model=None,
                action="message",
                provider_session_id=None,
                prompt="x" * MAX_PRINT_ARG_BYTES,
                data_dir=data_dir,
                llm_dir=llm_dir,
                vetted_mcp_servers=vetted,
            )

    def test_plan_provider_launch_claude_and_codex_turn1_vs_turn2(self, tmp_path):
        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
            coach_read_only=False,
        )
        data_dir = tmp_path / "data"
        llm_dir = tmp_path / "llm"

        # Claude Turn 1 message vs Turn 2 apply
        c_t1 = plan_provider_launch(
            provider="claude",
            binary_path=Path("/usr/local/bin/claude"),
            model="sonnet",
            action="message",
            provider_session_id=None,
            prompt="Claude prompt",
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
        )
        assert c_t1.cwd == llm_dir
        assert c_t1.env["CLAUDECODE"] == ""
        assert c_t1.stdin_bytes == b"Claude prompt"
        assert "--resume" not in c_t1.cli_argv
        assert "--strict-mcp-config" in c_t1.cli_argv
        assert c_t1.cli_argv[c_t1.cli_argv.index("--permission-mode") + 1] == "dontAsk"
        assert c_t1.cli_argv[c_t1.cli_argv.index("--tools") + 1] == "Read,Glob,Grep,Skill"
        assert "mcp__coach-localdb__*" in c_t1.cli_argv[c_t1.cli_argv.index("--allowedTools") + 1]
        assert c_t1.cli_argv[-2:] == ("--model", "sonnet")

        materialize_provider_preflight(
            c_t1, data_dir=data_dir, llm_dir=llm_dir, vetted_mcp_servers=vetted
        )
        assert (data_dir / "assistant_mcp_config.json").is_file()

        c_t2 = plan_provider_launch(
            provider="claude",
            binary_path=Path("/usr/local/bin/claude"),
            model=None,
            action="apply",
            provider_session_id="claude-sid-42",
            prompt="Apply edits",
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
        )
        assert c_t2.cli_argv[:3] == ("-p", "--resume", "claude-sid-42")
        assert c_t2.cli_argv[c_t2.cli_argv.index("--permission-mode") + 1] == "acceptEdits"
        assert c_t2.cli_argv[c_t2.cli_argv.index("--tools") + 1] == "Read,Glob,Grep,Skill,Edit,Write"
        assert "--model" not in c_t2.cli_argv

        # Codex Turn 1 message vs Turn 2 apply
        x_t1 = plan_provider_launch(
            provider="codex",
            binary_path=Path("/usr/local/bin/codex"),
            model="o4-mini",
            action="message",
            provider_session_id=None,
            prompt="Codex prompt",
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
        )
        assert x_t1.cwd == llm_dir
        assert x_t1.stdin_bytes == b"Codex prompt"
        assert x_t1.cli_argv[0] == "exec"
        assert "resume" not in x_t1.cli_argv
        assert 'sandbox_mode="read-only"' in x_t1.cli_argv
        assert 'approval_policy="never"' in x_t1.cli_argv
        assert ("-C" in x_t1.cli_argv) and (str(llm_dir) in x_t1.cli_argv)
        assert x_t1.cli_argv[-3:] == ("-m", "o4-mini", "-")

        x_t2 = plan_provider_launch(
            provider="codex",
            binary_path=Path("/usr/local/bin/codex"),
            model="o4-mini",
            action="apply",
            provider_session_id="codex-thread-99",
            prompt="Codex apply",
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
        )
        assert x_t2.cli_argv[:2] == ("exec", "resume")
        assert 'sandbox_mode="workspace-write"' in x_t2.cli_argv
        assert "-C" not in x_t2.cli_argv
        assert x_t2.cli_argv[-4:] == ("-m", "o4-mini", "codex-thread-99", "-")
        assert (
            materialize_provider_preflight(
                x_t2, data_dir=data_dir, llm_dir=llm_dir, vetted_mcp_servers=vetted
            )
            == {}
        )

        with pytest.raises(ValueError, match="Unsupported provider"):
            plan_provider_launch(
                provider="invalid",
                binary_path=Path("/bin/false"),
                model=None,
                action="message",
                provider_session_id=None,
                prompt="hi",
                data_dir=data_dir,
                llm_dir=llm_dir,
                vetted_mcp_servers=vetted,
            )


    def test_coach_read_only_flag_only_on_coach_entry(self, tmp_path):
        ext = {"custom-mcp": {"command": "/opt/bin/custom", "env": {"K": "v"}}}
        ro = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
            coach_read_only=True,
            external_mcp_servers=ext,
        )
        rw = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
            coach_read_only=False,
            external_mcp_servers=ext,
        )
        assert ro["coach-localdb"]["env"]["COACH_MCP_READ_ONLY"] == "1"
        assert "COACH_MCP_READ_ONLY" not in rw["coach-localdb"]["env"]
        for vetted in (ro, rw):
            for name in ("journal-localdb", "hr-localdb", "custom-mcp"):
                assert "COACH_MCP_READ_ONLY" not in vetted[name].get("env", {}), name
        assert {k: v for k, v in ro["coach-localdb"]["env"].items()
                if k != "COACH_MCP_READ_ONLY"} == rw["coach-localdb"]["env"]

    @pytest.mark.parametrize("provider", ["agy", "claude", "codex"])
    @pytest.mark.parametrize("action", ["message", "apply"])
    def test_ambient_coach_read_only_never_reaches_cli_env(
        self, tmp_path, monkeypatch, provider, action
    ):
        monkeypatch.setenv("COACH_MCP_READ_ONLY", "1")
        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
            coach_read_only=(action == "message"),
        )
        launch = plan_provider_launch(
            provider=provider,
            binary_path=Path(f"/usr/local/bin/{provider}"),
            model=None,
            action=action,
            provider_session_id=None,
            prompt="Synthetic prompt",
            data_dir=tmp_path / "data",
            llm_dir=tmp_path / "llm",
            vetted_mcp_servers=vetted,
        )
        assert "COACH_MCP_READ_ONLY" not in launch.env

    @pytest.mark.parametrize("provider", ["agy", "claude", "codex"])
    @pytest.mark.parametrize("action", ["message", "apply"])
    def test_launched_mcp_config_carries_coach_read_only_per_provider_and_action(
        self, tmp_path, monkeypatch, provider, action
    ):
        src_cli = tmp_path / "agy_src_home" / ".gemini" / "antigravity-cli"
        (src_cli / "builtin").mkdir(parents=True)
        (src_cli / "antigravity-oauth-token").write_text("synthetic-oauth\n", encoding="utf-8")
        (src_cli / "installation_id").write_text("synthetic-install-id\n", encoding="utf-8")
        monkeypatch.setenv("ASSISTANT_AGY_SOURCE_HOME", str(tmp_path / "agy_src_home"))
        data_dir = tmp_path / "data"
        llm_dir = tmp_path / "llm"
        llm_dir.mkdir()

        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
            coach_read_only=(action == "message"),
        )
        launch = plan_provider_launch(
            provider=provider,
            binary_path=Path(f"/usr/local/bin/{provider}"),
            model=None,
            action=action,
            provider_session_id=None,
            prompt="Synthetic prompt",
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
        )
        materialize_provider_preflight(
            launch, data_dir=data_dir, llm_dir=llm_dir, vetted_mcp_servers=vetted
        )

        if provider == "codex":
            mcp_arg = next(a for a in launch.cli_argv if a.startswith("mcp_servers="))
            servers = tomllib.loads(mcp_arg + "\n")["mcp_servers"]
        else:
            if provider == "claude":
                cfg_path = Path(launch.cli_argv[launch.cli_argv.index("--mcp-config") + 1])
            else:
                cfg_path = data_dir / "agy_home" / ".gemini" / "config" / "mcp_config.json"
            servers = json.loads(cfg_path.read_text(encoding="utf-8"))["mcpServers"]

        coach_env = servers["coach-localdb"]["env"]
        assert coach_env["COACH_DB_PATH"] == str((tmp_path / "coach.db").resolve())
        if action == "message":
            assert coach_env["COACH_MCP_READ_ONLY"] == "1"
        else:
            assert "COACH_MCP_READ_ONLY" not in coach_env
        for name in ("journal-localdb", "hr-localdb"):
            assert "COACH_MCP_READ_ONLY" not in servers[name]["env"]


# ==================== 4. `agy` Isolation & Two-Phase `O_NOFOLLOW` Sync-Back ====================


@pytest.mark.unit
class TestAgyEnvironmentAndTwoPhaseSyncBack:
    def _setup_source_home(self, tmp_path: Path, monkeypatch) -> Path:
        src_home = tmp_path / "agy_src_home"
        cli_dir = src_home / ".gemini" / "antigravity-cli"
        cli_dir.mkdir(parents=True, exist_ok=True)
        (cli_dir / "antigravity-oauth-token").write_text("synthetic-oauth\n", encoding="utf-8")
        (cli_dir / "installation_id").write_text("synthetic-install-id\n", encoding="utf-8")
        (cli_dir / "builtin" / "skills").mkdir(parents=True, exist_ok=True)
        monkeypatch.setenv("ASSISTANT_AGY_SOURCE_HOME", str(src_home))
        return cli_dir

    def test_prepare_agy_environment_isolation_skips_symlinks_and_forbidden_configs(
        self, tmp_path, monkeypatch
    ):
        self._setup_source_home(tmp_path, monkeypatch)
        data_dir = tmp_path / "data"
        llm_dir = tmp_path / "llm_dir"
        (llm_dir / "plans" / "sub").mkdir(parents=True)
        (llm_dir / "skills" / "progression").mkdir(parents=True)
        (llm_dir / ".agents" / "rules").mkdir(parents=True)
        (llm_dir / ".agents" / "skills" / "helper").mkdir(parents=True)
        (llm_dir / "unrelated_dir").mkdir(parents=True)

        # Allowed files
        (llm_dir / "OVERVIEW.md").write_text("# Overview\n", encoding="utf-8")
        (llm_dir / "plans" / "current.md").write_text("# Current Plan\n", encoding="utf-8")
        (llm_dir / "plans" / "sub" / "week1.md").write_text("# Week 1\n", encoding="utf-8")
        (llm_dir / "skills" / "progression" / "SKILL.md").write_text("Skill body\n", encoding="utf-8")
        (llm_dir / ".agents" / "rules" / "safety.md").write_text("Rule body\n", encoding="utf-8")
        (llm_dir / ".agents" / "skills" / "helper" / "SKILL.md").write_text("Agent skill\n", encoding="utf-8")

        # Forbidden config files at root and inside allowed skill dirs
        for forbidden_name in FORBIDDEN_WORKSPACE_CONFIG_FILES:
            (llm_dir / forbidden_name).write_text("{}", encoding="utf-8")
            (llm_dir / "skills" / forbidden_name).write_text("{}", encoding="utf-8")

        # Symlinks (file + directory) and unallowed files/dotfiles
        outside_secret = tmp_path / "outside_secret.md"
        outside_secret.write_text("DO NOT MIRROR\n", encoding="utf-8")
        outside_dir = tmp_path / "outside_dir"
        outside_dir.mkdir()
        (outside_dir / "leaked.md").write_text("DO NOT MIRROR\n", encoding="utf-8")

        os.symlink(outside_secret, llm_dir / "symlink_top.md")
        os.symlink(outside_secret, llm_dir / "plans" / "symlink_plan.md")
        os.symlink(outside_dir, llm_dir / "plans" / "symlink_subdir")
        (llm_dir / ".hidden.md").write_text("hidden\n", encoding="utf-8")
        (llm_dir / "unrelated_dir" / "notes.md").write_text("ignored\n", encoding="utf-8")

        # Pre-seed stale plugin file in agy_home to prove prepare clears it
        stale_plugins = data_dir / "agy_home" / ".gemini" / "config" / "plugins"
        stale_plugins.mkdir(parents=True)
        (stale_plugins / "stale.json").write_text("{}", encoding="utf-8")

        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
            coach_read_only=False,
        )
        agy_home, agy_ws, baseline_shas = prepare_agy_environment(
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
            action="apply",
        )

        # Verify agy_home isolation and permissions
        assert stat.S_IMODE(os.lstat(agy_home).st_mode) == 0o700
        assert json.loads((agy_home / ".gemini" / "config" / "hooks.json").read_text()) == {}
        assert json.loads((agy_home / ".gemini" / "antigravity-cli" / "settings.json").read_text()) == {}
        assert list((agy_home / ".gemini" / "config" / "plugins").iterdir()) == []
        assert json.loads((agy_home / ".gemini" / "config" / "mcp_config.json").read_text()) == (
            format_mcp_config_dict(vetted)
        )

        # Verify .git ceiling and mirrored allowlist
        assert (agy_ws / ".git").is_dir() and list((agy_ws / ".git").iterdir()) == []
        assert (agy_ws / "OVERVIEW.md").read_text() == "# Overview\n"
        assert (agy_ws / "plans" / "current.md").read_text() == "# Current Plan\n"
        assert (agy_ws / "plans" / "sub" / "week1.md").read_text() == "# Week 1\n"
        assert (agy_ws / "skills" / "progression" / "SKILL.md").read_text() == "Skill body\n"
        assert (agy_ws / ".agents" / "rules" / "safety.md").read_text() == "Rule body\n"
        assert (agy_ws / ".agents" / "skills" / "helper" / "SKILL.md").read_text() == "Agent skill\n"

        # Verify symlinks, dotfiles, unrelated dirs, and forbidden config files were excluded
        assert not (agy_ws / "symlink_top.md").exists()
        assert not (agy_ws / "plans" / "symlink_plan.md").exists()
        assert not (agy_ws / "plans" / "symlink_subdir").exists()
        assert not (agy_ws / ".hidden.md").exists()
        assert not (agy_ws / "unrelated_dir").exists()
        for forbidden_name in FORBIDDEN_WORKSPACE_CONFIG_FILES:
            assert not (agy_ws / forbidden_name).exists()
            assert not (agy_ws / "skills" / forbidden_name).exists()

        # Baseline SHAs track only sync-back scope (top-level *.md and plans/**/*.md)
        assert set(baseline_shas.keys()) == {
            "OVERVIEW.md",
            "plans/current.md",
            "plans/sub/week1.md",
        }

        # On action="message", baseline_shas is empty
        _, _, msg_shas = prepare_agy_environment(
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
            action="message",
        )
        assert msg_shas == {}

    def test_prepare_agy_environment_rejects_missing_or_symlink_oauth_token(
        self, tmp_path, monkeypatch
    ):
        cli_dir = self._setup_source_home(tmp_path, monkeypatch)
        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "c.db",
            journal_db_path=tmp_path / "j.db",
            hr_db_path=tmp_path / "h.db",
            coach_read_only=False,
        )
        token_file = cli_dir / "antigravity-oauth-token"
        token_file.unlink()

        with pytest.raises(AgyPreflightError, match="antigravity-oauth-token"):
            prepare_agy_environment(
                data_dir=tmp_path / "data1",
                llm_dir=tmp_path / "llm",
                vetted_mcp_servers=vetted,
                action="message",
            )

        real_secret = tmp_path / "real-token"
        real_secret.write_text("secret\n", encoding="utf-8")
        os.symlink(real_secret, token_file)

        with pytest.raises(AgyPreflightError, match="antigravity-oauth-token"):
            prepare_agy_environment(
                data_dir=tmp_path / "data2",
                llm_dir=tmp_path / "llm",
                vetted_mcp_servers=vetted,
                action="message",
            )

    def test_two_phase_sync_back_modified_created_nested_and_deleted(self, tmp_path, monkeypatch):
        self._setup_source_home(tmp_path, monkeypatch)
        data_dir = tmp_path / "data"
        llm_dir = tmp_path / "llm_dir"
        (llm_dir / "plans").mkdir(parents=True)
        (llm_dir / "OVERVIEW.md").write_text("v1 overview\n", encoding="utf-8")
        (llm_dir / "plans" / "keep.md").write_text("unchanged\n", encoding="utf-8")
        (llm_dir / "plans" / "obsolete.md").write_text("delete me\n", encoding="utf-8")
        (llm_dir / "non_markdown.txt").write_text("untouched\n", encoding="utf-8")

        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "c.db",
            journal_db_path=tmp_path / "j.db",
            hr_db_path=tmp_path / "h.db",
            coach_read_only=False,
        )
        _, agy_ws, baseline_shas = prepare_agy_environment(
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
            action="apply",
        )

        # Simulate agy Apply edits inside agy_workspace:
        # 1. Modify OVERVIEW.md
        (agy_ws / "OVERVIEW.md").write_text("v2 overview updated\n", encoding="utf-8")
        # 2. Create brand-new nested plans/sub/week1.md
        (agy_ws / "plans" / "sub").mkdir(parents=True)
        (agy_ws / "plans" / "sub" / "week1.md").write_text("# Block Week 1\n", encoding="utf-8")
        # 3. Delete plans/obsolete.md
        (agy_ws / "plans" / "obsolete.md").unlink()
        # 4. Also add a baseline entry already absent from both roots (clean external deletion no-op)
        baseline_shas["plans/already_gone.md"] = "0" * 64

        changed = sync_agy_workspace_markdown_to_llm_dir(agy_ws, llm_dir, baseline_shas)
        assert sorted(changed) == ["OVERVIEW.md", "plans/obsolete.md", "plans/sub/week1.md"]
        assert (llm_dir / "OVERVIEW.md").read_text() == "v2 overview updated\n"
        assert (llm_dir / "plans" / "sub" / "week1.md").read_text() == "# Block Week 1\n"
        assert not (llm_dir / "plans" / "obsolete.md").exists()
        assert (llm_dir / "plans" / "keep.md").read_text() == "unchanged\n"
        assert (llm_dir / "non_markdown.txt").read_text() == "untouched\n"

    @pytest.mark.parametrize(
        "conflict_kind",
        [
            "external_edit_on_modified",
            "external_edit_on_deleted",
            "destination_already_exists_on_created",
            "symlink_ancestor_in_llm_dir",
            "symlink_leaf_in_llm_dir",
            "symlink_leaf_in_agy_workspace",
        ],
    )
    def test_two_phase_sync_back_rolls_back_all_before_any_on_conflict_or_symlink(
        self, tmp_path, monkeypatch, conflict_kind
    ):
        self._setup_source_home(tmp_path, monkeypatch)
        data_dir = tmp_path / "data"
        llm_dir = tmp_path / "llm_dir"
        (llm_dir / "plans").mkdir(parents=True)
        # Alphabetically FIRST candidate ("a_first.md") is always valid and modified
        (llm_dir / "a_first.md").write_text("original-a\n", encoding="utf-8")
        (llm_dir / "plans" / "z_target.md").write_text("original-z\n", encoding="utf-8")

        vetted = build_vetted_mcp_servers(
            coach_db_path=tmp_path / "c.db",
            journal_db_path=tmp_path / "j.db",
            hr_db_path=tmp_path / "h.db",
            coach_read_only=False,
        )
        _, agy_ws, baseline_shas = prepare_agy_environment(
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted,
            action="apply",
        )

        # Valid change on alphabetically-first candidate
        (agy_ws / "a_first.md").write_text("updated-a-must-not-land\n", encoding="utf-8")

        outside_target = tmp_path / "outside_victim.md"
        outside_target.write_text("untouched-outside\n", encoding="utf-8")
        outside_dir = tmp_path / "outside_dir"
        outside_dir.mkdir()

        if conflict_kind == "external_edit_on_modified":
            (agy_ws / "plans" / "z_target.md").write_text("ws-edit-z\n", encoding="utf-8")
            (llm_dir / "plans" / "z_target.md").write_text("concurrent-external-edit\n", encoding="utf-8")
        elif conflict_kind == "external_edit_on_deleted":
            (agy_ws / "plans" / "z_target.md").unlink()
            (llm_dir / "plans" / "z_target.md").write_text("concurrent-external-edit\n", encoding="utf-8")
        elif conflict_kind == "destination_already_exists_on_created":
            (agy_ws / "plans" / "z_brand_new.md").write_text("ws-created\n", encoding="utf-8")
            (llm_dir / "plans" / "z_brand_new.md").write_text("external-created\n", encoding="utf-8")
        elif conflict_kind == "symlink_ancestor_in_llm_dir":
            (agy_ws / "plans" / "z_sub").mkdir(parents=True)
            (agy_ws / "plans" / "z_sub" / "week1.md").write_text("new nested\n", encoding="utf-8")
            os.symlink(outside_dir, llm_dir / "plans" / "z_sub")
        elif conflict_kind == "symlink_leaf_in_llm_dir":
            (agy_ws / "plans" / "z_target.md").write_text("ws-edit-z\n", encoding="utf-8")
            (llm_dir / "plans" / "z_target.md").unlink()
            os.symlink(outside_target, llm_dir / "plans" / "z_target.md")
        elif conflict_kind == "symlink_leaf_in_agy_workspace":
            os.symlink(outside_target, agy_ws / "plans" / "z_symlink.md")

        with pytest.raises(AgySyncConflictError):
            sync_agy_workspace_markdown_to_llm_dir(agy_ws, llm_dir, baseline_shas)

        # Phase 1 failed BEFORE Phase 2 touched anything: a_first.md and outside targets remain untouched!
        assert (llm_dir / "a_first.md").read_text() == "original-a\n"
        assert outside_target.read_text() == "untouched-outside\n"
        assert list(outside_dir.iterdir()) == []


# ==================== 5. NDJSON Stream Parsers ====================


@pytest.mark.unit
class TestNdjsonStreamParser:
    @pytest.mark.parametrize(
        ("filename", "provider", "expected_sid", "expect_proposal", "expected_steps"),
        [
            (
                "agy-proposal.jsonl",
                "agy",
                "33333333-4444-4555-8666-777777777771",
                True,
                [
                    "Running coach-localdb · get_workout_plan (2030-01-16)",
                    "Running read_file (block_a.md)",
                ],
            ),
            (
                "agy-no-proposal.jsonl",
                "agy",
                "33333333-4444-4555-8666-777777777772",
                False,
                [
                    "Running coach-localdb · move_workout_plan (2030-01-16)",
                    "Running write_file (block_a.md)",
                ],
            ),
            (
                "claude-proposal.jsonl",
                "claude",
                "44444444-5555-4666-8777-888888888881",
                True,
                [
                    "Running coach-localdb · get_workout_plan (2030-01-16)",
                    "Running Read (block_a.md)",
                ],
            ),
            (
                "claude-no-proposal.jsonl",
                "claude",
                "44444444-5555-4666-8777-888888888882",
                False,
                ["Running hr-localdb · list_sessions (2030-01-15)"],
            ),
            (
                "codex-proposal.jsonl",
                "codex",
                "55555555-6666-4777-8888-999999999991",
                True,
                [
                    "Running coach-localdb · get_workout_plan (2030-01-16)",
                    "Running command (rg -n 2030-01-16 plans/)",
                ],
            ),
            (
                "codex-no-proposal.jsonl",
                "codex",
                "55555555-6666-4777-8888-999999999992",
                False,
                ["Running hr-localdb · get_session_summary (session-2030-01-15)"],
            ),
        ],
    )
    def test_success_stream_fixtures(
        self, filename, provider, expected_sid, expect_proposal, expected_steps
    ):
        parser = NdjsonStreamParser(provider)
        steps: list[str] = []
        for raw_line in (STREAMS_DIR / filename).read_text(encoding="utf-8").splitlines():
            if not raw_line.strip():
                continue
            upd = parser.feed_obj(json.loads(raw_line))
            if upd.progress_step:
                steps.append(upd.progress_step)

        assert parser.completed is True
        assert parser.session_id == expected_sid
        assert steps == expected_steps
        assert parser.cli_metadata is not None
        stripped, has_prop = parse_and_strip_proposal(parser.response_markdown or "")
        assert has_prop is expect_proposal
        assert stripped != ""

    @pytest.mark.parametrize(
        ("filename", "provider", "err_substring"),
        [
            ("agy-error.jsonl", "agy", "Quota exhausted for synthetic test model"),
            ("claude-error.jsonl", "claude", "Synthetic upstream API rate limit"),
            ("codex-error.jsonl", "codex", "Synthetic sandbox execution error"),
            ("codex-no-message-error.jsonl", "codex", "without emitting an agent_message"),
        ],
    )
    def test_error_stream_fixtures_raise_cli_turn_error(self, filename, provider, err_substring):
        parser = NdjsonStreamParser(provider)
        lines = [
            json.loads(line)
            for line in (STREAMS_DIR / filename).read_text(encoding="utf-8").splitlines()
            if line.strip()
        ]
        with pytest.raises(CliTurnError, match=err_substring):
            for obj in lines:
                parser.feed_obj(obj)
        assert parser.completed is False


# ==================== 6. Prompt Composition & `96 KiB` Trimming ====================


@pytest.mark.unit
class TestPromptComposition:
    def test_format_client_clock_and_compose_turn1_prompt(self):
        fixed_utc = datetime(2030, 1, 15, 18, 30, 0, tzinfo=timezone.utc)
        local_date, clock_line = format_client_clock(ZoneInfo("America/Los_Angeles"), fixed_utc)
        assert local_date == "2030-01-15"
        assert "2030-01-15 (Tuesday) 10:30 America/Los_Angeles (UTC-08:00)" == clock_line

        # Starter without user message
        starter = dict(BUILTIN_STARTERS[2])  # workout_feedback (requires_input=False)
        title, display, prompt = compose_turn1_prompt(
            local_date=local_date,
            clock_line=clock_line,
            starter=starter,
            user_message=None,
            sync_note="Coach sync flushed; Garmin cooldown active",
        )
        assert title == "Workout feedback (2030-01-15)"
        assert display == "Workout feedback"
        assert "<assistant_contract>" in prompt
        assert "Client sync note: Coach sync flushed; Garmin cooldown active" in prompt
        assert "single-workout moves" in prompt

        # Free-form long message truncates title cleanly
        long_first_line = "Reschedule " + ("session " * 15)
        title2, display2, _ = compose_turn1_prompt(
            local_date=local_date,
            clock_line=clock_line,
            starter=None,
            user_message=long_first_line,
            sync_note=None,
        )
        assert len(title2) <= 80 and title2.endswith("...")
        assert display2 == long_first_line.strip()

        # Exceeding 96 KiB UTF-8 (--print=...) raises PromptTooLargeError
        with pytest.raises(PromptTooLargeError):
            compose_turn1_prompt(
                local_date=local_date,
                clock_line=clock_line,
                starter=None,
                user_message="é" * 50_000,  # 100,000 UTF-8 bytes
                sync_note=None,
            )

    FORMAT_BLOCK_LINES = (
        "Format (rendered as Markdown on a phone):",
        "- First line: the verdict in one sentence.",
        "- Then `##` sections with short titles; `###` only inside a long section.",
        "- Short bullets, one idea each; status markers start the line.",
        "- Tables only for numeric comparisons, at most 3 short columns.",
        "- No code blocks, no links, no closing summary.",
    )

    def _format_block(self) -> str:
        return "\n".join(self.FORMAT_BLOCK_LINES)

    def test_contract_ends_with_format_block_inside_contract(self):
        contract = build_assistant_contract(
            "2030-01-15", "2030-01-15 (Tuesday) 10:30 UTC", None
        )
        for line in self.FORMAT_BLOCK_LINES:
            assert line in contract.splitlines()
        block = self._format_block()
        start = contract.index("<assistant_contract>")
        end = contract.index("</assistant_contract>")
        status_idx = contract.index("- Status markers: use `[ok]`, `[watch]`, and `[act]`")
        block_idx = contract.index(block)
        assert start < status_idx < block_idx < end
        # Blank line separates the policy list from the block; the block closes the contract.
        assert contract[:block_idx].endswith("emoji.\n\n")
        assert contract.endswith(block + "\n</assistant_contract>")

    def test_format_block_in_turn1_and_fork_but_not_followup(self):
        local_date = "2030-01-15"
        clock_line = "2030-01-15 (Tuesday) 10:30 UTC"
        block = self._format_block()

        _, _, turn1 = compose_turn1_prompt(
            local_date=local_date,
            clock_line=clock_line,
            starter=None,
            user_message="How did 2030-01-14 go?",
            sync_note=None,
        )
        assert block in turn1

        _, _, _, fork = compose_fork_prompt(
            source_title="Fixture thread",
            completed_pairs=[("USER_TURN_0", "ASSISTANT_TURN_0")],
            action="message",
            local_date=local_date,
            clock_line=clock_line,
            sync_note=None,
            user_message="And 2030-01-16?",
            proposal_snapshot_text=None,
        )
        assert block in fork

        _, followup = compose_followup_prompt(
            action="message",
            clock_line=clock_line,
            user_message="What about 2030-01-19?",
            sync_note=None,
        )
        assert self.FORMAT_BLOCK_LINES[0] not in followup
        assert "<assistant_contract>" not in followup

    def test_compose_followup_prompt_message_vs_apply(self):
        clock_line = "2030-01-15 (Tuesday) 10:35 America/Los_Angeles (UTC-08:00)"
        disp_msg, prompt_msg = compose_followup_prompt(
            action="message",
            clock_line=clock_line,
            user_message="What about 2030-01-19?",
            sync_note="HR recording",
        )
        assert disp_msg == "What about 2030-01-19?"
        assert f"Current local time: {clock_line}" in prompt_msg
        assert "Client sync note: HR recording" in prompt_msg

        snapshot = build_proposal_snapshot(
            "Move `2030-01-16` to `2030-01-18`.",
            "2030-01-15T18:31:05.654321Z",
            clock_line,
        )
        disp_apply1, prompt_apply1 = compose_followup_prompt(
            action="apply",
            clock_line=clock_line,
            user_message=None,
            sync_note=None,
            proposal_snapshot_text=snapshot,
        )
        assert disp_apply1 == "Apply proposed changes"
        assert snapshot in prompt_apply1
        assert "Apply with these adjustments:" not in prompt_apply1

        disp_apply2, prompt_apply2 = compose_followup_prompt(
            action="apply",
            clock_line=clock_line,
            user_message="Keep warmup block unchanged",
            sync_note="Synced",
            proposal_snapshot_text=snapshot,
        )
        assert disp_apply2 == "Apply: Keep warmup block unchanged"
        assert "Apply with these adjustments:\nKeep warmup block unchanged" in prompt_apply2
        assert "Client sync note: Synced" in prompt_apply2

    def test_compose_retry_prompt_state_inspection_guard_rules(self):
        clock_line = "2030-01-15 (Tuesday) 10:40 UTC"
        snapshot = "<approved_proposal_snapshot>\nMove 2030-01-16 to 2030-01-18\n</approved_proposal_snapshot>"

        # Plain Turn 1 (ordinal=1, not a fork), message -> NO state_inspection_guard
        p_t1_clean = compose_retry_prompt(
            original_prompt_sent="Original Turn 1 prompt",
            user_display_text="Hello",
            action="message",
            ordinal=1,
            proposal_snapshot_text=None,
            clock_line=clock_line,
            sync_note=None,
        )
        assert STATE_INSPECTION_GUARD not in p_t1_clean

        # Rule 1: action == "apply" -> ALWAYS injects guard + ensures proposal_snapshot_text
        p_apply = compose_retry_prompt(
            original_prompt_sent="Confirmed: apply changes",
            user_display_text="Apply proposed changes",
            action="apply",
            ordinal=1,
            proposal_snapshot_text=snapshot,
            clock_line=clock_line,
            sync_note="Retry sync note",
        )
        assert STATE_INSPECTION_GUARD in p_apply
        assert snapshot in p_apply
        assert "Client sync note: Retry sync note" in p_apply

        # Rule 2: a fork's Turn 1 retry (message) -> injects guard whenever stored prior
        # pairs are supplied, including an empty list.
        p_fork_t1 = compose_retry_prompt(
            original_prompt_sent="Original fork Turn 1 prompt",
            user_display_text="Hello",
            action="message",
            ordinal=1,
            proposal_snapshot_text=None,
            clock_line=clock_line,
            sync_note=None,
            canonical_intent_body="Hello",
            canonical_prior_pairs=[("u0", "a0")],
        )
        assert STATE_INSPECTION_GUARD in p_fork_t1
        assert "<prior_conversation>" in p_fork_t1
        p_fork_t1_empty = compose_retry_prompt(
            original_prompt_sent="Original fork Turn 1 prompt",
            user_display_text="Hello",
            action="message",
            ordinal=1,
            proposal_snapshot_text=None,
            clock_line=clock_line,
            sync_note=None,
            canonical_intent_body="Hello",
            canonical_prior_pairs=[],
        )
        assert STATE_INSPECTION_GUARD in p_fork_t1_empty

        # Rule 3: ordinal >= 3 (Turn 2+) -> ALWAYS injects guard
        p_turn2 = compose_retry_prompt(
            original_prompt_sent="Followup prompt",
            user_display_text="Followup",
            action="message",
            ordinal=3,
            proposal_snapshot_text=None,
            clock_line=clock_line,
            sync_note=None,
        )
        assert STATE_INSPECTION_GUARD in p_turn2

    @pytest.mark.parametrize("fork_action", ["message", "apply", "recover"])
    def test_fork_prompt_always_carries_state_inspection_guard(self, fork_action):
        clock_line = "2030-01-15 (Tuesday) 10:42 UTC"
        _, _, _, composed = compose_fork_prompt(
            source_title="Source",
            completed_pairs=[("u0", "a0")],
            action=fork_action,
            local_date="2030-01-15",
            clock_line=clock_line,
            sync_note=None,
            user_message="Continue" if fork_action == "message" else None,
            proposal_snapshot_text=None,
            failed_user_display_text="Check 2030-01-16" if fork_action == "recover" else None,
            failed_turn_action="message" if fork_action == "recover" else None,
        )
        assert composed.count(STATE_INSPECTION_GUARD) == 1

    def test_retry_of_fork_turn1_without_stored_pairs_carries_no_guard(self):
        clock_line = "2030-01-15 (Tuesday) 10:44 UTC"
        _, _, disp, fork_prompt = compose_fork_prompt(
            source_title="Source",
            completed_pairs=[("u0", "a0")],
            action="message",
            local_date="2030-01-15",
            clock_line=clock_line,
            sync_note=None,
            user_message="Continue",
            proposal_snapshot_text=None,
        )
        retry = compose_retry_prompt(
            original_prompt_sent=fork_prompt,
            user_display_text=disp,
            action="message",
            ordinal=1,
            proposal_snapshot_text=None,
            clock_line="2030-01-15 (Tuesday) 11:00 UTC",
            sync_note=None,
        )
        # Only stored pairs (`canonical_prior_pairs is not None`) mark a fork's Turn 1 for
        # the guard rule; the prompt-text fallback still re-packs the prior conversation.
        assert STATE_INSPECTION_GUARD not in retry
        assert "<prior_conversation>" in retry

    def test_plain_turn1_retry_with_literal_prior_conversation_marker_carries_no_guard(self):
        retry = compose_retry_prompt(
            original_prompt_sent="Please read this:\n<prior_conversation>\nnot a real fork",
            user_display_text="Please read this:\n<prior_conversation>\nnot a real fork",
            action="message",
            ordinal=1,
            proposal_snapshot_text=None,
            clock_line="2030-01-15 (Tuesday) 11:05 UTC",
            sync_note=None,
            canonical_prior_pairs=None,
        )
        assert "<state_inspection_guard>" not in retry
        assert STATE_INSPECTION_GUARD not in retry

    def test_compose_fork_prompt_newest_first_trimming_preserves_mandatory_snapshot(self):
        local_date = "2030-01-15"
        clock_line = "2030-01-15 (Tuesday) 10:45 UTC"
        mandatory_snapshot = build_proposal_snapshot(
            "MANDATORY_PROPOSAL_MARKER: move `2030-01-16` strength session to `2030-01-18` ("
            + ("detail " * 800)
            + ")",
            "2030-01-15T18:31:05.654321Z",
            clock_line,
        )

        # Build 6 historical completed pairs totaling > 120 KiB so oldest must be trimmed
        pairs = [
            (f"USER_TURN_{i}", f"ASSISTANT_TURN_{i} " + ("x" * 24_000))
            for i in range(6)
        ]

        new_title, eff_action, disp, composed = compose_fork_prompt(
            source_title="Move workout: Move 2030-01-16 strength session to 2030-01-18",
            completed_pairs=pairs,
            action="apply",
            local_date=local_date,
            clock_line=clock_line,
            sync_note="Fork sync complete",
            user_message="Also update plans/week3.md heading",
            proposal_snapshot_text=mandatory_snapshot,
        )
        assert new_title.startswith("Move workout:")
        assert eff_action == "apply"
        assert disp == "Apply: Also update plans/week3.md heading"
        total_utf8 = len(f"--print={composed}".encode("utf-8"))
        assert total_utf8 <= MAX_PRINT_ARG_BYTES

        # Mandatory blocks are 100% intact (never truncated!)
        assert mandatory_snapshot in composed
        assert STATE_INSPECTION_GUARD in composed
        # Newest turns kept, oldest turns trimmed!
        assert "USER_TURN_5" in composed
        assert "USER_TURN_4" in composed
        assert "USER_TURN_0" not in composed
        assert "USER_TURN_1" not in composed

        # Recover mode on failed apply turn preserves write action & snapshot
        _, rec_action, rec_disp, rec_prompt = compose_fork_prompt(
            source_title="Source",
            completed_pairs=[("u0", "a0")],
            action="recover",
            local_date=local_date,
            clock_line=clock_line,
            sync_note=None,
            user_message=None,
            proposal_snapshot_text=mandatory_snapshot,
            failed_user_display_text="Apply: custom adjustment",
            failed_turn_action="apply",
        )
        assert rec_action == "apply"
        assert rec_disp == "Apply: custom adjustment"
        assert mandatory_snapshot in rec_prompt
        assert STATE_INSPECTION_GUARD in rec_prompt

        # Recover mode on failed message turn with zero prior history pairs + fork(message)
        _, rec_m_act, rec_m_disp, rec_m_prompt = compose_fork_prompt(
            source_title="Source",
            completed_pairs=[],
            action="recover",
            local_date=local_date,
            clock_line=clock_line,
            sync_note=None,
            user_message=None,
            proposal_snapshot_text=None,
            failed_user_display_text="Check 2030-01-16",
            failed_turn_action="message",
        )
        assert rec_m_act == "message"
        assert rec_m_disp == "Check 2030-01-16"
        assert "<prior_conversation>" not in rec_m_prompt
        assert STATE_INSPECTION_GUARD in rec_m_prompt

        _, msg_act, msg_disp, msg_prompt = compose_fork_prompt(
            source_title="Source",
            completed_pairs=[("u0", "a0")],
            action="message",
            local_date=local_date,
            clock_line=clock_line,
            sync_note=None,
            user_message="Continue in read-only mode",
            proposal_snapshot_text=None,
        )
        assert msg_act == "message"
        assert msg_disp == "Continue in read-only mode"
        assert STATE_INSPECTION_GUARD in msg_prompt

        with pytest.raises(ValueError, match="Unsupported fork action"):
            compose_fork_prompt(
                source_title="Source",
                completed_pairs=[],
                action="invalid",
                local_date=local_date,
                clock_line=clock_line,
                sync_note=None,
                user_message=None,
                proposal_snapshot_text=None,
            )

        # Mandatory payload alone exceeding 98,304 UTF-8 bytes raises PromptTooLargeError
        oversized_snapshot = "<approved_proposal_snapshot>" + ("Z" * MAX_PRINT_ARG_BYTES) + "</approved_proposal_snapshot>"
        with pytest.raises(PromptTooLargeError):
            compose_fork_prompt(
                source_title="Source",
                completed_pairs=pairs,
                action="apply",
                local_date=local_date,
                clock_line=clock_line,
                sync_note=None,
                user_message=None,
                proposal_snapshot_text=oversized_snapshot,
            )


# ==================== 8. Golden Wire Contract Verification ====================


EXPECTED_REQUEST_GOLDENS = {
    "create-thread-request.json": CreateThreadRequest,
    "post-message-request.json": PostMessageRequest,
    "post-apply-request.json": PostMessageRequest,
    "stop-turn-request.json": StopTurnRequest,
    "retry-turn-request.json": RetryTurnRequest,
    "fork-thread-request.json": ForkThreadRequest,
    "dismiss-proposal-request.json": DismissProposalRequest,
}

EXPECTED_RESPONSE_GOLDENS = {
    "config-response.json",
    "starters-response.json",
    "active-running-response.json",
    "active-idle-response.json",
    "attempt-receipt-response.json",
    "threads-list-response.json",
    "thread-detail-response.json",
    "turn-admission-response.json",
    "stop-turn-response.json",
    "dismiss-proposal-response.json",
    "delete-thread-response.json",
}

EXPECTED_ERROR_GOLDENS = {
    "error-404-thread-not-found.json",
    "error-404-starter-not-found.json",
    "error-404-attempt-not-found.json",
    "error-404-unmounted.json",
    "error-409-busy.json",
    "error-409-stale-proposal.json",
    "error-409-unresumable-thread.json",
    "error-409-invalid-retry-state.json",
    "error-409-attempt-mismatch.json",
    "error-409-stop-in-progress.json",
    "error-409-request-id-conflict.json",
    "error-409-thread-active.json",
    "error-422-validation-error.json",
    "error-422-schema-array.json",
}


@pytest.mark.unit
class TestGoldenWireContract:
    def test_golden_inventory_far_future_dates_and_no_nulls(self):
        assert (GOLDEN_DIR / "README.md").is_file()
        actual_jsons = {p.name for p in GOLDEN_DIR.glob("*.json")}
        expected_all = (
            set(EXPECTED_REQUEST_GOLDENS) | EXPECTED_RESPONSE_GOLDENS | EXPECTED_ERROR_GOLDENS
        )
        assert actual_jsons == expected_all

        # Every calendar date across all golden JSONs and NDJSON streams must be >= 2030
        for folder, pattern in ((GOLDEN_DIR, "*.json"), (STREAMS_DIR, "*.jsonl")):
            files = list(folder.glob(pattern))
            assert files, f"No {pattern} files in {folder}"
            for fpath in files:
                text = fpath.read_text(encoding="utf-8")
                years = [int(y) for y in re.findall(r"\b(\d{4})-\d{2}-\d{2}\b", text)]
                assert all(year >= 2030 for year in years), f"Non-2030+ date in {fpath.name}: {years}"

        # Omit-never-null invariant on every request, response, and error JSON
        for name in sorted(expected_all):
            parsed = json.loads((GOLDEN_DIR / name).read_text(encoding="utf-8"))
            _assert_no_nulls(parsed, name)

    @pytest.mark.parametrize(("filename", "model_cls"), sorted(EXPECTED_REQUEST_GOLDENS.items()))
    def test_request_goldens_match_pydantic_and_android_dto_key_order(self, filename, model_cls):
        raw = json.loads((GOLDEN_DIR / filename).read_text(encoding="utf-8"))
        parsed = model_cls.model_validate(raw)
        dumped = parsed.model_dump(exclude_none=True)
        _assert_exact_dict_and_key_order(dumped, raw, filename)

    def test_all_response_and_error_goldens_match_live_fastapi_endpoints(
        self, tmp_path, monkeypatch
    ):
        def golden(name: str) -> object:
            return json.loads((GOLDEN_DIR / name).read_text(encoding="utf-8"))

        # Configure binaries: agy + claude available, codex unavailable
        agy_bin = _make_executable(tmp_path / "bin" / "agy")
        claude_bin = _make_executable(tmp_path / "bin" / "claude")
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(agy_bin))
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))
        monkeypatch.setenv("ASSISTANT_CODEX_BIN", str(tmp_path / "bin" / "no-codex"))

        cfg_path = tmp_path / "assistant.json"
        cfg_path.write_text(
            json.dumps(
                {
                    "starters": [
                        {
                            "id": "weekly_summary",
                            "label": "Weekly summary",
                            "description": "Summarize scheduled workouts, HR captures, and recovery entries",
                            "requires_input": False,
                            "prompt_template": "Workflow: Weekly summary.",
                        },
                        {
                            "id": "recovery_check",
                            "label": "Recovery check",
                            "description": "Compare latest readiness signals against upcoming scheduled load",
                            "requires_input": False,
                            "icon": "heart",
                            "prompt_template": "Workflow: Recovery check.",
                        },
                    ]
                }
            ),
            encoding="utf-8",
        )
        monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(cfg_path))

        db_path = tmp_path / "assistant.db"
        router = create_router(
            db_path,
            coach_db_path=tmp_path / "coach.db",
            journal_db_path=tmp_path / "journal.db",
            hr_db_path=tmp_path / "hr.db",
        )
        app = FastAPI()
        app.include_router(router, prefix="/api/assistant")
        client = TestClient(app)
        coordinator = router.state_coordinator
        acc = coordinator.acc

        # 1. GET /config -> config-response.json
        r_cfg = client.get("/api/assistant/config")
        assert r_cfg.status_code == 200
        _assert_exact_dict_and_key_order(r_cfg.json(), golden("config-response.json"), "config")

        # 2. GET /starters -> starters-response.json
        r_st = client.get("/api/assistant/starters")
        assert r_st.status_code == 200
        _assert_exact_dict_and_key_order(r_st.json(), golden("starters-response.json"), "starters")

        # 3. GET /active (idle) -> active-idle-response.json
        r_idle = client.get("/api/assistant/active")
        assert r_idle.status_code == 200
        _assert_exact_dict_and_key_order(r_idle.json(), golden("active-idle-response.json"), "idle")

        # 4. Seed threads 7 & 8 + messages 11..16 + attempt_receipts + request_dedup
        with acc.get_db() as conn:
            with immediate_transaction(conn) as cur:
                # Thread 7 (first configured for threads-list-response.json check, then detail)
                cur.execute(
                    """
                    INSERT INTO threads
                        (id, title, provider, model, provider_session_id, starter_id,
                         forked_from_id, open_proposal_message_id,
                         created_at, updated_at)
                    VALUES
                        (7, 'Move workout: Move 2030-01-16 strength session to 2030-01-18',
                         'codex', NULL, 'sid-codex-7', 'move_workout',
                         NULL, 12,
                         '2030-01-15T18:30:00.123456Z', '2030-01-15T18:31:05.654321Z'),
                        (8, 'Move workout: Move 2030-01-16 strength session to 2030-01-18',
                         'claude', 'sonnet', 'sid-claude-8', NULL,
                         7, NULL,
                         '2030-01-15T18:42:00.123456Z', '2030-01-15T18:43:10.654321Z')
                    """
                )
                cur.execute(
                    """
                    INSERT INTO messages
                        (id, thread_id, ordinal, role, action, display_text,
                         response_markdown, attempt_id, attempt_num, status,
                         progress_step, error_message,
                         created_at, started_at, completed_at)
                    VALUES
                        (11, 7, 0, 'user', 'message',
                         'Move workout: Move 2030-01-16 strength session to 2030-01-18',
                         NULL, '', 1, 'completed', NULL, NULL,
                         '2030-01-15T18:30:00.123456Z', '2030-01-15T18:30:00.123456Z',
                         '2030-01-15T18:30:00.123456Z'),
                        (12, 7, 1, 'assistant', 'message', '',
                         '[ok] `2030-01-16` strength session has no plan-linked logs and `2030-01-18` is free.\n\nProposed change: move `2030-01-16` to `2030-01-18`.',
                         '22222222-3333-4444-8555-666666666660', 1, 'completed', NULL, NULL,
                         '2030-01-15T18:30:00.123456Z', '2030-01-15T18:30:00.123456Z',
                         '2030-01-15T18:31:05.654321Z')
                    """
                )
                cur.execute(
                    """
                    INSERT INTO attempt_receipts
                        (attempt_id, thread_id, message_id, status, completed_at)
                    VALUES
                        ('22222222-3333-4444-8555-666666666664', 8, 18, 'completed',
                         '2030-01-15T18:43:10.654321Z'),
                        ('22222222-3333-4444-8555-666666666663', 7, 16, 'cancelled',
                         '2030-01-15T18:40:05.000000Z')
                    """
                )

        # 5. GET /threads -> threads-list-response.json
        r_list = client.get("/api/assistant/threads")
        assert r_list.status_code == 200
        _assert_exact_dict_and_key_order(
            r_list.json(), golden("threads-list-response.json"), "threads_list"
        )

        # 6. GET /attempts/{id} -> attempt-receipt-response.json
        r_rec = client.get("/api/assistant/attempts/22222222-3333-4444-8555-666666666664")
        assert r_rec.status_code == 200
        _assert_exact_dict_and_key_order(
            r_rec.json(), golden("attempt-receipt-response.json"), "attempt_receipt"
        )

        # 7. POST /threads/7/stop (idempotent settled receipt) -> stop-turn-response.json
        r_stop = client.post(
            "/api/assistant/threads/7/stop",
            json=golden("stop-turn-request.json"),
        )
        assert r_stop.status_code == 200
        _assert_exact_dict_and_key_order(
            r_stop.json(), golden("stop-turn-response.json"), "stop_turn"
        )

        # 8. DELETE /threads/8 -> delete-thread-response.json
        r_del = client.delete("/api/assistant/threads/8")
        assert r_del.status_code == 200
        _assert_exact_dict_and_key_order(
            r_del.json(), golden("delete-thread-response.json"), "delete_thread"
        )

        # 9. Error checks while thread 7 has latest completed turn (ordinal 1, open proposal 12)
        with acc.get_db() as conn:
            with immediate_transaction(conn) as cur:
                cur.execute(
                    "UPDATE threads SET provider = 'agy', model = 'gemini-4-carbon-high' WHERE id = 7"
                )

        r_inv_retry = client.post(
            "/api/assistant/threads/7/retry",
            json={"expected_attempt_id": "22222222-3333-4444-8555-666666666660"},
        )
        assert r_inv_retry.status_code == 409
        _assert_exact_dict_and_key_order(
            r_inv_retry.json(), golden("error-409-invalid-retry-state.json"), "err_invalid_retry"
        )

        r_mismatch = client.post(
            "/api/assistant/threads/7/retry",
            json=golden("retry-turn-request.json"),
        )
        assert r_mismatch.status_code == 409
        _assert_exact_dict_and_key_order(
            r_mismatch.json(), golden("error-409-attempt-mismatch.json"), "err_attempt_mismatch"
        )

        r_stale = client.post(
            "/api/assistant/threads/7/dismiss-proposal",
            json={"proposal_message_id": 999},
        )
        assert r_stale.status_code == 409
        _assert_exact_dict_and_key_order(
            r_stale.json(), golden("error-409-stale-proposal.json"), "err_stale_proposal"
        )

        # 10. POST /threads/7/dismiss-proposal -> dismiss-proposal-response.json
        r_dismiss = client.post(
            "/api/assistant/threads/7/dismiss-proposal",
            json=golden("dismiss-proposal-request.json"),
        )
        assert r_dismiss.status_code == 200
        _assert_exact_dict_and_key_order(
            r_dismiss.json(), golden("dismiss-proposal-response.json"), "dismiss_proposal"
        )

        # 11. Advance thread 7 to 3-turn running snapshot for thread-detail & active-running
        with acc.get_db() as conn:
            with immediate_transaction(conn) as cur:
                cur.execute(
                    """
                    UPDATE threads
                       SET provider = 'agy',
                           model = 'gemini-4-carbon-high',
                           open_proposal_message_id = 12,
                           updated_at = '2030-01-15T18:40:00.123456Z'
                     WHERE id = 7
                    """
                )
                cur.execute(
                    """
                    INSERT INTO messages
                        (id, thread_id, ordinal, role, action, display_text,
                         response_markdown, attempt_id, attempt_num, status,
                         progress_step, error_message,
                         created_at, started_at, completed_at)
                    VALUES
                        (13, 7, 2, 'user', 'message',
                         'Also check if 2030-01-19 is free instead',
                         NULL, '', 1, 'completed', NULL, NULL,
                         '2030-01-15T18:32:00.123456Z', '2030-01-15T18:32:00.123456Z',
                         '2030-01-15T18:32:00.123456Z'),
                        (14, 7, 3, 'assistant', 'message', '',
                         NULL, '22222222-3333-4444-8555-666666666662', 2, 'failed',
                         NULL, 'Assistant turn timed out after 360s',
                         '2030-01-15T18:32:00.123456Z', '2030-01-15T18:32:10.123456Z',
                         '2030-01-15T18:38:10.123456Z'),
                        (15, 7, 4, 'user', 'message',
                         'Check 2030-01-19 availability',
                         NULL, '', 1, 'completed', NULL, NULL,
                         '2030-01-15T18:40:00.123456Z', '2030-01-15T18:40:00.123456Z',
                         '2030-01-15T18:40:00.123456Z'),
                        (16, 7, 5, 'assistant', 'message', '',
                         NULL, '22222222-3333-4444-8555-666666666663', 1, 'running',
                         'Running coach-localdb · get_workout_plan (2030-01-19)', NULL,
                         '2030-01-15T18:40:00.123456Z', '2030-01-15T18:40:00.123456Z',
                         NULL)
                    """
                )
                cur.execute("DELETE FROM attempt_receipts WHERE attempt_id = '22222222-3333-4444-8555-666666666663'")

        # Register live AttemptState so coordinator keeps attempt 16 live during GETs
        live_state = AttemptState(
            thread_id=7,
            message_id=16,
            ordinal=5,
            attempt_id="22222222-3333-4444-8555-666666666663",
            attempt_num=1,
            provider="agy",
            binary_path=agy_bin,
            model="gemini-4-carbon-high",
            action="message",
            provider_session_id="sid-agy-7",
            prompt="prompt",
            turn_timeout_sec=360,
            external_mcp_servers={},
        )
        coordinator.active_attempt = live_state

        try:
            # GET /active (running) -> active-running-response.json
            r_act = client.get("/api/assistant/active")
            assert r_act.status_code == 200
            _assert_exact_dict_and_key_order(
                r_act.json(), golden("active-running-response.json"), "active_running"
            )

            # GET /threads/7 -> thread-detail-response.json
            r_det = client.get("/api/assistant/threads/7")
            assert r_det.status_code == 200
            _assert_exact_dict_and_key_order(
                r_det.json(), golden("thread-detail-response.json"), "thread_detail"
            )

            # 409 busy when attempting another turn while live_state owns the slot
            r_busy = client.post(
                "/api/assistant/threads",
                json={"provider": "agy", "message": "Another session"},
            )
            assert r_busy.status_code == 409
            _assert_exact_dict_and_key_order(
                r_busy.json(), golden("error-409-busy.json"), "err_busy"
            )

            # 409 thread_active on DELETE /threads/7 while running
            r_tactive = client.delete("/api/assistant/threads/7")
            assert r_tactive.status_code == 409
            _assert_exact_dict_and_key_order(
                r_tactive.json(), golden("error-409-thread-active.json"), "err_thread_active"
            )

            # 409 stop_in_progress when done_event is unset andsettled_receipt_box is [None]
            live_state.done_event.set()
            live_state.settled_receipt_box[0] = None
            r_stop_prog = client.post(
                "/api/assistant/threads/7/stop",
                json=golden("stop-turn-request.json"),
            )
            assert r_stop_prog.status_code == 409
            _assert_exact_dict_and_key_order(
                r_stop_prog.json(), golden("error-409-stop-in-progress.json"), "err_stop_prog"
            )
        finally:
            coordinator.active_attempt = None

        # Mark message 16 completed & create an unresumable thread 9
        with acc.get_db() as conn:
            with immediate_transaction(conn) as cur:
                cur.execute("UPDATE messages SET status = 'completed' WHERE id = 16")
                cur.execute(
                    """
                    INSERT INTO threads
                        (id, title, provider, model, provider_session_id, starter_id,
                         forked_from_id, open_proposal_message_id,
                         created_at, updated_at)
                    VALUES
                        (9, 'Failed Turn 1', 'agy', 'gemini-4-carbon-high', NULL, NULL,
                         NULL, NULL,
                         '2030-01-15T18:50:00.123456Z', '2030-01-15T18:50:05.123456Z')
                    """
                )

        # 12. Remaining error goldens + 201 turn-admission-response.json
        r_unresumable = client.post(
            "/api/assistant/threads/9/messages",
            json=golden("post-message-request.json"),
        )
        assert r_unresumable.status_code == 409
        _assert_exact_dict_and_key_order(
            r_unresumable.json(), golden("error-409-unresumable-thread.json"), "err_unresumable"
        )

        r_404_thread = client.get("/api/assistant/threads/9999")
        assert r_404_thread.status_code == 404
        _assert_exact_dict_and_key_order(
            r_404_thread.json(), golden("error-404-thread-not-found.json"), "err_404_thread"
        )

        r_404_starter = client.post(
            "/api/assistant/threads",
            json={"provider": "agy", "starter_id": "unknown_starter", "message": "Hello"},
        )
        assert r_404_starter.status_code == 404
        _assert_exact_dict_and_key_order(
            r_404_starter.json(), golden("error-404-starter-not-found.json"), "err_404_starter"
        )

        r_404_attempt = client.get(
            "/api/assistant/attempts/99999999-9999-4999-8999-999999999999"
        )
        assert r_404_attempt.status_code == 404
        _assert_exact_dict_and_key_order(
            r_404_attempt.json(), golden("error-404-attempt-not-found.json"), "err_404_attempt"
        )

        r_422_val = client.post(
            "/api/assistant/threads",
            json={"provider": "agy", "message": "   "},
        )
        assert r_422_val.status_code == 422
        _assert_exact_dict_and_key_order(
            r_422_val.json(), golden("error-422-validation-error.json"), "err_422_val"
        )

        r_422_schema = client.post("/api/assistant/threads/7/stop", json={})
        assert r_422_schema.status_code == 422
        _assert_exact_dict_and_key_order(
            r_422_schema.json(), golden("error-422-schema-array.json"), "err_422_schema"
        )

        # Unmounted router (WELLNESS_DISABLED_MODULES=assistant) -> bare FastAPI 404
        unmounted_client = TestClient(FastAPI())
        r_unmounted = unmounted_client.get("/api/assistant/config")
        assert r_unmounted.status_code == 404
        _assert_exact_dict_and_key_order(
            r_unmounted.json(), golden("error-404-unmounted.json"), "err_404_unmounted"
        )

        # 201 turn-admission-response.json + 409 request_id_conflict via request_dedup
        create_req = golden("create-thread-request.json")
        assert isinstance(create_req, dict)
        payload_for_hash = {
            "provider": create_req.get("provider"),
            "model": create_req.get("model"),
            "starter_id": create_req.get("starter_id"),
            "sync_note": create_req.get("sync_note"),
            "message": create_req.get("message"),
        }
        payload_hash = hashlib.sha256(
            json.dumps(payload_for_hash, sort_keys=True, separators=(",", ":")).encode("utf-8")
        ).hexdigest()
        admission_golden = golden("turn-admission-response.json")
        with acc.get_db() as conn:
            with immediate_transaction(conn) as cur:
                cur.execute(
                    """
                    INSERT INTO request_dedup
                        (client_request_id, method_path, payload_hash, receipt_json, created_at)
                    VALUES (?, 'POST /threads', ?, ?, ?)
                    """,
                    (
                        create_req["client_request_id"],
                        payload_hash,
                        json.dumps(admission_golden, separators=(",", ":")),
                        datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
                    ),
                )

        # Exact request_dedup replay returns 201 turn-admission-response.json
        r_201 = client.post("/api/assistant/threads", json=create_req)
        assert r_201.status_code == 201
        _assert_exact_dict_and_key_order(
            r_201.json(), admission_golden, "turn_admission_replay"
        )

        # Also verify live 201 admission mints the exact same schema & key order
        async def _noop_run_attempt(_state):
            return None

        with (
            patch.object(coordinator, "run_attempt", side_effect=_noop_run_attempt),
            patch("modules.assistant.get_utc_now", return_value="2030-01-15T18:30:00.123456Z"),
            patch(
                "modules.assistant.uuid.uuid4",
                return_value="22222222-3333-4444-8555-666666666660",
            ),
        ):
            r_live_201 = client.post(
                "/api/assistant/threads",
                json={"provider": "agy", "message": "Synthetic live admission check"},
            )
            assert r_live_201.status_code == 201
            live_json = r_live_201.json()
            assert list(live_json.keys()) == list(admission_golden.keys())
            assert [type(v) for v in live_json.values()] == [
                type(v) for v in admission_golden.values()
            ]
            assert live_json["status"] == "pending"
            assert live_json["attempt_num"] == 1
            assert live_json["started_at"] == "2030-01-15T18:30:00.123456Z"
            coordinator.active_attempt = None

        # Reusing the same client_request_id with different parameters -> 409 request_id_conflict
        r_conflict = client.post(
            "/api/assistant/threads",
            json={
                "client_request_id": create_req["client_request_id"],
                "provider": "claude",
                "message": "Different payload on same client_request_id",
            },
        )
        assert r_conflict.status_code == 409
        _assert_exact_dict_and_key_order(
            r_conflict.json(),
            golden("error-409-request-id-conflict.json"),
            "err_request_id_conflict",
        )
