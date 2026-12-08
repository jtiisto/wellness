"""Unit tests for CLI-reported model lists (`modules.assistant_models`) and the
list precedence in `load_assistant_config` (ARCHITECTURE "Model lists").

Every output below is synthetic. The autouse `isolate_assistant_env` fixture
stubs `run_listing`; the runner tests call the real one, captured at import,
against fake scripts in `tmp_path`. Async code runs on a worker-thread loop so
it never shares the main thread with pytest-playwright.
"""
from __future__ import annotations

import asyncio
import json
import os
import threading
import time
from pathlib import Path
from typing import Any

import pytest

from modules import assistant_models
from modules.assistant_config import load_assistant_config
from modules.assistant_models import parse_agy_models, parse_codex_models

pytestmark = pytest.mark.unit

_REAL_RUN_LISTING = assistant_models.run_listing

CODEX_OUTPUT = json.dumps(
    {
        "models": [
            {"slug": "gpt-synthetic-b", "visibility": "list", "priority": 2},
            {"slug": "gpt-synthetic-hidden", "visibility": "hide", "priority": 0},
            {"slug": "gpt-synthetic-a", "visibility": "list", "priority": 1},
            {"slug": "gpt-synthetic-c", "visibility": "list", "priority": 3},
        ]
    }
)
AGY_OUTPUT = (
    "gemini-4-carbon-high\tGemini 4 Carbon (High)\n"
    "gemini-4-neon-medium\tGemini 4 Neon (Medium)\n"
    "\n"
    "gemini-4-carbon-medium\tGemini 4 Carbon (Medium)\n"
    "gemini-4-line-without-tab-medium\n"
)


def _run(coro, watchdog_sec: float = 30.0):
    """Run `coro` on its own loop in a worker thread, failing after `watchdog_sec`."""
    box: dict[str, Any] = {}

    def _target():
        try:
            box["value"] = asyncio.run(asyncio.wait_for(coro, watchdog_sec))
        except BaseException as exc:
            box["exc"] = exc

    t = threading.Thread(target=_target)
    t.start()
    t.join()
    if "exc" in box:
        raise box["exc"]
    return box.get("value")


def _script(path: Path, body: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("#!/bin/sh\n" + body, encoding="utf-8")
    path.chmod(0o755)
    return path


class FakeRunner:
    """Stands in for `run_listing`: canned output per binary name, call log."""

    def __init__(self, outputs: dict[str, str | None], delay: float = 0.0):
        self.outputs = outputs
        self.delay = delay
        self.calls: list[tuple[str, tuple[str, ...], dict[str, str]]] = []
        self.in_flight = 0
        self.max_in_flight = 0

    async def __call__(self, binary, args, env):
        self.calls.append((Path(binary).name, tuple(args), env))
        self.in_flight += 1
        self.max_in_flight = max(self.max_in_flight, self.in_flight)
        try:
            if self.delay:
                await asyncio.sleep(self.delay)
            out = self.outputs.get(Path(binary).name)
            if isinstance(out, BaseException):
                raise out
            return out
        finally:
            self.in_flight -= 1

    def count(self, name: str) -> int:
        return sum(1 for c in self.calls if c[0] == name)


@pytest.fixture
def cli_bins(tmp_path, monkeypatch):
    codex = _script(tmp_path / "bin" / "codex", "exit 0\n")
    agy = _script(tmp_path / "bin" / "agy", "exit 0\n")
    monkeypatch.setenv("ASSISTANT_CODEX_BIN", str(codex))
    monkeypatch.setenv("ASSISTANT_AGY_BIN", str(agy))
    return {"codex": codex, "agy": agy}


@pytest.fixture
def clock(monkeypatch):
    now = [1000.0]
    monkeypatch.setattr(assistant_models, "_clock", lambda: now[0])
    return now


def _install(monkeypatch, runner: FakeRunner) -> FakeRunner:
    monkeypatch.setattr(assistant_models, "run_listing", runner)
    return runner


# ==================== Parsers ====================


class TestParsers:
    def test_codex_keeps_listed_slugs_in_priority_order(self):
        assert parse_codex_models(CODEX_OUTPUT) == [
            "gpt-synthetic-a",
            "gpt-synthetic-b",
            "gpt-synthetic-c",
        ]

    @pytest.mark.parametrize(
        "text",
        [
            "",
            "not json",
            "[]",
            '{"other": []}',
            '{"models": "gpt-synthetic-a"}',
            '{"models": [1, 2]}',
            '{"models": [{"slug": "a", "visibility": "list", "priority": "x"},'
            ' {"slug": "b", "visibility": "list", "priority": 1}]}',
        ],
    )
    def test_codex_malformed_returns_empty(self, text):
        assert parse_codex_models(text) == []

    def test_codex_skips_entries_without_string_slug_and_all_hidden(self):
        text = json.dumps(
            {
                "models": [
                    {"slug": 7, "visibility": "list", "priority": 1},
                    {"slug": "  ", "visibility": "list", "priority": 2},
                    {"visibility": "list", "priority": 3},
                    {"slug": "gpt-synthetic-hidden", "visibility": "hide", "priority": 4},
                ]
            }
        )
        assert parse_codex_models(text) == []

    def test_agy_keeps_medium_ids_in_cli_order(self):
        assert parse_agy_models(AGY_OUTPUT) == [
            "gemini-4-neon-medium",
            "gemini-4-carbon-medium",
        ]

    def test_codex_ids_are_trimmed_deduplicated_and_unsafe_ones_dropped(self):
        slugs = [" gpt-synthetic-a ", "gpt-synthetic-a", "-x", "a b", "gpt-\x00nul", "gpt-synthetic-b"]
        text = json.dumps(
            {"models": [{"slug": s, "visibility": "list", "priority": i} for i, s in enumerate(slugs)]}
        )
        assert parse_codex_models(text) == ["gpt-synthetic-a", "gpt-synthetic-b"]

    def test_agy_ids_are_deduplicated_and_unsafe_ones_dropped(self):
        text = (
            "gemini-4-neon-medium\tGemini 4 Neon (Medium)\n"
            " gemini-4-neon-medium \tGemini 4 Neon again\n"
            "gemini-4 split-medium\tSpace inside\n"
            "gemini-4-\x01ctl-medium\tControl char\n"
            "gemini-4-carbon-medium\tGemini 4 Carbon (Medium)\n"
        )
        assert parse_agy_models(text) == ["gemini-4-neon-medium", "gemini-4-carbon-medium"]

    def test_agy_keeps_gemini_family_only(self):
        text = (
            "claude-opus-5-5-medium\tClaude Opus 5.5 (Medium)\n"
            "gemini-4-neon-medium\tGemini 4 Neon (Medium)\n"
            "gemini-pro-orchestrator\tGemini Pro Orchestrator\n"
            "gemini-4-carbon-medium\tGemini 4 Carbon (Medium)\n"
            "claude-sonnet-5-5-medium\tClaude Sonnet 5.5 (Medium)\n"
            "gemini-4-carbon-high\tGemini 4 Carbon (High)\n"
            "gemini-4-hydrogen-medium\tGemini 4 Hydrogen (Medium)\n"
        )
        assert parse_agy_models(text) == [
            "gemini-4-neon-medium",
            "gemini-4-carbon-medium",
            "gemini-4-hydrogen-medium",
        ]

    @pytest.mark.parametrize(
        "text", ["", "\n\n", "gemini-4-notab-medium\n", "x-high\tX (High)\n"]
    )
    def test_agy_empty_or_malformed_returns_empty(self, text):
        assert parse_agy_models(text) == []


# ==================== List precedence & default model ====================


class TestListPrecedence:
    def _cfg(self, tmp_path, providers=None):
        path = tmp_path / "assistant.json"
        if providers is not None:
            path.write_text(json.dumps({"providers": providers}), encoding="utf-8")
        return path

    def test_pin_beats_discovered_beats_builtin(self, tmp_path):
        path = self._cfg(tmp_path, {"codex": {"models": ["gpt-synthetic-pinned"]}})
        cfg = load_assistant_config(
            path,
            discovered={"codex": ["gpt-synthetic-a"], "agy": ["gemini-4-neon-medium"]},
        )
        assert cfg.providers["codex"].models == ("gpt-synthetic-pinned",)
        assert cfg.providers["agy"].models == ("gemini-4-neon-medium",)
        assert cfg.providers["claude"].models == ("fable", "opus", "sonnet")

    def test_empty_discovered_falls_back_to_builtin(self, tmp_path):
        cfg = load_assistant_config(self._cfg(tmp_path), discovered={"agy": [], "codex": ()})
        assert cfg.providers["agy"].models == ("gemini-4-carbon-medium",)
        assert cfg.providers["codex"].models == ()
        assert cfg.providers["codex"].default_model is None

    def test_pinned_empty_list_stays_empty(self, tmp_path):
        path = self._cfg(tmp_path, {"codex": {"models": []}, "agy": {"models": []}})
        cfg = load_assistant_config(
            path, discovered={"codex": ["gpt-synthetic-a"], "agy": ["gemini-4-carbon-medium"]}
        )
        assert cfg.providers["codex"].models == ()
        assert cfg.providers["codex"].default_model is None
        assert cfg.providers["agy"].models == ()
        assert cfg.providers["agy"].default_model is None

    def test_agy_default_is_carbon_medium_when_listed_else_first(self, tmp_path):
        listed = load_assistant_config(
            self._cfg(tmp_path),
            discovered={"agy": ["gemini-4-neon-medium", "gemini-4-carbon-medium"]},
        )
        assert listed.providers["agy"].default_model == "gemini-4-carbon-medium"
        assert listed.providers["agy"].models == ("gemini-4-neon-medium", "gemini-4-carbon-medium")

        unlisted = load_assistant_config(
            self._cfg(tmp_path), discovered={"agy": ["gemini-5-ember-medium", "gemini-4-neon-medium"]}
        )
        assert unlisted.providers["agy"].default_model == "gemini-5-ember-medium"

    def test_codex_default_is_first_discovered_entry(self, tmp_path):
        cfg = load_assistant_config(
            self._cfg(tmp_path), discovered={"codex": ["gpt-synthetic-a", "gpt-synthetic-b"]}
        )
        assert cfg.providers["codex"].default_model == "gpt-synthetic-a"

    def test_configured_default_missing_from_discovered_is_prepended(self, tmp_path):
        path = self._cfg(tmp_path, {"codex": {"default_model": "gpt-synthetic-z"}})
        cfg = load_assistant_config(path, discovered={"codex": ["gpt-synthetic-a"]})
        assert cfg.providers["codex"].default_model == "gpt-synthetic-z"
        assert cfg.providers["codex"].models == ("gpt-synthetic-z", "gpt-synthetic-a")


# ==================== discover_models cache ====================


class TestDiscoverCache:
    def test_constants_are_pinned(self):
        assert assistant_models.LISTING_TIMEOUT_SEC == 10.0
        assert assistant_models.GOOD_TTL_SEC == 600.0
        assert assistant_models.RETRY_AFTER_SEC == 60.0

    @pytest.mark.parametrize(
        ("codex_output", "exc_name"),
        [
            (ValueError("synthetic-secret-output"), "ValueError"),
            ('{"models": ' + "[" * 200_000 + "]" * 200_000 + "}", "RecursionError"),
        ],
    )
    def test_unexpected_error_is_a_failed_listing_not_a_failed_request(
        self, cli_bins, clock, monkeypatch, caplog, codex_output, exc_name
    ):
        runner = _install(monkeypatch, FakeRunner({"codex": codex_output, "agy": AGY_OUTPUT}))
        with caplog.at_level("WARNING", logger="modules.assistant_models"):
            got = _run(assistant_models.discover_models())
        assert got == {"agy": ("gemini-4-neon-medium", "gemini-4-carbon-medium")}
        warnings = [r.getMessage() for r in caplog.records if r.name == "modules.assistant_models"]
        assert warnings == [f"Model listing for codex failed: {exc_name}"]

        clock[0] += 59
        _run(assistant_models.discover_models())
        assert runner.count("codex") == 1
        clock[0] += 1
        runner.outputs["codex"] = CODEX_OUTPUT
        assert "codex" in _run(assistant_models.discover_models())
        assert runner.count("codex") == 2 and runner.count("agy") == 1

    def test_windows_count_from_the_end_of_the_listing(self, cli_bins, clock, monkeypatch):
        outputs = {"codex": None, "agy": AGY_OUTPUT}
        calls: list[str] = []

        async def _slow_runner(binary, args, env):
            calls.append(Path(binary).name)
            clock[0] += 10  # the listing "takes" 10 s
            return outputs[Path(binary).name]

        monkeypatch.setattr(assistant_models, "run_listing", _slow_runner)
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(cli_bins["codex"].parent / "missing-agy"))
        start = clock[0]
        _run(assistant_models.discover_models())  # codex fails, ending at start + 10
        assert calls == ["codex"]
        clock[0] = start + 69
        _run(assistant_models.discover_models())
        assert calls == ["codex"]  # 59 s after the end: not yet
        outputs["codex"] = CODEX_OUTPUT
        clock[0] = start + 70
        _run(assistant_models.discover_models())  # succeeds, ending at start + 80
        assert calls == ["codex", "codex"]
        clock[0] = start + 679
        _run(assistant_models.discover_models())
        assert calls == ["codex", "codex"]  # 599 s after the end: still good
        clock[0] = start + 680
        _run(assistant_models.discover_models())
        assert calls == ["codex", "codex", "codex"]

    def test_good_list_reused_within_ten_minutes_then_refreshed(self, cli_bins, clock, monkeypatch):
        runner = _install(monkeypatch, FakeRunner({"codex": CODEX_OUTPUT, "agy": AGY_OUTPUT}))
        first = _run(assistant_models.discover_models())
        assert first == {
            "codex": ("gpt-synthetic-a", "gpt-synthetic-b", "gpt-synthetic-c"),
            "agy": ("gemini-4-neon-medium", "gemini-4-carbon-medium"),
        }
        assert {c[1] for c in runner.calls} == {("debug", "models"), ("models",)}

        clock[0] += 599
        assert _run(assistant_models.discover_models()) == first
        assert len(runner.calls) == 2

        runner.outputs["codex"] = json.dumps(
            {"models": [{"slug": "gpt-synthetic-new", "visibility": "list", "priority": 1}]}
        )
        clock[0] += 1
        refreshed = _run(assistant_models.discover_models())
        assert len(runner.calls) == 4
        assert refreshed["codex"] == ("gpt-synthetic-new",)

    def test_failure_keeps_last_good_and_retries_after_sixty_seconds(
        self, cli_bins, clock, monkeypatch
    ):
        runner = _install(monkeypatch, FakeRunner({"codex": CODEX_OUTPUT, "agy": AGY_OUTPUT}))
        good = _run(assistant_models.discover_models())

        clock[0] += 600
        runner.outputs = {"codex": None, "agy": "unparsable output\n"}
        assert _run(assistant_models.discover_models()) == good
        assert runner.count("codex") == 2 and runner.count("agy") == 2

        clock[0] += 59
        assert _run(assistant_models.discover_models()) == good
        assert runner.count("codex") == 2 and runner.count("agy") == 2

        clock[0] += 1
        runner.outputs = {"codex": CODEX_OUTPUT, "agy": None}
        assert _run(assistant_models.discover_models()) == good
        assert runner.count("codex") == 3 and runner.count("agy") == 3

    def test_failure_without_any_good_list_reports_nothing(self, cli_bins, clock, monkeypatch):
        runner = _install(monkeypatch, FakeRunner({"codex": None, "agy": ""}))
        assert _run(assistant_models.discover_models()) == {}
        clock[0] += 30
        assert _run(assistant_models.discover_models()) == {}
        assert len(runner.calls) == 2
        runner.outputs = {"codex": CODEX_OUTPUT, "agy": AGY_OUTPUT}
        clock[0] += 30
        assert set(_run(assistant_models.discover_models())) == {"codex", "agy"}
        assert len(runner.calls) == 4

    def test_provider_without_binary_is_skipped(self, tmp_path, clock, monkeypatch):
        codex = _script(tmp_path / "bin" / "codex", "exit 0\n")
        monkeypatch.setenv("ASSISTANT_CODEX_BIN", str(codex))
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(tmp_path / "missing-agy"))
        runner = _install(monkeypatch, FakeRunner({"codex": CODEX_OUTPUT, "agy": AGY_OUTPUT}))
        assert set(_run(assistant_models.discover_models())) == {"codex"}
        assert [c[0] for c in runner.calls] == ["codex"]

    def test_concurrent_callers_share_one_run_and_listings_overlap(
        self, cli_bins, clock, monkeypatch
    ):
        runner = _install(
            monkeypatch, FakeRunner({"codex": CODEX_OUTPUT, "agy": AGY_OUTPUT}, delay=0.05)
        )

        async def _three():
            return await asyncio.gather(*(assistant_models.discover_models() for _ in range(3)))

        results = _run(_three())
        assert results[0] == results[1] == results[2]
        assert runner.count("codex") == 1 and runner.count("agy") == 1
        assert runner.max_in_flight == 2

    def test_agy_listing_home_comes_from_agy_source_home(self, cli_bins, clock, monkeypatch):
        monkeypatch.setenv("ASSISTANT_AGY_SOURCE_HOME", "/synthetic/agy-home")
        monkeypatch.setenv("HOME", "/synthetic/server-home")
        runner = _install(monkeypatch, FakeRunner({"codex": CODEX_OUTPUT, "agy": AGY_OUTPUT}))
        _run(assistant_models.discover_models())
        envs = {c[0]: c[2] for c in runner.calls}
        assert envs["agy"]["HOME"] == "/synthetic/agy-home"
        assert envs["codex"]["HOME"] == "/synthetic/server-home"
        assert envs["codex"]["ASSISTANT_AGY_SOURCE_HOME"] == "/synthetic/agy-home"

        monkeypatch.setenv("ASSISTANT_AGY_SOURCE_HOME", "  ")
        assert assistant_models._listing_env("agy")["HOME"] == "/synthetic/server-home"


# ==================== run_listing against fake scripts ====================


def _pid_gone_or_zombie(pid: int) -> bool:
    """True when `pid` no longer runs (gone, or a zombie its new parent has yet to reap)."""
    try:
        stat = Path(f"/proc/{pid}/stat").read_text()
    except FileNotFoundError:
        return True
    return stat.rsplit(")", 1)[1].split()[0] == "Z"


def _hanging_script(tmp_path: Path) -> tuple[Path, Path]:
    """A lister that starts a grandchild, then publishes both pids atomically and hangs."""
    pids = tmp_path / "pids"
    script = _script(
        tmp_path / "lister",
        f"sleep 30 &\necho $$ $! > {pids}.tmp && mv {pids}.tmp {pids}\nwait\n",
    )
    return script, pids


def _assert_child_reaped_and_grandchild_killed(pids: Path) -> None:
    child, grandchild = (int(p) for p in pids.read_text().split())
    assert not Path(f"/proc/{child}").exists()  # killed and reaped by run_listing
    deadline = time.monotonic() + 5
    while not _pid_gone_or_zombie(grandchild) and time.monotonic() < deadline:
        time.sleep(0.02)
    assert _pid_gone_or_zombie(grandchild)


class TestRunListing:
    def test_success_returns_stdout_only_with_root_cwd_and_closed_stdin(self, tmp_path):
        script = _script(
            tmp_path / "lister",
            'printf "gemini-4-carbon-medium\\tGemini 4 Carbon (Medium)\\n"\n'
            "echo progress >&2\n"
            "pwd\n"
            'printf "stdin=[%s]\\n" "$(cat)"\n'
            'printf "arg=%s\\n" "$@"\n'
            'printf "var=%s\\n" "$SYNTHETIC_LISTING_VAR"\n',
        )
        out = _run(
            _REAL_RUN_LISTING(script, ("debug", "models"), {"SYNTHETIC_LISTING_VAR": "x1"})
        )
        assert out == (
            "gemini-4-carbon-medium\tGemini 4 Carbon (Medium)\n"
            "/\n"
            "stdin=[]\n"
            "arg=debug\narg=models\n"
            "var=x1\n"
        )

    def test_nonzero_exit_returns_none(self, tmp_path):
        script = _script(tmp_path / "lister", "echo gemini-4-carbon-medium\nexit 3\n")
        assert _run(_REAL_RUN_LISTING(script, (), {})) is None

    def test_missing_or_non_executable_binary_returns_none(self, tmp_path):
        assert _run(_REAL_RUN_LISTING(tmp_path / "missing", (), {})) is None
        plain = tmp_path / "plain"
        plain.write_text("not executable", encoding="utf-8")
        assert _run(_REAL_RUN_LISTING(plain, (), {})) is None

    def test_timeout_kills_and_reaps_child_and_grandchild(self, tmp_path, monkeypatch):
        # 3 s leaves the script ample margin to publish its pids before the kill.
        monkeypatch.setattr(assistant_models, "LISTING_TIMEOUT_SEC", 3.0)
        script, pids = _hanging_script(tmp_path)
        assert _run(_REAL_RUN_LISTING(script, (), dict(os.environ))) is None
        assert pids.exists(), "lister never published its pids within the timeout"
        _assert_child_reaped_and_grandchild_killed(pids)

    def test_cancellation_kills_and_reaps_then_reraises(self, tmp_path):
        script, pids = _hanging_script(tmp_path)

        async def _scenario():
            task = asyncio.create_task(_REAL_RUN_LISTING(script, (), dict(os.environ)))
            while not pids.exists():  # bounded by _run's watchdog
                await asyncio.sleep(0.01)
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task

        _run(_scenario())
        _assert_child_reaped_and_grandchild_killed(pids)

    def test_reap_is_bounded_when_the_child_never_exits(self, monkeypatch):
        class _StuckProc:
            pid = 4_000_000_000
            returncode = None

            async def communicate(self):
                await asyncio.Event().wait()

            async def wait(self):
                await asyncio.Event().wait()

        async def _fake_exec(*args, **kwargs):
            return _StuckProc()

        killed: list[int] = []

        def _fake_killpg(pgid, sig):
            killed.append(pgid)
            raise ProcessLookupError

        monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)
        monkeypatch.setattr(os, "killpg", _fake_killpg)
        monkeypatch.setattr(assistant_models, "LISTING_TIMEOUT_SEC", 0.05)
        monkeypatch.setattr(assistant_models, "REAP_TIMEOUT_SEC", 0.05)
        assert _run(_REAL_RUN_LISTING(Path("/synthetic/lister"), (), {})) is None
        assert killed == [4_000_000_000]
