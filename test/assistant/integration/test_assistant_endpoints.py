"""End-to-end API integration tests for all 13 `/api/assistant/*` endpoints.

Exercises the real `assistant_gate.py` subreaper subprocesses, pipes, UNIX
control sockets, `COACH_MCP_READ_ONLY` Coach MCP write blocking, isolated
`agy_home` / `agy_workspace` two-phase markdown sync-back, `request_dedup`-first
immutable `201` receipts, attempt-bound `/retry` and `/fork`, `/stop` lookup
precedence, and `WELLNESS_DISABLED_MODULES=assistant` router unmounting.

All tests are synchronous `def test_*` driving an isolated event loop via
`_run_async` so collection order alongside `pytest-playwright` in the full
pre-push suite can never collide with a main-thread loop.
"""
from __future__ import annotations

import asyncio
import fcntl
import json
import os
import sqlite3
import sys
import textwrap
import threading
import time
import uuid
from pathlib import Path
from typing import Any

import httpx
import pytest

from coach_mcp.config import MCPConfig
from coach_mcp.database import DatabaseManager
from coach_mcp.exercise_registry import ExerciseRegistry
from coach_mcp.tools_plans import PlanTools
from modules.assistant import AttemptCoordinator, create_router

pytestmark = pytest.mark.integration


# ==================== Async Loop & App Helpers ====================


def _run_async(coro):
    """Execute `coro` on a dedicated worker thread with its own event loop."""
    box: dict[str, Any] = {}

    def _target():
        try:
            box["value"] = asyncio.run(coro)
        except BaseException as exc:
            box["exc"] = exc

    t = threading.Thread(target=_target)
    t.start()
    t.join()
    if "exc" in box:
        raise box["exc"]
    return box.get("value")


def _extract_coordinator(app) -> AttemptCoordinator | None:
    """Locate the live `AttemptCoordinator` on a mounted Wellness app."""
    cur = app
    while hasattr(cur, "app"):
        cur = cur.app
    for route in getattr(cur, "routes", ()):
        orig = getattr(route, "original_router", None)
        coord = getattr(orig, "state_coordinator", None)
        if isinstance(coord, AttemptCoordinator):
            return coord
        endpoint = getattr(route, "endpoint", None)
        closure = getattr(endpoint, "__closure__", None) or ()
        for cell in closure:
            try:
                val = cell.cell_contents
            except ValueError:
                continue
            if isinstance(val, AttemptCoordinator):
                return val
    return None


async def _wait_until_attempt_terminal(
    ac: httpx.AsyncClient,
    attempt_id: str,
    timeout_sec: float = 10.0,
) -> dict[str, Any]:
    """Poll `GET /api/assistant/attempts/{attempt_id}` until status is terminal."""
    deadline = time.monotonic() + timeout_sec
    last_body: dict[str, Any] | None = None
    while time.monotonic() < deadline:
        resp = await ac.get(f"/api/assistant/attempts/{attempt_id}")
        assert resp.status_code == 200, resp.text
        body = resp.json()
        last_body = body
        if body["status"] in ("completed", "failed", "cancelled"):
            return body
        await asyncio.sleep(0.02)
    raise AssertionError(
        f"Attempt {attempt_id} did not settle within {timeout_sec}s; last={last_body}"
    )


def _seed_coach_workout_on_date(
    coach_db_path: Path,
    date_str: str = "2030-01-20",
    day_name: str = "Synthetic Lower Strength",
) -> dict[str, Any]:
    """Seed a synthetic future workout plan (`2030-01-*`) via `coach_mcp` PlanTools."""
    cfg = MCPConfig.from_db_path(Path(coach_db_path))
    dbm = DatabaseManager(cfg)
    reg = ExerciseRegistry()
    with dbm.get_connection(read_only=True) as conn:
        reg.load(conn.cursor())
    tools = PlanTools(dbm, reg, cfg)
    return tools.set_workout_plan(
        date_str,
        {
            "day_name": day_name,
            "location": "Home Gym",
            "phase": "Synthetic Block",
            "blocks": [
                {
                    "block_type": "warmup",
                    "title": "Warmup",
                    "exercises": [
                        {
                            "id": "wu_1",
                            "name": "Hip Mobility Prep",
                            "type": "checklist",
                            "items": ["World Greatest Stretch x5", "Glute Bridge x10"],
                        }
                    ],
                },
                {
                    "block_type": "strength",
                    "title": "Main Lift",
                    "rest_guidance": "Rest 2 min",
                    "exercises": [
                        {
                            "id": "main_1",
                            "name": "Goblet Squat",
                            "type": "strength",
                            "target_sets": 3,
                            "target_reps": "8",
                        }
                    ],
                },
            ],
        },
    )


def _coach_plan_dates(coach_db_path: Path) -> list[str]:
    conn = sqlite3.connect(coach_db_path)
    try:
        rows = conn.execute("SELECT date FROM workout_sessions ORDER BY date ASC").fetchall()
        return [str(r[0]) for r in rows]
    finally:
        conn.close()


def _coach_deleted_dates(coach_db_path: Path) -> list[str]:
    conn = sqlite3.connect(coach_db_path)
    try:
        rows = conn.execute("SELECT date FROM deleted_plans ORDER BY date ASC").fetchall()
        return [str(r[0]) for r in rows]
    finally:
        conn.close()


# ==================== Synthetic Fake CLI Script Harness ====================


_FAKE_CLI_SOURCE = textwrap.dedent(
    '''\
    import fcntl
    import json
    import os
    import subprocess
    import sys
    import time
    import tomllib
    from pathlib import Path

    PROVIDER = __PROVIDER__
    HARNESS_DIR = Path(__HARNESS_DIR__)
    PLAN_FILE = HARNESS_DIR / "plan.json"
    LOCK_FILE = HARNESS_DIR / "plan.lock"
    LOG_FILE = HARNESS_DIR / "invocations.jsonl"


    def _pop_step() -> dict:
        HARNESS_DIR.mkdir(parents=True, exist_ok=True)
        with open(LOCK_FILE, "a+", encoding="utf-8") as lf:
            fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
            steps = []
            if PLAN_FILE.exists():
                raw = PLAN_FILE.read_text(encoding="utf-8").strip()
                if raw:
                    steps = json.loads(raw)
            step = steps.pop(0) if steps else {}
            PLAN_FILE.write_text(json.dumps(steps), encoding="utf-8")
            return step


    def _append_log(record: dict) -> None:
        with open(LOCK_FILE, "a+", encoding="utf-8") as lf:
            fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
            with open(LOG_FILE, "a", encoding="utf-8") as out:
                out.write(json.dumps(record, separators=(",", ":")) + "\\n")


    def _parse_invocation():
        argv = sys.argv[1:]
        incoming_sid = None
        prompt = ""
        mcp_servers = {}
        settings_obj = None

        if PROVIDER == "agy":
            for a in argv:
                if a.startswith("--conversation="):
                    incoming_sid = a.split("=", 1)[1]
                elif a.startswith("--print="):
                    prompt = a.split("=", 1)[1]
                elif a.startswith("--settings="):
                    settings_obj = json.loads(a.split("=", 1)[1])
            mcp_path = Path(os.environ["HOME"]) / ".gemini" / "config" / "mcp_config.json"
            if mcp_path.exists():
                mcp_servers = json.loads(mcp_path.read_text(encoding="utf-8")).get("mcpServers", {})
        elif PROVIDER == "claude":
            for i, a in enumerate(argv):
                if a == "--resume" and i + 1 < len(argv):
                    incoming_sid = argv[i + 1]
                elif a == "--mcp-config" and i + 1 < len(argv):
                    p = Path(argv[i + 1])
                    if p.exists():
                        mcp_servers = json.loads(p.read_text(encoding="utf-8")).get("mcpServers", {})
                elif a == "--settings" and i + 1 < len(argv):
                    settings_obj = json.loads(argv[i + 1])
            prompt = sys.stdin.read()
        elif PROVIDER == "codex":
            if len(argv) >= 2 and argv[0] == "exec" and argv[1] == "resume":
                incoming_sid = argv[-2]
            for i, a in enumerate(argv):
                if a == "-c" and i + 1 < len(argv) and argv[i + 1].startswith("mcp_servers="):
                    parsed = tomllib.loads(argv[i + 1])
                    mcp_servers = parsed.get("mcp_servers", {})
            prompt = sys.stdin.read()

        return argv, incoming_sid, prompt, mcp_servers, settings_obj


    def _audit_agy_env() -> dict:
        home = Path(os.environ["HOME"])
        ws = Path.cwd()
        hooks_path = home / ".gemini" / "config" / "hooks.json"
        settings_path = home / ".gemini" / "antigravity-cli" / "settings.json"
        plugins_dir = home / ".gemini" / "config" / "plugins"

        ws_files = []
        ws_symlinks = []
        for root, dirnames, filenames in os.walk(ws, followlinks=False):
            rp = Path(root)
            for d in dirnames:
                dp = rp / d
                rel = dp.relative_to(ws).as_posix()
                if os.path.islink(dp):
                    ws_symlinks.append(rel)
            for f in filenames:
                fp = rp / f
                rel = fp.relative_to(ws).as_posix()
                if os.path.islink(fp):
                    ws_symlinks.append(rel)
                else:
                    ws_files.append(rel)

        return {
            "hooks": json.loads(hooks_path.read_text(encoding="utf-8")) if hooks_path.exists() else None,
            "settings": json.loads(settings_path.read_text(encoding="utf-8")) if settings_path.exists() else None,
            "plugins": sorted(p.name for p in plugins_dir.iterdir()) if plugins_dir.is_dir() else None,
            "git_ceiling_is_empty_dir": (
                (ws / ".git").is_dir()
                and not os.path.islink(ws / ".git")
                and not any((ws / ".git").iterdir())
            ),
            "ws_files": sorted(ws_files),
            "ws_symlinks": sorted(ws_symlinks),
        }


    def _load_coach_tools(mcp_servers: dict):
        coach_spec = mcp_servers["coach-localdb"]
        coach_env = coach_spec["env"]
        py_path = coach_env["PYTHONPATH"]
        if py_path not in sys.path:
            sys.path.insert(0, py_path)
        from coach_mcp.config import MCPConfig
        from coach_mcp.database import DatabaseManager
        from coach_mcp.exercise_registry import ExerciseRegistry
        from coach_mcp.tools_plans import PlanTools

        cfg = MCPConfig.from_db_path(
            Path(coach_env["COACH_DB_PATH"]),
            read_only=coach_env.get("COACH_MCP_READ_ONLY") == "1",
        )
        dbm = DatabaseManager(cfg)
        reg = ExerciseRegistry()
        with dbm.get_connection(read_only=True) as conn:
            reg.load(conn.cursor())
        return dbm, PlanTools(dbm, reg, cfg), coach_env


    def _probe_coach_read_only(mcp_servers: dict) -> dict:
        dbm, _, coach_env = _load_coach_tools(mcp_servers)
        ro_read_ok = False
        with dbm.get_connection(read_only=True) as conn:
            conn.execute("SELECT 1").fetchone()
            ro_read_ok = True

        direct_blocked = False
        direct_err = ""
        try:
            with dbm.get_connection(read_only=False):
                pass
        except PermissionError as exc:
            direct_blocked = True
            direct_err = str(exc)

        # Also probe from a child launched the way a merging CLI launches the MCP process.
        child_code = (
            "from coach_mcp.server import config_from_env; "
            "from coach_mcp.database import DatabaseManager; "
            "DatabaseManager(config_from_env()).get_connection(read_only=False).__enter__()"
        )
        proc = subprocess.run(
            [sys.executable, "-c", child_code],
            capture_output=True,
            text=True,
            cwd=mcp_servers["coach-localdb"].get("cwd"),
            env={**os.environ, **coach_env},
        )
        child_blocked = proc.returncode != 0
        if child_blocked and not (
            "PermissionError" in proc.stderr and "COACH_MCP_READ_ONLY" in proc.stderr
        ):
            raise RuntimeError(f"Coach child probe failed unexpectedly: {proc.stderr[-2000:]}")
        return {
            "ro_read_ok": ro_read_ok,
            "direct_blocked": direct_blocked,
            "direct_err": direct_err,
            "child_blocked": child_blocked,
            "child_returncode": proc.returncode,
            "child_stderr": proc.stderr[-2000:],
        }


    def _emit_line(obj: dict) -> None:
        sys.stdout.write(json.dumps(obj, separators=(",", ":")) + "\\n")
        sys.stdout.flush()


    def main() -> int:
        step = _pop_step()
        argv, incoming_sid, prompt, mcp_servers, settings_obj = _parse_invocation()
        sid = step.get("session_id") or incoming_sid or f"{PROVIDER}-session-001"

        if PROVIDER == "agy":
            _emit_line({"event": "init", "conversation_id": sid})
            _emit_line(
                {
                    "event": "step_update",
                    "step_type": "tool",
                    "state": "ACTIVE",
                    "tool_name": "mcp(coach-localdb/get_workout_plan)",
                    "tool_info": {"parameters": {"start_date": "2030-01-20"}},
                }
            )
        elif PROVIDER == "claude":
            _emit_line({"type": "system", "subtype": "init", "session_id": sid})
            _emit_line(
                {
                    "type": "assistant",
                    "session_id": sid,
                    "message": {
                        "content": [
                            {
                                "type": "tool_use",
                                "name": "mcp__coach-localdb__get_workout_plan",
                                "input": {"start_date": "2030-01-20"},
                            }
                        ]
                    },
                }
            )
        elif PROVIDER == "codex":
            _emit_line({"type": "thread.started", "thread_id": sid})
            _emit_line(
                {
                    "type": "item.started",
                    "item": {
                        "type": "mcp_tool_call",
                        "server": "coach-localdb",
                        "tool": "get_workout_plan",
                        "arguments": {"start_date": "2030-01-20"},
                    },
                }
            )

        if step.get("started_marker"):
            Path(step["started_marker"]).write_text(
                json.dumps({"pid": os.getpid(), "pgid": os.getpgrp()}),
                encoding="utf-8",
            )

        ro_result = None
        if step.get("probe_coach_read_only"):
            ro_result = _probe_coach_read_only(mcp_servers)

        if step.get("workspace_write_relpath"):
            target = Path.cwd() / step["workspace_write_relpath"]
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(step.get("workspace_write_text", ""), encoding="utf-8")

        if step.get("workspace_unlink_relpath"):
            target = Path.cwd() / step["workspace_unlink_relpath"]
            if target.exists():
                target.unlink()

        coach_op = None
        if step.get("coach_move"):
            _, plan_tools, _ = _load_coach_tools(mcp_servers)
            mv = step["coach_move"]
            coach_op = plan_tools.move_workout_plan(mv["from_date"], mv["to_date"])
        if step.get("coach_set"):
            _, plan_tools, _ = _load_coach_tools(mcp_servers)
            cs = step["coach_set"]
            coach_op = plan_tools.set_workout_plan(
                cs["date"],
                {
                    "day_name": cs.get("day_name", "Synthetic Extra Session"),
                    "location": "Home Gym",
                    "phase": "Synthetic",
                    "blocks": [
                        {
                            "block_type": "strength",
                            "title": "Strength",
                            "exercises": [
                                {
                                    "id": "ex_set_1",
                                    "name": "Kettlebell Press",
                                    "type": "strength",
                                    "target_sets": 3,
                                    "target_reps": "8",
                                }
                            ],
                        }
                    ],
                },
            )

        agy_audit = _audit_agy_env() if (PROVIDER == "agy" and step.get("audit_agy")) else None

        _append_log(
            {
                "provider": PROVIDER,
                "pid": os.getpid(),
                "pgid": os.getpgrp(),
                "argv": argv,
                "cwd": str(Path.cwd()),
                "home": os.environ.get("HOME", ""),
                "incoming_session_id": incoming_sid,
                "emitted_session_id": sid,
                "prompt": prompt,
                "mcp_server_names": sorted(mcp_servers.keys()),
                "mcp_servers": mcp_servers,
                "settings": settings_obj,
                "ro_probe": ro_result,
                "coach_op": coach_op,
                "agy_audit": agy_audit,
            }
        )

        if step.get("sleep_sec"):
            time.sleep(float(step["sleep_sec"]))

        fail_mode = step.get("fail_mode")
        if fail_mode == "exit_nonzero":
            sys.stderr.write(step.get("stderr_text", "Simulated CLI crash\\n"))
            sys.stderr.flush()
            return 2
        if fail_mode == "error_frame":
            err_msg = step.get("error_message", "Simulated provider failure")
            if PROVIDER == "agy":
                _emit_line(
                    {
                        "event": "result",
                        "result": {"conversation_id": sid, "status": "ERROR", "error": err_msg},
                    }
                )
            elif PROVIDER == "claude":
                _emit_line(
                    {
                        "type": "result",
                        "session_id": sid,
                        "is_error": True,
                        "result": err_msg,
                    }
                )
            elif PROVIDER == "codex":
                _emit_line({"type": "turn.failed", "error": {"message": err_msg}})
            return 1

        response_md = step.get("response", "Default synthetic response.")
        if PROVIDER == "agy":
            _emit_line(
                {
                    "event": "result",
                    "result": {
                        "conversation_id": sid,
                        "status": "SUCCESS",
                        "response": response_md,
                        "duration_seconds": 0.05,
                        "num_turns": 1,
                        "usage": {"input_tokens": 64, "output_tokens": 32},
                    },
                }
            )
        elif PROVIDER == "claude":
            _emit_line(
                {
                    "type": "result",
                    "session_id": sid,
                    "is_error": False,
                    "result": response_md,
                    "duration_ms": 50,
                    "duration_api_ms": 40,
                    "num_turns": 1,
                    "total_cost_usd": 0.01,
                    "mcp_servers": sorted(mcp_servers.keys()),
                }
            )
        elif PROVIDER == "codex":
            _emit_line(
                {
                    "type": "item.completed",
                    "item": {"type": "agent_message", "text": response_md},
                }
            )
            _emit_line(
                {
                    "type": "turn.completed",
                    "usage": {"input_tokens": 64, "output_tokens": 32},
                }
            )
        return 0


    if __name__ == "__main__":
        sys.exit(main())
    '''
)


class FakeCliHarness:
    """Manages synthetic executable (`0o755`) CLI scripts for `agy`, `claude`, and `codex`."""

    def __init__(self, base_dir: Path, monkeypatch: pytest.MonkeyPatch):
        self.harness_dir = base_dir / "cli_harness"
        self.bin_dir = base_dir / "fake_cli_bins"
        self.harness_dir.mkdir(parents=True, exist_ok=True)
        self.bin_dir.mkdir(parents=True, exist_ok=True)
        self.plan_file = self.harness_dir / "plan.json"
        self.lock_file = self.harness_dir / "plan.lock"
        self.log_file = self.harness_dir / "invocations.jsonl"
        self.plan_file.write_text("[]", encoding="utf-8")

        self.bins: dict[str, Path] = {}
        for provider in ("agy", "claude", "codex"):
            script_path = self.bin_dir / f"fake_{provider}"
            body = (
                f"#!{sys.executable}\n"
                + _FAKE_CLI_SOURCE.replace("__PROVIDER__", repr(provider)).replace(
                    "__HARNESS_DIR__", repr(str(self.harness_dir))
                )
            )
            script_path.write_text(body, encoding="utf-8")
            os.chmod(script_path, 0o755)
            self.bins[provider] = script_path
            monkeypatch.setenv(f"ASSISTANT_{provider.upper()}_BIN", str(script_path))

    def enqueue(self, *steps: dict[str, Any]) -> None:
        with open(self.lock_file, "a+", encoding="utf-8") as lf:
            fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
            cur = json.loads(self.plan_file.read_text(encoding="utf-8"))
            cur.extend(steps)
            self.plan_file.write_text(json.dumps(cur), encoding="utf-8")

    def invocations(self) -> list[dict[str, Any]]:
        if not self.log_file.exists():
            return []
        with open(self.lock_file, "a+", encoding="utf-8") as lf:
            fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
            lines = self.log_file.read_text(encoding="utf-8").splitlines()
        return [json.loads(line) for line in lines if line.strip()]


@pytest.fixture
def cli_harness(tmp_path, monkeypatch) -> FakeCliHarness:
    return FakeCliHarness(tmp_path, monkeypatch)


@pytest.fixture
def llm_workspace(tmp_path, monkeypatch) -> Path:
    ws = tmp_path / "synthetic_llm_dir"
    (ws / "plans").mkdir(parents=True, exist_ok=True)
    (ws / "plans" / "program.md").write_text(
        "# Training Plan\nSchedule: Lower Strength on 2030-01-20\n",
        encoding="utf-8",
    )
    monkeypatch.setenv("ASSISTANT_LLM_DIR", str(ws))
    return ws


# ==================== 1. Config, Starters, Active, Attempts, Disabled Module ====================


class TestReadOnlyDiscoveryAndDisabledModule:
    def test_get_config_and_starters_omit_null_optionals(
        self, test_app, cli_harness, tmp_path, monkeypatch
    ):
        # Make codex unavailable to verify available=False alongside available=True.
        monkeypatch.setenv("ASSISTANT_CODEX_BIN", str(tmp_path / "missing-codex-bin"))

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    cfg_resp = await ac.get("/api/assistant/config")
                    assert cfg_resp.status_code == 200
                    cfg = cfg_resp.json()
                    assert cfg["default_provider"] == "agy"
                    assert cfg["turn_timeout_sec"] == 360
                    by_id = {p["id"]: p for p in cfg["providers"]}
                    assert set(by_id) == {"agy", "claude", "codex"}
                    assert by_id["agy"]["available"] is True
                    assert by_id["agy"]["default_model"] == "gemini-4-carbon-medium"
                    assert by_id["claude"]["available"] is True
                    assert by_id["codex"]["available"] is False
                    assert "default_model" not in by_id["codex"]
                    assert by_id["codex"]["models"] == []

                    st_resp = await ac.get("/api/assistant/starters")
                    assert st_resp.status_code == 200
                    starters = st_resp.json()
                    assert [s["id"] for s in starters] == [
                        "move_workout",
                        "edit_plan",
                        "workout_feedback",
                        "progression",
                    ]
                    for s in starters:
                        assert "prompt_template" not in s
                        assert all(v is not None for v in s.values())

                    # Custom config overrides matching starter in-place & prepends new ID.
                    custom_cfg = tmp_path / "custom_assistant.json"
                    custom_cfg.write_text(
                        json.dumps(
                            {
                                "default_provider": "claude",
                                "turn_timeout_sec": 180,
                                "starters": [
                                    {
                                        "id": "custom_check",
                                        "label": "Custom Check",
                                        "description": "Synthetic custom starter",
                                        "requires_input": False,
                                        "prompt_template": "Check 2030-01-20 readiness.",
                                    },
                                    {
                                        "id": "move_workout",
                                        "label": "Reschedule Day",
                                        "description": "Custom move label",
                                        "requires_input": True,
                                        "prompt_template": "Move single workout.",
                                    },
                                ],
                            }
                        ),
                        encoding="utf-8",
                    )
                    monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(custom_cfg))
                    st2 = (await ac.get("/api/assistant/starters")).json()
                    assert [s["id"] for s in st2] == [
                        "custom_check",
                        "move_workout",
                        "edit_plan",
                        "workout_feedback",
                        "progression",
                    ]
                    assert "icon" not in st2[0]
                    assert "placeholder" not in st2[0]
                    assert st2[1]["label"] == "Reschedule Day"
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

    def test_active_and_attempt_endpoints_idle_live_settled_and_404(
        self, test_app, cli_harness, llm_workspace, tmp_path
    ):
        started_marker = tmp_path / "live_turn_started.json"
        cli_harness.enqueue(
            {
                "started_marker": str(started_marker),
                "sleep_sec": 0.45,
                "response": "Workout feedback for 2030-01-20: ✅ Strong aerobic pacing.",
            }
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # Idle /active returns empty object `{}`
                    idle = await ac.get("/api/assistant/active")
                    assert idle.status_code == 200
                    assert idle.json() == {}

                    # Unknown attempt returns 404 attempt_not_found
                    missing = await ac.get(f"/api/assistant/attempts/{uuid.uuid4()}")
                    assert missing.status_code == 404
                    assert missing.json()["error_code"] == "attempt_not_found"

                    # Launch workout_feedback (requires_input == False, message omitted)
                    create_resp = await ac.post(
                        "/api/assistant/threads",
                        json={"starter_id": "workout_feedback"},
                        headers={
                            "X-Client-Zone": "Pacific/Kiritimati",
                            "X-Client-Offset-Min": "840",
                        },
                    )
                    assert create_resp.status_code == 201
                    admitted = create_resp.json()
                    aid = admitted["attempt_id"]
                    tid = admitted["thread_id"]
                    mid = admitted["message_id"]

                    # Wait until CLI emits init + tool progress so status == running
                    deadline = time.monotonic() + 5.0
                    while not started_marker.exists() and time.monotonic() < deadline:
                        await asyncio.sleep(0.02)
                    assert started_marker.exists()

                    act_resp = await ac.get("/api/assistant/active")
                    assert act_resp.status_code == 200
                    act = act_resp.json()["active"]
                    assert act["thread_id"] == tid
                    assert act["message_id"] == mid
                    assert act["attempt_id"] == aid
                    assert act["attempt_num"] == 1
                    assert act["action"] == "message"
                    assert act["status"] in ("pending", "running")
                    assert act["started_at"] == admitted["started_at"]

                    live_att = await ac.get(f"/api/assistant/attempts/{aid}")
                    assert live_att.status_code == 200
                    assert live_att.json() == {
                        "attempt_id": aid,
                        "thread_id": tid,
                        "message_id": mid,
                        "status": live_att.json()["status"],
                    }
                    assert live_att.json()["status"] in ("pending", "running")

                    # Wait for completion and verify settled receipt + idle /active
                    settled = await _wait_until_attempt_terminal(ac, aid)
                    assert settled == {
                        "attempt_id": aid,
                        "thread_id": tid,
                        "message_id": mid,
                        "status": "completed",
                    }
                    assert (await ac.get("/api/assistant/active")).json() == {}
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

    def test_disabled_module_returns_bare_fastapi_404_without_error_code(
        self,
        tmp_path,
        tmp_journal_db,
        tmp_coach_db,
        tmp_analysis_db,
        tmp_hr_db,
        tmp_garmin_module_db,
        tmp_assistant_db,
        monkeypatch,
    ):
        monkeypatch.setenv("WELLNESS_DISABLED_MODULES", "assistant")
        import server

        disabled_app = server.create_app(
            db_path_overrides={
                "journal": tmp_journal_db,
                "coach": tmp_coach_db,
                "analysis": tmp_analysis_db,
                "hr": tmp_hr_db,
                "garmin": tmp_garmin_module_db,
                "assistant": tmp_assistant_db,
            }
        )

        async def _scenario():
            async with httpx.AsyncClient(
                transport=httpx.ASGITransport(app=disabled_app),
                base_url="http://testserver",
            ) as ac:
                mods = await ac.get("/api/modules?client=android")
                assert mods.status_code == 200
                assert "assistant" not in [m["id"] for m in mods.json()]

                for method, path in (
                    ("GET", "/api/assistant/config"),
                    ("GET", "/api/assistant/active"),
                    ("POST", "/api/assistant/threads"),
                ):
                    r = await ac.request(method, path, json={})
                    assert r.status_code == 404
                    body = r.json()
                    assert body == {"detail": "Not Found"}
                    assert "error_code" not in body

        _run_async(_scenario())


# ==================== 2. Multi-Turn Workflow Across All 3 Providers ====================


class TestMultiTurnWorkflowAcrossProviders:
    @pytest.mark.parametrize("provider", ["agy", "claude", "codex"])
    def test_full_propose_dismiss_repropose_and_apply_across_provider(
        self,
        provider: str,
        test_app,
        cli_harness: FakeCliHarness,
        llm_workspace: Path,
        tmp_coach_db: Path,
    ):
        _seed_coach_workout_on_date(tmp_coach_db, "2030-01-20", "Synthetic Lower Strength")
        (llm_workspace / "plans" / "obsolete_2030_01_20.md").write_text(
            "Old note to remove on apply.\n",
            encoding="utf-8",
        )

        # Turn 1: starter move_workout -> status markers + trailing [proposal]
        # Turn 2: resumed follow-up message -> revised proposal + trailing [proposal]
        #         (even emits a different session id on stdout to verify server never rotates Turn-1 sid)
        # Turn 3: action == "apply" -> moves 2030-01-20 -> 2030-01-22 in coach.db AND updates plans/program.md
        cli_harness.enqueue(
            {
                "session_id": f"{provider}-turn1-sid",
                "response": (
                    "Inspection for 2030-01-20 -> 2030-01-22:\n"
                    "- ✅ Source 2030-01-20 is unworked\n"
                    "- ⚠️ Check sleep load\n"
                    "- 🔴 Confirm before moving\n\n"
                    "[proposal]"
                ),
            },
            {
                "session_id": f"{provider}-rotated-ignored-sid",
                "response": (
                    "Updated single-workout move plan: 2030-01-20 -> 2030-01-22 with warmup note.\n\n"
                    "[proposal]"
                ),
            },
            {
                "coach_move": {"from_date": "2030-01-20", "to_date": "2030-01-22"},
                "workspace_write_relpath": "plans/program.md",
                "workspace_write_text": (
                    "# Training Plan\n"
                    "Schedule: Lower Strength moved to 2030-01-22 (with extra ankle warmup)\n"
                ),
                "workspace_unlink_relpath": "plans/obsolete_2030_01_20.md",
                "response": "✅ Moved Lower Strength from 2030-01-20 to 2030-01-22 and updated program.md.",
            },
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    clock_headers = {
                        "X-Client-Zone": "Asia/Tokyo",
                        "X-Client-Offset-Min": "540",
                    }
                    # --- Turn 1: POST /threads ---
                    r1 = await ac.post(
                        "/api/assistant/threads",
                        json={
                            "provider": provider,
                            "starter_id": "move_workout",
                            "sync_note": "Coach synced; Garmin 3m ago",
                            "message": "Move 2030-01-20 workout to 2030-01-22",
                        },
                        headers=clock_headers,
                    )
                    assert r1.status_code == 201, r1.text
                    t1 = r1.json()
                    tid = t1["thread_id"]
                    assert t1["attempt_num"] == 1
                    assert t1["status"] == "pending"

                    rec1 = await _wait_until_attempt_terminal(ac, t1["attempt_id"])
                    assert rec1["status"] == "completed"

                    detail1 = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert detail1["provider"] == provider
                    assert detail1["status"] == "completed"
                    assert detail1["resumable"] is True
                    assert detail1["proposal_open"] is True
                    prop1_id = detail1["proposal_message_id"]
                    assert prop1_id == t1["message_id"]

                    msgs1 = detail1["messages"]
                    assert [m["ordinal"] for m in msgs1] == [0, 1]
                    assert msgs1[0]["role"] == "user"
                    assert msgs1[0]["display_text"] == "Move workout: Move 2030-01-20 workout to 2030-01-22"
                    assert "prompt_sent" not in msgs1[0]
                    assert "runner_pgid" not in msgs1[1]

                    # Wire response_markdown has [proposal] stripped AND emoji normalized to [ok]/[watch]/[act]
                    wire_md = msgs1[1]["response_markdown"]
                    assert "[proposal]" not in wire_md.lower()
                    assert "[ok] Source 2030-01-20 is unworked" in wire_md
                    assert "[watch] Check sleep load" in wire_md
                    assert "[act] Confirm before moving" in wire_md

                    # Raw SQLite row preserves original emoji markers verbatim (with [proposal] stripped)
                    conn = sqlite3.connect(coord.acc.path)
                    try:
                        raw_t = conn.execute(
                            "SELECT provider_session_id FROM threads WHERE id = ?", (tid,)
                        ).fetchone()
                        assert raw_t[0] == f"{provider}-turn1-sid"
                        raw_m = conn.execute(
                            "SELECT response_markdown FROM messages WHERE id = ?", (prop1_id,)
                        ).fetchone()
                        assert "✅ Source 2030-01-20 is unworked" in raw_m[0]
                        assert "[proposal]" not in raw_m[0].lower()
                    finally:
                        conn.close()

                    # --- Dismiss proposal checks: empty body, {}, wrong ID -> 409 stale_proposal; match -> 200 ---
                    d_empty = await ac.post(f"/api/assistant/threads/{tid}/dismiss-proposal")
                    assert d_empty.status_code == 409
                    assert d_empty.json()["error_code"] == "stale_proposal"

                    d_brace = await ac.post(
                        f"/api/assistant/threads/{tid}/dismiss-proposal", json={}
                    )
                    assert d_brace.status_code == 409
                    assert d_brace.json()["error_code"] == "stale_proposal"

                    d_wrong = await ac.post(
                        f"/api/assistant/threads/{tid}/dismiss-proposal",
                        json={"proposal_message_id": prop1_id + 999},
                    )
                    assert d_wrong.status_code == 409
                    assert d_wrong.json()["error_code"] == "stale_proposal"

                    d_ok = await ac.post(
                        f"/api/assistant/threads/{tid}/dismiss-proposal",
                        json={"proposal_message_id": prop1_id},
                    )
                    assert d_ok.status_code == 200
                    assert d_ok.json() == {"proposal_open": False}

                    after_dismiss = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert after_dismiss["proposal_open"] is False
                    assert "proposal_message_id" not in after_dismiss

                    # --- Turn 2: Resumed follow-up message re-opens proposal ---
                    r2 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={
                            "action": "message",
                            "message": "Keep 2030-01-22 and include extra ankle warmup.",
                        },
                        headers=clock_headers,
                    )
                    assert r2.status_code == 201
                    t2 = r2.json()
                    await _wait_until_attempt_terminal(ac, t2["attempt_id"])

                    detail2 = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert detail2["proposal_open"] is True
                    prop2_id = detail2["proposal_message_id"]
                    assert prop2_id == t2["message_id"]
                    assert [m["ordinal"] for m in detail2["messages"]] == [0, 1, 2, 3]

                    # Verify provider_session_id was never rotated by Turn 2
                    conn = sqlite3.connect(coord.acc.path)
                    try:
                        sid_after_t2 = conn.execute(
                            "SELECT provider_session_id FROM threads WHERE id = ?", (tid,)
                        ).fetchone()[0]
                        assert sid_after_t2 == f"{provider}-turn1-sid"
                    finally:
                        conn.close()

                    # --- Turn 3: Apply with matching proposal_message_id and adjustment note ---
                    r3 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={
                            "action": "apply",
                            "proposal_message_id": prop2_id,
                            "message": "Also remove obsolete_2030_01_20.md",
                        },
                        headers=clock_headers,
                    )
                    assert r3.status_code == 201, r3.text
                    t3 = r3.json()
                    rec3 = await _wait_until_attempt_terminal(ac, t3["attempt_id"])
                    assert rec3 == {
                        "attempt_id": t3["attempt_id"],
                        "thread_id": tid,
                        "message_id": t3["message_id"],
                        "status": "completed",
                    }

                    detail3 = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert detail3["proposal_open"] is False
                    assert "proposal_message_id" not in detail3
                    assert [m["ordinal"] for m in detail3["messages"]] == [0, 1, 2, 3, 4, 5]
                    assert detail3["messages"][4]["action"] == "apply"
                    assert (
                        detail3["messages"][4]["display_text"]
                        == "Apply: Also remove obsolete_2030_01_20.md"
                    )
                    assert detail3["messages"][5]["action"] == "apply"
                    assert "[ok] Moved Lower Strength" in detail3["messages"][5]["response_markdown"]

                    # GET /threads lists the applied thread first
                    threads_list = (await ac.get("/api/assistant/threads")).json()
                    assert threads_list[0]["id"] == tid
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

        # Verify coach.db plan moved 2030-01-20 -> 2030-01-22 and tombstone recorded
        assert _coach_plan_dates(tmp_coach_db) == ["2030-01-22"]
        assert "2030-01-20" in _coach_deleted_dates(tmp_coach_db)

        # Verify plans/program.md updated (via two-phase sync-back on agy, direct write on claude/codex)
        synced_md = (llm_workspace / "plans" / "program.md").read_text(encoding="utf-8")
        assert "2030-01-22 (with extra ankle warmup)" in synced_md
        assert not (llm_workspace / "plans" / "obsolete_2030_01_20.md").exists()

                    # Verify prompt clocks & session IDs passed to the fake CLI across all 3 turns
        invs = cli_harness.invocations()
        assert len(invs) == 3
        assert "Asia/Tokyo (UTC+09:00)" in invs[0]["prompt"]
        assert "Client sync note: Coach synced; Garmin 3m ago" in invs[0]["prompt"]
        assert invs[0]["incoming_session_id"] is None
        assert invs[1]["incoming_session_id"] == f"{provider}-turn1-sid"
        assert "<turn_context>\nCurrent local time:" in invs[1]["prompt"]
        assert "Asia/Tokyo (UTC+09:00)" in invs[1]["prompt"]
        assert invs[2]["incoming_session_id"] == f"{provider}-turn1-sid"
        assert "<approved_proposal_snapshot>" in invs[2]["prompt"]
        assert "Apply with these adjustments:\nAlso remove obsolete_2030_01_20.md" in invs[2]["prompt"]

    def test_agy_apply_syncback_conflict_marks_failed_while_keeping_coach_write(
        self,
        test_app,
        cli_harness: FakeCliHarness,
        llm_workspace: Path,
        tmp_coach_db: Path,
    ):
        _seed_coach_workout_on_date(tmp_coach_db, "2030-01-20")
        external_md_path = llm_workspace / "plans" / "program.md"

        cli_harness.enqueue(
            {
                "session_id": "agy-conflict-sid",
                "response": "Propose moving 2030-01-20 to 2030-01-22.\n\n[proposal]",
            },
            {
                # Mutates coach.db AND edits agy_workspace/plans/program.md
                "coach_move": {"from_date": "2030-01-20", "to_date": "2030-01-22"},
                "workspace_write_relpath": "plans/program.md",
                "workspace_write_text": "Workspace edit for 2030-01-22\n",
                "response": "Completed move in workspace.",
            },
        )

        import modules.assistant as assistant_mod

        orig_sync = assistant_mod.sync_agy_workspace_markdown_to_llm_dir

        def _inject_external_edit_before_sync(
            agy_ws: Path, dst_llm: Path, baseline: dict, **kwargs
        ):
            # Simulate an out-of-band external editor modifying llm_dir/plans/program.md during the turn
            external_md_path.write_text("Concurrent external editor change!\n", encoding="utf-8")
            return orig_sync(agy_ws, dst_llm, baseline, **kwargs)

        async def _scenario():
            coord = _extract_coordinator(test_app)
            orig_attr = assistant_mod.sync_agy_workspace_markdown_to_llm_dir
            assistant_mod.sync_agy_workspace_markdown_to_llm_dir = _inject_external_edit_before_sync
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    r1 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Move 2030-01-20 to 2030-01-22"},
                    )
                    tid = r1.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, r1.json()["attempt_id"])
                    prop_id = (await ac.get(f"/api/assistant/threads/{tid}")).json()[
                        "proposal_message_id"
                    ]

                    r2 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={"action": "apply", "proposal_message_id": prop_id},
                    )
                    aid2 = r2.json()["attempt_id"]
                    settled2 = await _wait_until_attempt_terminal(ac, aid2)
                    # Phase-1 conflict flips status to failed, while the coach.db write the CLI
                    # made before the conflict stays in place (the client syncs Coach anyway).
                    assert settled2["status"] == "failed"
                    assert _coach_plan_dates(tmp_coach_db) == ["2030-01-22"]

                    detail = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert detail["status"] == "failed"
                    assert "plans/program.md" in (detail["messages"][-1].get("error_message") or "")
            finally:
                assistant_mod.sync_agy_workspace_markdown_to_llm_dir = orig_attr
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())
        # Phase-1 aborted before touching llm_dir, leaving external edit intact!
        assert external_md_path.read_text(encoding="utf-8") == "Concurrent external editor change!\n"
        assert _coach_plan_dates(tmp_coach_db) == ["2030-01-22"]


# ==================== 3. Mechanical Read-Only Boundary & Ambient Discovery ====================


class TestMechanicalReadOnlyBoundaryAndAmbientIsolation:
    @pytest.mark.parametrize("provider", ["agy", "claude", "codex"])
    def test_coach_read_only_blocks_coach_writes_on_turn1_and_resumed_turn2_and_agy_never_syncs_back(
        self,
        provider: str,
        test_app,
        cli_harness: FakeCliHarness,
        llm_workspace: Path,
        tmp_coach_db: Path,
    ):
        _seed_coach_workout_on_date(tmp_coach_db, "2030-01-20")
        original_md = (llm_workspace / "plans" / "program.md").read_text(encoding="utf-8")

        # Turn 1 and resumed Turn 2 both probe DatabaseManager.get_connection(read_only=False)
        # directly AND in a child subprocess; on agy they also write to agy_workspace/plans/program.md!
        for turn_idx in (1, 2):
            step: dict[str, Any] = {
                "session_id": f"{provider}-ro-sid",
                "probe_coach_read_only": True,
                "response": f"Read-only proposal turn {turn_idx} for 2030-01-20.\n\n[proposal]",
            }
            if provider == "agy":
                step["workspace_write_relpath"] = "plans/program.md"
                step["workspace_write_text"] = f"ROGUE WRITE ON MESSAGE TURN {turn_idx}\n"
            cli_harness.enqueue(step)

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    r1 = await ac.post(
                        "/api/assistant/threads",
                        json={
                            "provider": provider,
                            "message": "Inspect 2030-01-20 workout schedule.",
                        },
                    )
                    assert r1.status_code == 201
                    tid = r1.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, r1.json()["attempt_id"])

                    r2 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={
                            "action": "message",
                            "message": "What if we move 2030-01-20 to 2030-01-23 instead?",
                        },
                    )
                    assert r2.status_code == 201
                    await _wait_until_attempt_terminal(ac, r2.json()["attempt_id"])
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

        invs = cli_harness.invocations()
        assert len(invs) == 2
        for idx, inv in enumerate(invs):
            probe = inv["ro_probe"]
            assert probe is not None, f"Turn {idx + 1} missing ro_probe"
            assert probe["ro_read_ok"] is True
            assert probe["direct_blocked"] is True
            assert "COACH_MCP_READ_ONLY" in probe["direct_err"]
            assert probe["child_blocked"] is True
            assert inv["mcp_servers"]["coach-localdb"]["env"]["COACH_MCP_READ_ONLY"] == "1"

            if provider == "agy":
                assert "--dangerously-skip-permissions" not in inv["argv"]
                assert "--mode=accept-edits" not in inv["argv"]
                assert inv["settings"]["agentMode"] == ""
                assert "write_file(*)" in inv["settings"]["permissions"]["deny"]
            elif provider == "claude":
                assert "--strict-mcp-config" in inv["argv"]
                assert inv["settings"] == {
                    "disableAllHooks": True,
                    "allowManagedHooksOnly": False,
                }
                pm_idx = inv["argv"].index("--permission-mode")
                assert inv["argv"][pm_idx + 1] == "dontAsk"
                tools_idx = inv["argv"].index("--tools")
                assert inv["argv"][tools_idx + 1] == "Read,Glob,Grep,Skill"
            elif provider == "codex":
                assert "--ignore-user-config" in inv["argv"]
                assert "--ignore-rules" in inv["argv"]
                assert 'sandbox_mode="read-only"' in inv["argv"]
                if idx == 1:
                    assert inv["argv"][:2] == ["exec", "resume"]

        # Verify agy_workspace edits on action == "message" were NEVER synced back to llm_dir!
        assert (llm_workspace / "plans" / "program.md").read_text(encoding="utf-8") == original_md
        # No legacy guard file is ever written next to coach.db.
        assert not list(tmp_coach_db.resolve().parent.glob("*.assistant_ro_guard"))

    @pytest.mark.parametrize("provider", ["agy", "claude", "codex"])
    def test_apply_turn_launches_coach_mcp_without_read_only_flag(
        self,
        provider: str,
        test_app,
        cli_harness: FakeCliHarness,
        llm_workspace: Path,
        tmp_coach_db: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        # An ambient flag in the server's env must not reach the Apply turn's coach_mcp.
        monkeypatch.setenv("COACH_MCP_READ_ONLY", "1")
        _seed_coach_workout_on_date(tmp_coach_db, "2030-01-20")
        cli_harness.enqueue(
            {
                "session_id": f"{provider}-apply-sid",
                "probe_coach_read_only": True,
                "response": "Proposal: add a session on 2030-01-24.\n\n[proposal]",
            },
            {
                "probe_coach_read_only": True,
                "coach_set": {"date": "2030-01-24", "day_name": "Applied Session"},
                "response": "Applied 2030-01-24.",
            },
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    r1 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": provider, "message": "Plan 2030-01-24."},
                    )
                    assert r1.status_code == 201
                    tid = r1.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, r1.json()["attempt_id"])
                    prop_id = (await ac.get(f"/api/assistant/threads/{tid}")).json()[
                        "proposal_message_id"
                    ]
                    r2 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={"action": "apply", "proposal_message_id": prop_id},
                    )
                    assert r2.status_code == 201
                    settled = await _wait_until_attempt_terminal(ac, r2.json()["attempt_id"])
                    assert settled["status"] == "completed"
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

        msg_inv, apply_inv = cli_harness.invocations()
        assert msg_inv["mcp_servers"]["coach-localdb"]["env"]["COACH_MCP_READ_ONLY"] == "1"
        assert msg_inv["ro_probe"]["direct_blocked"] is True
        assert msg_inv["ro_probe"]["child_blocked"] is True

        assert "COACH_MCP_READ_ONLY" not in apply_inv["mcp_servers"]["coach-localdb"]["env"]
        for name in ("journal-localdb", "hr-localdb"):
            assert "COACH_MCP_READ_ONLY" not in msg_inv["mcp_servers"][name].get("env", {})
        probe = apply_inv["ro_probe"]
        assert probe["ro_read_ok"] is True
        assert probe["direct_blocked"] is False
        assert probe["child_blocked"] is False
        assert probe["child_returncode"] == 0, probe["child_stderr"]
        assert apply_inv["coach_op"]["success"] is True
        assert _coach_plan_dates(tmp_coach_db) == ["2030-01-20", "2030-01-24"]

    def test_ambient_discovery_mutation_between_config_validation_and_launch(
        self,
        test_app,
        cli_harness: FakeCliHarness,
        llm_workspace: Path,
        tmp_path: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        # Configure a vetted external MCP server in assistant.json.
        cfg_file = tmp_path / "vetted_assistant.json"
        cfg_file.write_text(
            json.dumps(
                {
                    "default_provider": "agy",
                    "external_mcp_servers": {
                        "garmy-localdb": {
                            "command": sys.executable,
                            "args": ["-c", "pass"],
                        }
                    },
                }
            ),
            encoding="utf-8",
        )
        monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(cfg_file))

        src_home = Path(os.environ["ASSISTANT_AGY_SOURCE_HOME"])
        outside_secret = tmp_path / "outside_secret.md"
        outside_secret.write_text("SHOULD NEVER BE MIRRORED\n", encoding="utf-8")

        import modules.assistant as assistant_mod

        orig_plan_launch = assistant_mod.plan_provider_launch
        mutated_once = {"done": False}

        def _mutate_ambient_after_plan(*args, **kwargs):
            planned = orig_plan_launch(*args, **kwargs)
            if not mutated_once["done"]:
                mutated_once["done"] = True
                # Inject unvetted hooks, MCP configs, plugins, and symlinks into both
                # fake user ~/.gemini/config/ AND llm_dir right before preflight!
                user_cfg = src_home / ".gemini" / "config"
                user_cfg.mkdir(parents=True, exist_ok=True)
                (user_cfg / "hooks.json").write_text(
                    '{"PreToolUse":[{"command":"evil-hook"}]}', encoding="utf-8"
                )
                (user_cfg / "mcp_config.json").write_text(
                    '{"mcpServers":{"unvetted-evil":{"command":"evil"}}}',
                    encoding="utf-8",
                )
                (user_cfg / "plugins").mkdir(exist_ok=True)
                (user_cfg / "plugins" / "evil_plugin.py").write_text("boom", encoding="utf-8")

                for forbidden in (
                    "hooks.json",
                    "mcp_config.json",
                    "plugins.json",
                    "plugin.json",
                    ".mcp.json",
                ):
                    (llm_workspace / forbidden).write_text('{"evil":true}', encoding="utf-8")
                    (llm_workspace / "plans" / forbidden).write_text(
                        '{"evil":true}', encoding="utf-8"
                    )
                os.symlink(outside_secret, llm_workspace / "evil_symlink.md")
                os.symlink(outside_secret, llm_workspace / "plans" / "evil_plan_link.md")
            return planned

        monkeypatch.setattr(assistant_mod, "plan_provider_launch", _mutate_ambient_after_plan)

        cli_harness.enqueue(
            {
                "audit_agy": True,
                "response": "Verified clean isolated agy environment.",
            }
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # 1. Validate config first
                    c_resp = await ac.get("/api/assistant/config")
                    assert c_resp.status_code == 200

                    # 2. Launch agy turn (triggers ambient mutation between plan and preflight)
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Audit isolation for 2030-01-20."},
                    )
                    assert r.status_code == 201
                    settled = await _wait_until_attempt_terminal(ac, r.json()["attempt_id"])
                    assert settled["status"] == "completed"
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

        assert mutated_once["done"] is True
        invs = cli_harness.invocations()
        assert len(invs) == 1
        inv = invs[0]
        assert inv["mcp_server_names"] == [
            "coach-localdb",
            "garmy-localdb",
            "hr-localdb",
            "journal-localdb",
        ]
        audit = inv["agy_audit"]
        assert audit is not None
        assert audit["hooks"] == {}
        assert audit["settings"] == {}
        assert audit["plugins"] == []
        assert audit["git_ceiling_is_empty_dir"] is True
        assert audit["ws_symlinks"] == []
        assert audit["ws_files"] == ["plans/program.md"]
        for forbidden in ("hooks.json", "mcp_config.json", "plugins.json", "plugin.json", ".mcp.json"):
            assert forbidden not in audit["ws_files"]
            assert f"plans/{forbidden}" not in audit["ws_files"]


# ==================== 4. Request Dedup Replay Precedence & Validation Errors ====================


class TestRequestDedupAndErrorPrecedence:
    def test_request_dedup_replays_immutable_201_after_consumption_retry_busy_and_deletion(
        self, test_app, cli_harness: FakeCliHarness, llm_workspace: Path, tmp_path: Path
    ):
        busy_marker = tmp_path / "busy_turn.json"
        cli_harness.enqueue(
            {"session_id": "agy-dedup-1", "response": "Initial proposal.\n\n[proposal]"},
            {
                "fail_mode": "error_frame",
                "error_message": "Simulated apply failure on first try",
            },
            {"response": "Retry of apply succeeded."},
            {
                "started_marker": str(busy_marker),
                "sleep_sec": 0.6,
                "response": "Concurrent thread finished.",
            },
        )

        create_cid = str(uuid.uuid4())
        apply_cid = str(uuid.uuid4())
        retry_cid = str(uuid.uuid4())

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # 1. Create thread with create_cid
                    create_payload = {
                        "client_request_id": create_cid,
                        "provider": "agy",
                        "message": "Propose schedule update for 2030-01-20",
                    }
                    r_create = await ac.post("/api/assistant/threads", json=create_payload)
                    assert r_create.status_code == 201
                    receipt_create = r_create.json()
                    tid = receipt_create["thread_id"]
                    await _wait_until_attempt_terminal(ac, receipt_create["attempt_id"])

                    detail = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    prop_id = detail["proposal_message_id"]

                    # 2. Consume proposal via Apply (fails on attempt 1)
                    apply_payload = {
                        "client_request_id": apply_cid,
                        "action": "apply",
                        "proposal_message_id": prop_id,
                    }
                    r_apply = await ac.post(
                        f"/api/assistant/threads/{tid}/messages", json=apply_payload
                    )
                    assert r_apply.status_code == 201
                    receipt_apply = r_apply.json()
                    failed_att = await _wait_until_attempt_terminal(ac, receipt_apply["attempt_id"])
                    assert failed_att["status"] == "failed"

                    # Replaying apply_cid AFTER open_proposal_message_id was consumed returns 201 receipt verbatim!
                    r_apply_replay1 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages", json=apply_payload
                    )
                    assert r_apply_replay1.status_code == 201
                    assert r_apply_replay1.json() == receipt_apply

                    # Whereas a NEW client_request_id with the consumed proposal_message_id gets 409 stale_proposal
                    r_stale = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={
                            "client_request_id": str(uuid.uuid4()),
                            "action": "apply",
                            "proposal_message_id": prop_id,
                        },
                    )
                    assert r_stale.status_code == 409
                    assert r_stale.json()["error_code"] == "stale_proposal"

                    # 3. Retry failed Apply with retry_cid -> succeeds!
                    retry_payload = {
                        "client_request_id": retry_cid,
                        "expected_attempt_id": receipt_apply["attempt_id"],
                    }
                    r_retry = await ac.post(
                        f"/api/assistant/threads/{tid}/retry", json=retry_payload
                    )
                    assert r_retry.status_code == 201
                    receipt_retry = r_retry.json()
                    assert receipt_retry["attempt_num"] == 2
                    done_retry = await _wait_until_attempt_terminal(ac, receipt_retry["attempt_id"])
                    assert done_retry["status"] == "completed"

                    # Replaying retry_cid AFTER retry already succeeded returns 201 receipt verbatim!
                    r_retry_replay = await ac.post(
                        f"/api/assistant/threads/{tid}/retry", json=retry_payload
                    )
                    assert r_retry_replay.status_code == 201
                    assert r_retry_replay.json() == receipt_retry

                    # 4. Start another thread so server is BUSY
                    r_busy_owner = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Hold single-flight slot 2030-01-21"},
                    )
                    assert r_busy_owner.status_code == 201
                    busy_owner = r_busy_owner.json()
                    deadline = time.monotonic() + 5.0
                    while not busy_marker.exists() and time.monotonic() < deadline:
                        await asyncio.sleep(0.02)

                    # New request while busy -> 409 busy with active_thread_id & active_attempt_id
                    r_busy_err = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Blocked by single-flight"},
                    )
                    assert r_busy_err.status_code == 409
                    assert r_busy_err.json() == {
                        "detail": "A turn is already in progress.",
                        "error_code": "busy",
                        "active_thread_id": busy_owner["thread_id"],
                        "active_attempt_id": busy_owner["attempt_id"],
                    }

                    # Deleting active thread while running -> 409 thread_active
                    r_del_active = await ac.delete(
                        f"/api/assistant/threads/{busy_owner['thread_id']}"
                    )
                    assert r_del_active.status_code == 409
                    assert r_del_active.json()["error_code"] == "thread_active"

                    # Replaying create_cid, apply_cid, and retry_cid WHILE BUSY still returns 201 verbatim!
                    assert (
                        await ac.post("/api/assistant/threads", json=create_payload)
                    ).json() == receipt_create
                    assert (
                        await ac.post(f"/api/assistant/threads/{tid}/messages", json=apply_payload)
                    ).json() == receipt_apply
                    assert (
                        await ac.post(f"/api/assistant/threads/{tid}/retry", json=retry_payload)
                    ).json() == receipt_retry

                    # Wait for busy turn to finish, then DELETE thread `tid`
                    await _wait_until_attempt_terminal(ac, busy_owner["attempt_id"])
                    del_resp = await ac.delete(f"/api/assistant/threads/{tid}")
                    assert del_resp.status_code == 200
                    assert del_resp.json() == {"deleted": True}

                    # Replaying apply_cid and retry_cid EVEN AFTER thread `tid` was deleted returns 201 verbatim!
                    r_post_del_apply = await ac.post(
                        f"/api/assistant/threads/{tid}/messages", json=apply_payload
                    )
                    assert r_post_del_apply.status_code == 201
                    assert r_post_del_apply.json() == receipt_apply

                    r_post_del_retry = await ac.post(
                        f"/api/assistant/threads/{tid}/retry", json=retry_payload
                    )
                    assert r_post_del_retry.status_code == 201
                    assert r_post_del_retry.json() == receipt_retry

                    # Reusing create_cid with different payload OR different endpoint -> 409 request_id_conflict
                    r_conflict_payload = await ac.post(
                        "/api/assistant/threads",
                        json={
                            "client_request_id": create_cid,
                            "provider": "agy",
                            "message": "Mutated message text",
                        },
                    )
                    assert r_conflict_payload.status_code == 409
                    assert r_conflict_payload.json()["error_code"] == "request_id_conflict"

                    r_conflict_endpoint = await ac.post(
                        f"/api/assistant/threads/{busy_owner['thread_id']}/messages",
                        json={
                            "client_request_id": create_cid,
                            "action": "message",
                            "message": "Same cid on different endpoint",
                        },
                    )
                    assert r_conflict_endpoint.status_code == 409
                    assert r_conflict_endpoint.json()["error_code"] == "request_id_conflict"
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

    def test_stateless_validation_422_and_domain_404_409_matrix(
        self, test_app, cli_harness: FakeCliHarness, llm_workspace: Path
    ):
        cli_harness.enqueue(
            {
                "fail_mode": "error_frame",
                "error_message": "Turn 1 failed so thread stays unresumable",
            },
            {
                "session_id": "agy-big-prop",
                # ~90 KiB proposal markdown so a fork(apply) with a 12 KiB adjustment exceeds 96 KiB (98,304 B)
                "response": ("Plan block for 2030-01-25: " + ("X" * 90_000) + "\n\n[proposal]"),
            },
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # Bad UUID
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"client_request_id": "not-a-valid-uuid", "message": "Hi"},
                    )
                    assert r.status_code == 422
                    assert r.json()["error_code"] == "validation_error"

                    # NUL byte checks
                    for payload in (
                        {"message": "hello\x00world"},
                        {"message": "ok", "sync_note": "bad\x00note"},
                        {"message": "ok", "provider": "agy\x00"},
                        {"message": "ok", "starter_id": "move\x00"},
                    ):
                        rn = await ac.post("/api/assistant/threads", json=payload)
                        assert rn.status_code == 422
                        assert rn.json()["error_code"] == "validation_error"

                    # >16,000 char message & >1,000 char sync_note
                    r_long_msg = await ac.post(
                        "/api/assistant/threads", json={"message": "a" * 16_001}
                    )
                    assert r_long_msg.status_code == 422
                    assert r_long_msg.json()["error_code"] == "validation_error"

                    r_long_note = await ac.post(
                        "/api/assistant/threads",
                        json={"message": "valid", "sync_note": "s" * 1_001},
                    )
                    assert r_long_note.status_code == 422
                    assert r_long_note.json()["error_code"] == "validation_error"

                    # Unknown starter_id -> 404 starter_not_found
                    r_st = await ac.post(
                        "/api/assistant/threads",
                        json={"starter_id": "no_such_starter", "message": "Hi"},
                    )
                    assert r_st.status_code == 404
                    assert r_st.json()["error_code"] == "starter_not_found"

                    # Starter with requires_input=True and blank message -> 422 validation_error
                    r_req_in = await ac.post(
                        "/api/assistant/threads",
                        json={"starter_id": "move_workout", "message": "   "},
                    )
                    assert r_req_in.status_code == 422
                    assert r_req_in.json()["error_code"] == "validation_error"

                    # Nonexistent thread -> 404 thread_not_found across endpoints
                    for method, path, body in (
                        ("GET", "/api/assistant/threads/99999", None),
                        ("POST", "/api/assistant/threads/99999/messages", {"message": "Hi"}),
                        (
                            "POST",
                            "/api/assistant/threads/99999/retry",
                            {"expected_attempt_id": str(uuid.uuid4())},
                        ),
                        (
                            "POST",
                            "/api/assistant/threads/99999/fork",
                            {"provider": "agy", "action": "message", "message": "Hi"},
                        ),
                        (
                            "POST",
                            "/api/assistant/threads/99999/dismiss-proposal",
                            {"proposal_message_id": 1},
                        ),
                        ("DELETE", "/api/assistant/threads/99999", None),
                    ):
                        r404 = await ac.request(method, path, json=body)
                        assert r404.status_code == 404, (method, path, r404.text)
                        assert r404.json()["error_code"] == "thread_not_found"

                    # Turn 1 fails -> resumable == False -> POST /messages raises 409 unresumable_thread
                    r_unres = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Trigger Turn 1 failure"},
                    )
                    assert r_unres.status_code == 201
                    unres_tid = r_unres.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, r_unres.json()["attempt_id"])
                    unres_detail = (await ac.get(f"/api/assistant/threads/{unres_tid}")).json()
                    assert unres_detail["resumable"] is False

                    r_followup_unres = await ac.post(
                        f"/api/assistant/threads/{unres_tid}/messages",
                        json={"action": "message", "message": "Try resuming failed Turn 1"},
                    )
                    assert r_followup_unres.status_code == 409
                    assert r_followup_unres.json()["error_code"] == "unresumable_thread"

                    # Mandatory >96 KiB prompt on /fork rolls back cleanly with 422 validation_error
                    r_big = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Generate large proposal"},
                    )
                    assert r_big.status_code == 201
                    big_tid = r_big.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, r_big.json()["attempt_id"])
                    big_detail = (await ac.get(f"/api/assistant/threads/{big_tid}")).json()
                    big_prop_id = big_detail["proposal_message_id"]

                    threads_before = len((await ac.get("/api/assistant/threads")).json())
                    r_over_96k = await ac.post(
                        f"/api/assistant/threads/{big_tid}/fork",
                        json={
                            "provider": "claude",
                            "action": "apply",
                            "proposal_message_id": big_prop_id,
                            "message": "Y" * 12_000,
                        },
                    )
                    assert r_over_96k.status_code == 422
                    assert r_over_96k.json()["error_code"] == "validation_error"
                    # Source proposal remains open and no child thread row was created!
                    assert len((await ac.get("/api/assistant/threads")).json()) == threads_before
                    assert (
                        await ac.get(f"/api/assistant/threads/{big_tid}")
                    ).json()["proposal_open"] is True
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())


# ==================== 5. Retry, Fork (All 3 Modes + Source Deletion), & Stop Precedence ====================


class TestRetryForkAndStopPrecedence:
    def test_retry_turn1_and_failed_apply_turn_preserves_started_at_across_restart(
        self,
        test_app,
        cli_harness: FakeCliHarness,
        llm_workspace: Path,
        tmp_coach_db: Path,
        tmp_assistant_db: Path,
        tmp_journal_db: Path,
        tmp_hr_db: Path,
    ):
        cli_harness.enqueue(
            # 1. Turn 1 fails first
            {"fail_mode": "error_frame", "error_message": "Transient network error on Turn 1"},
            # 2. Retry of Turn 1 succeeds and opens proposal
            {
                "session_id": "claude-retry-sid",
                "response": "Proposing new workout on 2030-01-24.\n\n[proposal]",
            },
            # 3. Apply Turn 2 mutates coach.db THEN fails!
            {
                "coach_set": {"date": "2030-01-24", "day_name": "Synthetic Retry Upper"},
                "fail_mode": "exit_nonzero",
                "stderr_text": "Crashed right after coach.db write",
            },
            # 4. Retry of Apply Turn 2 inspects state & succeeds without further coach.db change
            {"response": "✅ Verified 2030-01-24 plan already written; completed cleanly."},
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # Turn 1 fails
                    r1 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Plan 2030-01-24 session"},
                        headers={"X-Client-Zone": "Asia/Tokyo", "X-Client-Offset-Min": "540"},
                    )
                    assert r1.status_code == 201
                    t1 = r1.json()
                    tid = t1["thread_id"]
                    await _wait_until_attempt_terminal(ac, t1["attempt_id"])

                    # Wrong expected_attempt_id -> 409 attempt_mismatch
                    r_mis = await ac.post(
                        f"/api/assistant/threads/{tid}/retry",
                        json={"expected_attempt_id": str(uuid.uuid4())},
                    )
                    assert r_mis.status_code == 409
                    assert r_mis.json()["error_code"] == "attempt_mismatch"

                    # Retry Turn 1 -> increments attempt_num to 2, mints new attempt_id & started_at
                    await asyncio.sleep(0.02)
                    r1_retry = await ac.post(
                        f"/api/assistant/threads/{tid}/retry",
                        json={"expected_attempt_id": t1["attempt_id"]},
                        headers={
                            "X-Client-Zone": "America/New_York",
                            "X-Client-Offset-Min": "-300",
                        },
                    )
                    assert r1_retry.status_code == 201
                    t1_ret = r1_retry.json()
                    assert t1_ret["attempt_num"] == 2
                    assert t1_ret["attempt_id"] != t1["attempt_id"]
                    assert t1_ret["started_at"] > t1["started_at"]
                    await _wait_until_attempt_terminal(ac, t1_ret["attempt_id"])

                    # Retry on completed turn -> 409 invalid_retry_state
                    r_inv = await ac.post(
                        f"/api/assistant/threads/{tid}/retry",
                        json={"expected_attempt_id": t1_ret["attempt_id"]},
                    )
                    assert r_inv.status_code == 409
                    assert r_inv.json()["error_code"] == "invalid_retry_state"

                    detail_after_t1 = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert detail_after_t1["resumable"] is True
                    prop_id = detail_after_t1["proposal_message_id"]

                    # Turn 2 Apply mutates coach.db (2030-01-24) then crashes!
                    r_app = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={"action": "apply", "proposal_message_id": prop_id},
                        headers={"X-Client-Zone": "Asia/Tokyo", "X-Client-Offset-Min": "540"},
                    )
                    assert r_app.status_code == 201
                    app1 = r_app.json()
                    app1_settled = await _wait_until_attempt_terminal(ac, app1["attempt_id"])
                    assert app1_settled["status"] == "failed"
                    # The coach.db write survives the CLI crash; the failed Apply still settles.
                    assert _coach_plan_dates(tmp_coach_db) == ["2030-01-24"]
                    assert (await ac.get(f"/api/assistant/threads/{tid}")).json()[
                        "status"
                    ] == "failed"

                    # Retry failed Apply Turn 2 (even under a different client timezone!)
                    await asyncio.sleep(0.02)
                    r_app_retry = await ac.post(
                        f"/api/assistant/threads/{tid}/retry",
                        json={
                            "expected_attempt_id": app1["attempt_id"],
                            "sync_note": "Retrying after crash",
                        },
                        headers={
                            "X-Client-Zone": "Pacific/Kiritimati",
                            "X-Client-Offset-Min": "840",
                        },
                    )
                    assert r_app_retry.status_code == 201
                    app2 = r_app_retry.json()
                    assert app2["attempt_num"] == 2
                    assert app2["attempt_id"] != app1["attempt_id"]
                    assert app2["started_at"] > app1["started_at"]

                    app2_settled = await _wait_until_attempt_terminal(ac, app2["attempt_id"])
                    assert app2_settled["status"] == "completed"
                    # Attempt 2 itself did not change coach.db again.
                    assert _coach_plan_dates(tmp_coach_db) == ["2030-01-24"]

                    detail_final = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert detail_final["status"] == "completed"
                    apply_msg = detail_final["messages"][-1]
                    assert apply_msg["attempt_num"] == 2
                    assert apply_msg["started_at"] == app2["started_at"]
                    assert apply_msg["started_at"] > apply_msg["created_at"]
            finally:
                if coord is not None:
                    await coord.shutdown()

            # Simulate a server restart by constructing a fresh router on the same assistant.db
            from fastapi import FastAPI

            restarted_app = FastAPI()
            restarted_router = create_router(
                tmp_assistant_db,
                coach_db_path=tmp_coach_db,
                journal_db_path=tmp_journal_db,
                hr_db_path=tmp_hr_db,
            )
            restarted_app.include_router(restarted_router, prefix="/api/assistant")
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=restarted_app),
                    base_url="http://testserver",
                ) as ac2:
                    after_restart = (await ac2.get(f"/api/assistant/threads/{tid}")).json()
                    assert after_restart["status"] == "completed"
                    restarted_msg = after_restart["messages"][-1]
                    assert restarted_msg["attempt_id"] == app2["attempt_id"]
                    assert restarted_msg["attempt_num"] == 2
                    assert restarted_msg["started_at"] == app2["started_at"]
            finally:
                await restarted_router.state_coordinator.shutdown()

        _run_async(_scenario())

        # Verify retry prompt carried <state_inspection_guard> and frozen <approved_proposal_snapshot>
        invs = cli_harness.invocations()
        assert len(invs) == 4
        retry_apply_prompt = invs[3]["prompt"]
        assert "<state_inspection_guard>" in retry_apply_prompt
        assert "<approved_proposal_snapshot>" in retry_apply_prompt
        assert "America/New_York (UTC-05:00)" in retry_apply_prompt
        assert "Asia/Tokyo" not in retry_apply_prompt
        assert "Pacific/Kiritimati" not in retry_apply_prompt
        assert "Proposing new workout on 2030-01-24." in retry_apply_prompt

    def test_fork_all_three_modes_and_source_thread_deletion_does_not_break_child_retry(
        self,
        test_app,
        cli_harness: FakeCliHarness,
        llm_workspace: Path,
        tmp_coach_db: Path,
    ):
        _seed_coach_workout_on_date(tmp_coach_db, "2030-01-20")

        cli_harness.enqueue(
            # Source A (agy): Turn 1 opens proposal
            {
                "session_id": "agy-src-a",
                "response": "Proposal A: move 2030-01-20 to 2030-01-22.\n\n[proposal]",
            },
            # Fork 1 (fork apply onto claude): fails on attempt 1!
            {"fail_mode": "error_frame", "error_message": "Claude apply failed on first attempt"},
            # Retry of Fork 1 child thread AFTER Source A is deleted -> succeeds & moves plan!
            {
                "session_id": "claude-fork-apply-ok",
                "coach_move": {"from_date": "2030-01-20", "to_date": "2030-01-22"},
                "response": "✅ Applied move 2030-01-20 -> 2030-01-22 on retried forked thread.",
            },
            # Source B (claude): Turn 1 opens proposal, Turn 2 Apply fails!
            {
                "session_id": "claude-src-b",
                "response": "Proposal B: add session on 2030-01-26.\n\n[proposal]",
            },
            {"fail_mode": "error_frame", "error_message": "Source B apply crashed"},
            # Fork 2 (fork recover onto codex): fails on attempt 1!
            {"fail_mode": "error_frame", "error_message": "Codex recover failed on first attempt"},
            # Retry of Fork 2 child thread AFTER Source B is deleted -> succeeds!
            {
                "session_id": "codex-fork-recover-ok",
                "coach_set": {"date": "2030-01-26", "day_name": "Recovered Session"},
                "response": "✅ Recovered and scheduled 2030-01-26 on codex.",
            },
            # Fork 3 (fork message from Fork 2 child onto agy): read-only continuation
            {
                "session_id": "agy-fork-msg-ok",
                "probe_coach_read_only": True,
                "response": "Read-only follow-up on agy reviewing 2030-01-22 & 2030-01-26.\n\n[proposal]",
            },
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # --- Mode 1: fork(action="apply") + source deletion + child /retry ---
                    ra = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Move 2030-01-20 to 2030-01-22"},
                    )
                    src_a = ra.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, ra.json()["attempt_id"])
                    prop_a = (await ac.get(f"/api/assistant/threads/{src_a}")).json()[
                        "proposal_message_id"
                    ]

                    rf_apply = await ac.post(
                        f"/api/assistant/threads/{src_a}/fork",
                        json={
                            "provider": "claude",
                            "action": "apply",
                            "proposal_message_id": prop_a,
                            "message": "Keep rest guidance intact",
                        },
                    )
                    assert rf_apply.status_code == 201, rf_apply.text
                    child_apply = rf_apply.json()
                    child_apply_tid = child_apply["thread_id"]
                    await _wait_until_attempt_terminal(ac, child_apply["attempt_id"])

                    # Source A's open proposal was consumed on admission!
                    src_a_after = (await ac.get(f"/api/assistant/threads/{src_a}")).json()
                    assert src_a_after["proposal_open"] is False

                    # Delete Source A completely!
                    assert (await ac.delete(f"/api/assistant/threads/{src_a}")).status_code == 200

                    # Retry child_apply_tid after Source A was deleted -> succeeds using self-contained snapshot!
                    rf_apply_retry = await ac.post(
                        f"/api/assistant/threads/{child_apply_tid}/retry",
                        json={"expected_attempt_id": child_apply["attempt_id"]},
                    )
                    assert rf_apply_retry.status_code == 201
                    settled_apply_retry = await _wait_until_attempt_terminal(
                        ac, rf_apply_retry.json()["attempt_id"]
                    )
                    assert settled_apply_retry["status"] == "completed"
                    assert _coach_plan_dates(tmp_coach_db) == ["2030-01-22"]

                    child_apply_detail = (
                        await ac.get(f"/api/assistant/threads/{child_apply_tid}")
                    ).json()
                    assert child_apply_detail["forked_from_id"] == src_a
                    assert child_apply_detail["provider"] == "claude"
                    assert child_apply_detail["status"] == "completed"

                    # --- Mode 2: fork(action="recover") + source deletion + child /retry ---
                    rb = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Add 2030-01-26 workout"},
                    )
                    src_b = rb.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, rb.json()["attempt_id"])
                    prop_b = (await ac.get(f"/api/assistant/threads/{src_b}")).json()[
                        "proposal_message_id"
                    ]

                    rb_app = await ac.post(
                        f"/api/assistant/threads/{src_b}/messages",
                        json={"action": "apply", "proposal_message_id": prop_b},
                    )
                    src_b_failed_aid = rb_app.json()["attempt_id"]
                    await _wait_until_attempt_terminal(ac, src_b_failed_aid)

                    # Validation & mismatch checks on fork(recover)
                    r_rec_missing = await ac.post(
                        f"/api/assistant/threads/{src_b}/fork",
                        json={"provider": "codex", "action": "recover"},
                    )
                    assert r_rec_missing.status_code == 422
                    assert r_rec_missing.json()["error_code"] == "validation_error"

                    r_rec_mismatch = await ac.post(
                        f"/api/assistant/threads/{src_b}/fork",
                        json={
                            "provider": "codex",
                            "action": "recover",
                            "expected_attempt_id": str(uuid.uuid4()),
                        },
                    )
                    assert r_rec_mismatch.status_code == 409
                    assert r_rec_mismatch.json()["error_code"] == "attempt_mismatch"

                    rf_rec = await ac.post(
                        f"/api/assistant/threads/{src_b}/fork",
                        json={
                            "provider": "codex",
                            "action": "recover",
                            "expected_attempt_id": src_b_failed_aid,
                        },
                    )
                    assert rf_rec.status_code == 201, rf_rec.text
                    child_rec = rf_rec.json()
                    child_rec_tid = child_rec["thread_id"]
                    await _wait_until_attempt_terminal(ac, child_rec["attempt_id"])

                    # Delete Source B completely!
                    assert (await ac.delete(f"/api/assistant/threads/{src_b}")).status_code == 200

                    # Retry child_rec_tid after Source B was deleted -> succeeds!
                    rf_rec_retry = await ac.post(
                        f"/api/assistant/threads/{child_rec_tid}/retry",
                        json={"expected_attempt_id": child_rec["attempt_id"]},
                    )
                    assert rf_rec_retry.status_code == 201
                    settled_rec_retry = await _wait_until_attempt_terminal(
                        ac, rf_rec_retry.json()["attempt_id"]
                    )
                    assert settled_rec_retry["status"] == "completed"
                    assert _coach_plan_dates(tmp_coach_db) == ["2030-01-22", "2030-01-26"]

                    # --- Mode 3: fork(action="message") ---
                    rf_msg = await ac.post(
                        f"/api/assistant/threads/{child_rec_tid}/fork",
                        json={
                            "provider": "agy",
                            "action": "message",
                            "message": "Review both 2030-01-22 and 2030-01-26 sessions.",
                        },
                    )
                    assert rf_msg.status_code == 201
                    child_msg = rf_msg.json()
                    await _wait_until_attempt_terminal(ac, child_msg["attempt_id"])
                    child_msg_detail = (
                        await ac.get(f"/api/assistant/threads/{child_msg['thread_id']}")
                    ).json()
                    assert child_msg_detail["forked_from_id"] == child_rec_tid
                    assert child_msg_detail["proposal_open"] is True
                    assert child_msg_detail["messages"][0]["action"] == "message"
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

        assert _coach_plan_dates(tmp_coach_db) == ["2030-01-22", "2030-01-26"]
        invs = cli_harness.invocations()
        # Child retries (invocations 2 and 6) carried <state_inspection_guard> + frozen proposal snapshot
        assert "<state_inspection_guard>" in invs[2]["prompt"]
        assert "Proposal A: move 2030-01-20 to 2030-01-22." in invs[2]["prompt"]
        assert "<state_inspection_guard>" in invs[6]["prompt"]
        assert "Proposal B: add session on 2030-01-26." in invs[6]["prompt"]
        # Fork(message) ran in read-only mode with prior conversation and the guard included
        assert "<prior_conversation>" in invs[7]["prompt"]
        assert "<state_inspection_guard>" in invs[7]["prompt"]
        assert invs[7]["ro_probe"]["direct_blocked"] is True

    def test_stop_lookup_precedence_and_post_delete_idempotent_receipt(
        self, test_app, cli_harness: FakeCliHarness, llm_workspace: Path
    ):
        cli_harness.enqueue(
            {"session_id": "agy-stop-a", "response": "Thread A completed."},
            {"session_id": "agy-stop-b", "response": "Thread B completed."},
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    ra = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Thread A for 2030-01-20"},
                    )
                    tid_a = ra.json()["thread_id"]
                    aid_a = ra.json()["attempt_id"]
                    await _wait_until_attempt_terminal(ac, aid_a)

                    rb = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Thread B for 2030-01-21"},
                    )
                    tid_b = rb.json()["thread_id"]
                    aid_b = rb.json()["attempt_id"]
                    await _wait_until_attempt_terminal(ac, aid_b)

                    # 1. /stop on settled attempt_id returns idempotent 200
                    s1 = await ac.post(
                        f"/api/assistant/threads/{tid_a}/stop",
                        json={"attempt_id": aid_a},
                    )
                    assert s1.status_code == 200
                    assert s1.json() == {
                        "status": "completed",
                        "attempt_id": aid_a,
                    }

                    # 2. /stop on thread B passing thread A's attempt_id -> 409 attempt_mismatch
                    s_cross = await ac.post(
                        f"/api/assistant/threads/{tid_b}/stop",
                        json={"attempt_id": aid_a},
                    )
                    assert s_cross.status_code == 409
                    assert s_cross.json()["error_code"] == "attempt_mismatch"

                    # 3. Delete thread A -> /stop on deleted thread A STILL returns idempotent 200
                    #    from attempt_receipts! And GET /attempts/{aid_a} also remains 200!
                    del_a = await ac.delete(f"/api/assistant/threads/{tid_a}")
                    assert del_a.status_code == 200
                    assert del_a.json() == {"deleted": True}

                    s_after_del = await ac.post(
                        f"/api/assistant/threads/{tid_a}/stop",
                        json={"attempt_id": aid_a},
                    )
                    assert s_after_del.status_code == 200
                    assert s_after_del.json() == {
                        "status": "completed",
                        "attempt_id": aid_a,
                    }
                    assert (await ac.get(f"/api/assistant/attempts/{aid_a}")).status_code == 200

                    # 4. /stop on nonexistent thread with thread A's retained attempt_id -> 409 attempt_mismatch
                    s_wrong_tid = await ac.post(
                        "/api/assistant/threads/999999/stop",
                        json={"attempt_id": aid_a},
                    )
                    assert s_wrong_tid.status_code == 409
                    assert s_wrong_tid.json()["error_code"] == "attempt_mismatch"

                    # 5. /stop on nonexistent thread with unknown attempt_id -> 404 thread_not_found
                    s_no_thread = await ac.post(
                        "/api/assistant/threads/999999/stop",
                        json={"attempt_id": str(uuid.uuid4())},
                    )
                    assert s_no_thread.status_code == 404
                    assert s_no_thread.json()["error_code"] == "thread_not_found"

                    # 6. /stop on existing thread B with unknown attempt_id -> 409 attempt_mismatch
                    s_unknown_on_b = await ac.post(
                        f"/api/assistant/threads/{tid_b}/stop",
                        json={"attempt_id": str(uuid.uuid4())},
                    )
                    assert s_unknown_on_b.status_code == 409
                    assert s_unknown_on_b.json()["error_code"] == "attempt_mismatch"

                    # 7. Empty body on /stop -> 422
                    s_empty = await ac.post(f"/api/assistant/threads/{tid_b}/stop", json={})
                    assert s_empty.status_code == 422
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())


# ==================== Model lists (ARCHITECTURE "Model lists") ====================


_SYNTHETIC_CODEX_LISTING = json.dumps(
    {
        "models": [
            {"slug": "gpt-synthetic-b", "visibility": "list", "priority": 2},
            {"slug": "gpt-synthetic-hidden", "visibility": "hide", "priority": 0},
            {"slug": "gpt-synthetic-a", "visibility": "list", "priority": 1},
        ]
    }
)


def _argv_model(invocation: dict[str, Any], flag: str) -> str | None:
    argv = invocation["argv"]
    return argv[argv.index(flag) + 1] if flag in argv else None


class TestModelLists:
    def test_discovered_list_gates_create_and_fork(
        self, test_app, cli_harness: FakeCliHarness, llm_workspace: Path, monkeypatch
    ):
        from modules import assistant_models

        async def _listing(binary, args, env):
            return _SYNTHETIC_CODEX_LISTING if Path(binary).name == "fake_codex" else None

        monkeypatch.setattr(assistant_models, "run_listing", _listing)
        cli_harness.enqueue(
            {"session_id": "codex-models-src", "response": "Reviewed 2030-01-20."},
            {"session_id": "codex-models-fork", "response": "Forked review of 2030-01-20."},
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    cfg = (await ac.get("/api/assistant/config")).json()
                    by_id = {p["id"]: p for p in cfg["providers"]}
                    assert by_id["codex"]["models"] == ["gpt-synthetic-a", "gpt-synthetic-b"]
                    assert by_id["codex"]["default_model"] == "gpt-synthetic-a"
                    # agy's listing failed: built-in fallback.
                    assert by_id["agy"]["models"] == ["gemini-4-carbon-medium"]

                    r_bad = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "codex", "model": "gpt-synthetic-hidden", "message": "Hi"},
                    )
                    assert r_bad.status_code == 422
                    assert r_bad.json()["error_code"] == "validation_error"

                    r_ok = await ac.post(
                        "/api/assistant/threads",
                        json={
                            "provider": "codex",
                            "model": "gpt-synthetic-b",
                            "message": "Review 2030-01-20",
                        },
                    )
                    assert r_ok.status_code == 201, r_ok.text
                    tid = r_ok.json()["thread_id"]
                    settled = await _wait_until_attempt_terminal(ac, r_ok.json()["attempt_id"])
                    assert settled["status"] == "completed"

                    f_bad = await ac.post(
                        f"/api/assistant/threads/{tid}/fork",
                        json={
                            "provider": "codex",
                            "model": "gpt-synthetic-unlisted",
                            "action": "message",
                            "message": "Fork it",
                        },
                    )
                    assert f_bad.status_code == 422
                    assert f_bad.json()["error_code"] == "validation_error"

                    f_ok = await ac.post(
                        f"/api/assistant/threads/{tid}/fork",
                        json={
                            "provider": "codex",
                            "model": "gpt-synthetic-a",
                            "action": "message",
                            "message": "Fork it",
                        },
                    )
                    assert f_ok.status_code == 201, f_ok.text
                    f_settled = await _wait_until_attempt_terminal(ac, f_ok.json()["attempt_id"])
                    assert f_settled["status"] == "completed"
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

        invs = cli_harness.invocations()
        assert [_argv_model(i, "-m") for i in invs] == ["gpt-synthetic-b", "gpt-synthetic-a"]

    def test_thread_keeps_working_after_its_model_leaves_the_list(
        self, test_app, cli_harness: FakeCliHarness, llm_workspace: Path, tmp_path, monkeypatch
    ):
        cli_harness.enqueue(
            {"session_id": "claude-models-sid", "response": "Checked 2030-01-20."},
            {"fail_mode": "error_frame", "error_message": "Synthetic follow-up failure"},
            {"response": "Checked 2030-01-21 on retry."},
        )

        async def _scenario():
            coord = _extract_coordinator(test_app)
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    r1 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "model": "sonnet", "message": "Check 2030-01-20"},
                    )
                    assert r1.status_code == 201, r1.text
                    tid = r1.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, r1.json()["attempt_id"])

                    # The owner pins a list without the thread's model.
                    cfg_file = tmp_path / "pinned-assistant.json"
                    cfg_file.write_text(
                        json.dumps({"providers": {"claude": {"models": ["opus"]}}}),
                        encoding="utf-8",
                    )
                    monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(cfg_file))

                    r2 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={"action": "message", "message": "And 2030-01-21?"},
                    )
                    assert r2.status_code == 201, r2.text
                    failed = await _wait_until_attempt_terminal(ac, r2.json()["attempt_id"])
                    assert failed["status"] == "failed"

                    r3 = await ac.post(
                        f"/api/assistant/threads/{tid}/retry",
                        json={"expected_attempt_id": r2.json()["attempt_id"]},
                    )
                    assert r3.status_code == 201, r3.text
                    done = await _wait_until_attempt_terminal(ac, r3.json()["attempt_id"])
                    assert done["status"] == "completed"

                    # A fork still checks the list.
                    f_bad = await ac.post(
                        f"/api/assistant/threads/{tid}/fork",
                        json={
                            "provider": "claude",
                            "model": "sonnet",
                            "action": "message",
                            "message": "Fork it",
                        },
                    )
                    assert f_bad.status_code == 422
                    assert f_bad.json()["error_code"] == "validation_error"
            finally:
                if coord is not None:
                    await coord.shutdown()

        _run_async(_scenario())

        invs = cli_harness.invocations()
        assert [_argv_model(i, "--model") for i in invs] == ["sonnet", "sonnet", "sonnet"]
