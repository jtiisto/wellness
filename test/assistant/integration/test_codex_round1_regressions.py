"""Regression test suite for Milestone 1 Codex Round 1 findings (`M1-01` .. `M1-18`)."""
from __future__ import annotations

import asyncio
import errno
import json
import os
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

import httpx
import pytest
from fastapi import FastAPI

from server import ClientClockMiddleware

from modules.assistant import create_router
from modules.assistant_cli import (
    AgyPreflightError,
    AgySyncConflictError,
    _mirror_llm_dir_to_agy_workspace,
    build_vetted_mcp_servers,
    plan_provider_launch,
    sync_agy_workspace_markdown_to_llm_dir,
)
from modules.assistant_config import AssistantConfigError, load_assistant_config
from modules.assistant_gate import (
    ProcStat,
    _open_socket_dir_addr,
    check_coach_ro_guard,
    guard_path_for_coach_db,
    read_proc_stat,
    write_coach_ro_guard,
)
from modules.coach import create_router as create_coach_router
from modules.db import get_db

pytestmark = pytest.mark.integration


def _run_async(coro) -> Any:
    result_box: list[Any] = []
    err_box: list[BaseException] = []

    def _target() -> None:
        try:
            result_box.append(asyncio.run(coro))
        except BaseException as exc:
            err_box.append(exc)

    th = threading.Thread(target=_target, daemon=True)
    th.start()
    th.join(timeout=60.0)
    assert not th.is_alive(), "Async test runner timed out"
    if err_box:
        raise err_box[0]
    return result_box[0]


def _make_fake_cli(path: Path, body: str) -> Path:
    path.write_text("#!/usr/bin/env python3\n" + body, encoding="utf-8")
    path.chmod(0o755)
    return path


async def _wait_terminal(ac: httpx.AsyncClient, attempt_id: str, timeout: float = 15.0) -> dict:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        r = await ac.get(f"/api/assistant/attempts/{attempt_id}")
        if r.status_code == 200:
            data = r.json()
            if data["status"] in ("completed", "failed", "cancelled"):
                return data
        await asyncio.sleep(0.03)
    raise AssertionError(f"Attempt {attempt_id} did not reach terminal status")


class TestM1CodexRound1Regressions:
    def test_m1_01_gate_safe_path_blocks_workspace_src_shadowing_and_verifies_identity(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-01: A hostile `src/modules/assistant_gate.py` inside `llm_dir` cannot hijack
        gate startup (`-P`), and a tampered `gate_ready` pgid/birth_id is rejected."""
        llm_dir = tmp_path / "llm_ws"
        hostile_pkg = llm_dir / "src" / "modules"
        hostile_pkg.mkdir(parents=True)
        marker = tmp_path / "hijacked.marker"
        (llm_dir / "src" / "__init__.py").write_text("")
        (hostile_pkg / "__init__.py").write_text("")
        (hostile_pkg / "assistant_gate.py").write_text(
            f"from pathlib import Path\nPath({str(marker)!r}).write_text('pwned')\nraise SystemExit(42)\n"
        )

        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude.py",
            "import json, sys\n"
            "_ = sys.stdin.read()\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-m101'}), flush=True)\n"
            "print(json.dumps({'type':'result','is_error':False,'result':'Safe response'}), flush=True)\n",
        )
        monkeypatch.setenv("ASSISTANT_LLM_DIR", str(llm_dir))
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        app = FastAPI()
        router = create_router(
            db_dir / "assistant.db",
            coach_db_path=db_dir / "coach.db",
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    resp = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Check schedule"},
                    )
                    assert resp.status_code == 201
                    settled = await _wait_terminal(ac, resp.json()["attempt_id"])
                    assert settled["status"] == "completed"
                    assert not marker.exists(), "Workspace src/ shadowed trusted assistant_gate!"

                    # Now simulate a mismatched `/proc/<pid>/stat` starttime to verify rejection
                    import modules.assistant as asst_mod

                    orig_read = asst_mod.read_proc_stat

                    def _fake_stat(pid: int):
                        st = orig_read(pid)
                        if st is None:
                            return None
                        return ProcStat(
                            pid=st.pid,
                            state=st.state,
                            ppid=st.ppid,
                            pgrp=st.pgrp,
                            starttime="999999999999",
                        )

                    monkeypatch.setattr(asst_mod, "read_proc_stat", _fake_stat)
                    resp2 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Tampered stat"},
                    )
                    assert resp2.status_code == 201
                    settled2 = await _wait_terminal(ac, resp2.json()["attempt_id"])
                    assert settled2["status"] == "failed"
                    detail = (await ac.get(f"/api/assistant/threads/{resp2.json()['thread_id']}")).json()
                    assert "verification" in (detail["messages"][-1].get("error_message") or "")
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())

    def test_m1_02_out_of_pgid_subreaper_grandchild_ignoring_sigterm_is_sigkilled_before_gate_reap(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-02: Reparented helper calling `os.setsid()` and ignoring `SIGTERM` is killed
        by `assistant_gate`'s 1.0s `pidfd` SIGKILL escalation before parent's 1.8s SIGKILL."""
        helper_pid_file = tmp_path / "helper.pid"
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_setsid.py",
            "import json, os, sys, time\n"
            "_ = sys.stdin.read()\n"
            "helper_code = (\n"
            "    'import os, signal, sys, time; '\n"
            "    'os.setsid(); '\n"
            "    'signal.signal(signal.SIGTERM, signal.SIG_IGN); '\n"
            "    'open(sys.argv[1], \"w\").write(str(os.getpid())); '\n"
            "    'time.sleep(30)'\n"
            ")\n"
            f"pid_file = {str(helper_pid_file)!r}\n"
            # Fork + intermediate exit so helper reparents directly to subreaper assistant_gate!
            "pid = os.fork()\n"
            "if pid == 0:\n"
            "    gpid = os.fork()\n"
            "    if gpid == 0:\n"
            "        os.execv(sys.executable, [sys.executable, '-c', helper_code, pid_file])\n"
            "    os._exit(0)\n"
            "os.waitpid(pid, 0)\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-m102'}), flush=True)\n"
            "time.sleep(30)\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        app = FastAPI()
        router = create_router(
            db_dir / "assistant.db",
            coach_db_path=db_dir / "coach.db",
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    resp = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Spawn setsid helper"},
                    )
                    assert resp.status_code == 201
                    adm = resp.json()

                    deadline = time.monotonic() + 5.0
                    while not helper_pid_file.exists() and time.monotonic() < deadline:
                        await asyncio.sleep(0.03)
                    assert helper_pid_file.exists()
                    helper_pid = int(helper_pid_file.read_text().strip())
                    helper_stat = read_proc_stat(helper_pid)
                    assert helper_stat is not None

                    stop_resp = await ac.post(
                        f"/api/assistant/threads/{adm['thread_id']}/stop",
                        json={"attempt_id": adm["attempt_id"]},
                    )
                    assert stop_resp.status_code == 200
                    assert stop_resp.json()["status"] == "cancelled"

                    # Out-of-pgid reparented helper MUST already be completely dead & reaped!
                    after_stat = read_proc_stat(helper_pid)
                    assert after_stat is None or after_stat.starttime != helper_stat.starttime
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())

    def test_m1_03_cancelled_get_active_shields_orphan_settlement_and_cleans_guard_before_commit(
        self, tmp_path: Path
    ):
        """M1-03: Cancelling `GET /active` mid-orphan-settlement keeps `coordinator.lock`
        held until `.assistant_ro_guard` is unlinked inside `BEGIN IMMEDIATE` and committed."""
        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        asst_db = db_dir / "assistant.db"
        coach_db = db_dir / "coach.db"
        create_coach_router(coach_db)

        app = FastAPI()
        router = create_router(
            asst_db,
            coach_db_path=coach_db,
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")
        coord = router.state_coordinator

        # Seed a crashed prior-boot running row + stale guard file owned by `att-orphan-m103`.
        prior_boot = "00000000-0000-4000-8000-000000000002"
        with get_db(asst_db) as conn:
            cur = conn.cursor()
            cur.execute(
                """
                INSERT INTO threads
                    (title, provider, model, provider_session_id, starter_id,
                     forked_from_id, open_proposal_message_id, coach_mutated,
                     created_at, updated_at)
                VALUES ('Orphan', 'claude', NULL, NULL, NULL, NULL, NULL, 0,
                        '2030-01-10T00:00:00.000000Z', '2030-01-10T00:00:00.000000Z')
                """
            )
            tid = cur.lastrowid
            cur.execute(
                """
                INSERT INTO messages
                    (thread_id, ordinal, role, action, display_text, prompt_sent,
                     attempt_id, attempt_num, status, runner_pgid, runner_birth_id,
                     runner_boot_id, coach_mutated, created_at, started_at)
                VALUES (?, 1, 'assistant', 'message', '', 'p', 'att-orphan-m103', 1,
                        'running', 999991, '12345', ?, 0,
                        '2020-01-01T00:00:00.000000Z', '2020-01-01T00:00:00.000000Z')
                """,
                (tid, prior_boot),
            )
            conn.commit()

        guard_file = write_coach_ro_guard(
            coach_db,
            boot_id=prior_boot,
            server_pid=999990,
            server_birth_id="12345",
            child_pgid=999991,
            child_birth_id="12345",
            attempt_id="att-orphan-m103",
        )
        assert guard_file.exists()

        entered = threading.Event()
        release = threading.Event()
        orig_critical = coord._settle_orphan_critical_sync

        def _paused_critical(**kwargs):
            entered.set()
            release.wait(timeout=5.0)
            return orig_critical(**kwargs)

        coord._settle_orphan_critical_sync = _paused_critical  # type: ignore[method-assign]

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    req_task = asyncio.create_task(ac.get("/api/assistant/active"))
                    while not entered.is_set():
                        await asyncio.sleep(0.01)
                    # Cancel HTTP GET while worker is inside _settle_orphan_critical_sync!
                    req_task.cancel()
                    with pytest.raises(asyncio.CancelledError):
                        await req_task

                    # coordinator.lock MUST still be held by the shielded settlement task!
                    assert coord.lock.locked()
                    release.set()

                    deadline = time.monotonic() + 5.0
                    while coord.lock.locked() and time.monotonic() < deadline:
                        await asyncio.sleep(0.01)
                    assert not coord.lock.locked()
                    assert not guard_file.exists()

                    rec = await ac.get("/api/assistant/attempts/att-orphan-m103")
                    assert rec.status_code == 200
                    assert rec.json()["status"] == "failed"
            finally:
                release.set()
                await coord.shutdown()

        _run_async(_run())

    def test_m1_04_pure_launch_plan_and_joined_spawn_worker_before_fd_close(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-04: `plan_provider_launch` performs zero filesystem writes, and cancelling
        during `_spawn_gate_popen` joins the spawn worker before closing raw pipe FDs."""
        data_dir = tmp_path / "pure_data"
        llm_dir = tmp_path / "pure_llm"
        planned = plan_provider_launch(
            provider="agy",
            binary_path=Path("/bin/echo"),
            model="gemini-4-carbon-high",
            action="message",
            provider_session_id=None,
            prompt="Hello",
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers={"coach-localdb": {"command": sys.executable, "args": []}},
        )
        assert planned.provider == "agy"
        assert not data_dir.exists()
        assert not llm_dir.exists()

        # Verify joined spawn worker on cancellation while paused inside _spawn_gate_popen
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_m104.py",
            "import sys; sys.exit(0)\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))
        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        app = FastAPI()
        router = create_router(
            db_dir / "assistant.db",
            coach_db_path=db_dir / "coach.db",
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")
        coord = router.state_coordinator

        entered_spawn = threading.Event()
        release_spawn = threading.Event()
        fd_valid_inside_worker: list[bool] = []
        spawned_procs: list[subprocess.Popen] = []
        orig_spawn = coord._spawn_gate_popen

        def _paused_spawn(launch, gate_r, status_w, sock_path):
            entered_spawn.set()
            release_spawn.wait(timeout=5.0)
            # Both raw FDs MUST still be open and valid when worker resumes!
            try:
                os.fstat(gate_r)
                os.fstat(status_w)
                fd_valid_inside_worker.append(True)
            except OSError:
                fd_valid_inside_worker.append(False)
            p = orig_spawn(launch, gate_r, status_w, sock_path)
            spawned_procs.append(p)
            return p

        coord._spawn_gate_popen = _paused_spawn  # type: ignore[method-assign]

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Pause spawn"},
                    )
                    adm = r.json()
                    while not entered_spawn.is_set():
                        await asyncio.sleep(0.01)

                    stop_task = asyncio.create_task(
                        ac.post(
                            f"/api/assistant/threads/{adm['thread_id']}/stop",
                            json={"attempt_id": adm["attempt_id"]},
                        )
                    )
                    await asyncio.sleep(0.05)
                    release_spawn.set()
                    stop_res = await stop_task
                    assert stop_res.status_code == 200
                    assert stop_res.json()["status"] == "cancelled"
                    assert fd_valid_inside_worker == [True]
                    assert len(spawned_procs) == 1
                    assert spawned_procs[0].poll() is not None
            finally:
                release_spawn.set()
                await coord.shutdown()

        _run_async(_run())

    def test_m1_05_vetted_mcp_preserves_venv_python_and_boots_real_stdio_coach_mcp(
        self, tmp_path: Path
    ):
        """M1-05: `build_vetted_mcp_servers` preserves `os.path.abspath(sys.executable)` and
        the generated `coach-localdb` stdio command boots `fastmcp` and answers `initialize`."""
        coach_db = tmp_path / "coach.db"
        journal_db = tmp_path / "journal.db"
        hr_db = tmp_path / "hr.db"
        create_coach_router(coach_db)

        vetted = build_vetted_mcp_servers(
            coach_db_path=coach_db,
            journal_db_path=journal_db,
            hr_db_path=hr_db,
        )
        coach_spec = vetted["coach-localdb"]
        assert coach_spec["command"] == os.path.abspath(sys.executable)

        env = {**os.environ, **coach_spec["env"]}
        init_req = (
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "initialize",
                    "params": {
                        "protocolVersion": "2024-11-05",
                        "capabilities": {},
                        "clientInfo": {"name": "m1-test", "version": "1.0"},
                    },
                }
            )
            + "\n"
        )
        proc = subprocess.run(
            [coach_spec["command"], *coach_spec["args"]],
            cwd=coach_spec["cwd"],
            env=env,
            input=init_req,
            capture_output=True,
            text=True,
            timeout=15.0,
        )
        assert proc.returncode == 0, f"coach_mcp failed:\n{proc.stderr}"
        lines = [ln for ln in proc.stdout.splitlines() if ln.strip().startswith("{")]
        assert lines, f"No JSON-RPC response from coach_mcp:\n{proc.stdout}\n{proc.stderr}"
        resp = json.loads(lines[0])
        assert resp["id"] == 1
        assert "serverInfo" in resp["result"]

    def test_m1_06_unpaired_surrogate_and_transient_sqlite_error_settle_cleanly(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-06: Unpaired UTF-16 surrogates in CLI output and a transient SQLite lock error
        during `settle_attempt_tx` are handled cleanly without wedging `active_attempt`."""
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_surrogate.py",
            "import sys\n"
            "_ = sys.stdin.read()\n"
            # Write raw JSON containing a JSON-escaped lone high surrogate \\ud800!
            'sys.stdout.write(\'{"type":"system","subtype":"init","session_id":"sid-m106"}\\n\')\n'
            'sys.stdout.write(\'{"type":"result","is_error":false,"result":"Hello \\\\ud800 world"}\\n\')\n'
            "sys.stdout.flush()\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        app = FastAPI()
        router = create_router(
            db_dir / "assistant.db",
            coach_db_path=db_dir / "coach.db",
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")

        import modules.assistant as asst_mod

        orig_settle = asst_mod.settle_attempt_tx
        calls = [0]

        def _flaky_settle(*args, **kwargs):
            calls[0] += 1
            if calls[0] == 1:
                raise sqlite3.OperationalError("database is locked")
            return orig_settle(*args, **kwargs)

        monkeypatch.setattr(asst_mod, "settle_attempt_tx", _flaky_settle)

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Surrogate test"},
                    )
                    assert r.status_code == 201
                    settled = await _wait_terminal(ac, r.json()["attempt_id"])
                    assert settled["status"] == "completed"
                    assert calls[0] == 2
                    assert router.state_coordinator.active_attempt is None
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())

    def test_m1_07_malformed_boot_id_and_birth_id_fail_closed(self, tmp_path: Path):
        """M1-07: Non-UUID `boot_id` or non-decimal `birth_id` in `.assistant_ro_guard` fails closed."""
        coach_db = tmp_path / "coach.db"
        create_coach_router(coach_db)
        gpath = guard_path_for_coach_db(coach_db)

        bad_payloads = [
            {
                "boot_id": "not-a-valid-uuid",
                "server_pid": 99999,
                "server_birth_id": "12345",
                "child_pgid": 99998,
                "child_birth_id": "12345",
                "attempt_id": "att-1",
            },
            {
                "boot_id": "00000000-0000-4000-8000-000000000001",
                "server_pid": 99999,
                "server_birth_id": "123abc",
                "child_pgid": 99998,
                "child_birth_id": "12345",
                "attempt_id": "att-1",
            },
            {
                "boot_id": "00000000-0000-4000-8000-000000000001",
                "server_pid": (1 << 31) + 5,
                "server_birth_id": "12345",
                "child_pgid": 99998,
                "child_birth_id": "12345",
                "attempt_id": "att-1",
            },
        ]
        for bad in bad_payloads:
            gpath.write_text(json.dumps(bad), encoding="utf-8")
            with pytest.raises(PermissionError):
                check_coach_ro_guard(coach_db)

    def test_m1_08_scandir_and_second_root_failure_leak_zero_fds(self, tmp_path: Path):
        """M1-08: Repeated `agy` mirror + sync-back cycles and second-root open errors leak 0 FDs."""
        llm_dir = tmp_path / "llm"
        (llm_dir / "plans" / "nested").mkdir(parents=True)
        (llm_dir / "skills" / "prog").mkdir(parents=True)
        (llm_dir / "README.md").write_text("# Top\n")
        (llm_dir / "plans" / "nested" / "week1.md").write_text("# Week 1\n")
        (llm_dir / "skills" / "prog" / "SKILL.md").write_text("# Skill\n")
        agy_ws = tmp_path / "agy_ws"

        # Warm-up one cycle before snapshotting open FDs
        base = _mirror_llm_dir_to_agy_workspace(llm_dir, agy_ws, capture_baseline=True)
        sync_agy_workspace_markdown_to_llm_dir(agy_ws, llm_dir, base)

        fds_before = len(os.listdir("/proc/self/fd"))
        for i in range(25):
            shas = _mirror_llm_dir_to_agy_workspace(llm_dir, agy_ws, capture_baseline=True)
            (agy_ws / "plans" / "nested" / "week1.md").write_text(f"# Week 1 v{i}\n")
            sync_agy_workspace_markdown_to_llm_dir(agy_ws, llm_dir, shas)

        # Also test second-root open failure (llm_dir replaced with a symlink before sync-back)
        bad_llm = tmp_path / "bad_llm_link"
        os.symlink(str(llm_dir), str(bad_llm))
        with pytest.raises(AgySyncConflictError):
            sync_agy_workspace_markdown_to_llm_dir(agy_ws, bad_llm, {})

        fds_after = len(os.listdir("/proc/self/fd"))
        assert fds_after == fds_before, f"FD leak detected: {fds_before} -> {fds_after}"

    def test_m1_09_and_m1_16_proposal_clock_frozen_starter_recovery_and_readonly_retry_clock(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-09 & M1-16:
        - Proposal turn's clock (`America/New_York`) is frozen in `Apply` and `fork(apply)` even
          when confirmed from `Asia/Tokyo`.
        - `fork(recover)` on a failed no-input `workout_feedback` starter preserves full starter
          workflow instructions, not just its label.
        - Read-only `/retry` without `sync_note` refreshes the device-local clock."""
        prompts_seen: list[str] = []
        prompt_log = tmp_path / "prompts.jsonl"

        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_m109.py",
            "import json, os, sys\n"
            "prompt = sys.stdin.read()\n"
            f"log_p = {str(prompt_log)!r}\n"
            "idx = len(open(log_p).readlines()) if os.path.exists(log_p) else 0\n"
            "open(log_p, 'a').write(json.dumps(prompt) + '\\n')\n"
            "if idx in (0, 3):\n"
            "    sys.stderr.write('simulated failure\\n')\n"
            "    sys.exit(1)\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-m109'}), flush=True)\n"
            "print(json.dumps({'type':'result','is_error':False,'result':'Move today workout\\n\\n[proposal]'}), flush=True)\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        app = FastAPI()
        router = create_router(
            db_dir / "assistant.db",
            coach_db_path=db_dir / "coach.db",
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")
        clock_app = ClientClockMiddleware(app, None)
        ny_off = str(int(datetime.now(ZoneInfo("America/New_York")).utcoffset().total_seconds() // 60))
        tokyo_off = str(int(datetime.now(ZoneInfo("Asia/Tokyo")).utcoffset().total_seconds() // 60))

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=clock_app), base_url="http://test"
                ) as ac:
                    # 1. Start no-input `workout_feedback` starter in UTC -> idx 0 fails!
                    r0 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "starter_id": "workout_feedback"},
                        headers={"X-Client-Zone": "UTC", "X-Client-Offset-Min": "0"},
                    )
                    adm0 = r0.json()
                    assert (await _wait_terminal(ac, adm0["attempt_id"]))["status"] == "failed"

                    # 2. Retry read-only Turn 1 WITHOUT sync_note in America/New_York -> idx 1 succeeds with proposal!
                    r1 = await ac.post(
                        f"/api/assistant/threads/{adm0['thread_id']}/retry",
                        json={"expected_attempt_id": adm0["attempt_id"]},
                        headers={"X-Client-Zone": "America/New_York", "X-Client-Offset-Min": ny_off},
                    )
                    adm1 = r1.json()
                    assert (await _wait_terminal(ac, adm1["attempt_id"]))["status"] == "completed"

                    detail1 = (await ac.get(f"/api/assistant/threads/{adm0['thread_id']}")).json()
                    prop_id = detail1["proposal_message_id"]

                    # 3. Apply via /fork(apply) from Asia/Tokyo -> idx 2 must freeze America/New_York!
                    r2 = await ac.post(
                        f"/api/assistant/threads/{adm0['thread_id']}/fork",
                        json={
                            "provider": "claude",
                            "action": "apply",
                            "proposal_message_id": prop_id,
                        },
                        headers={"X-Client-Zone": "Asia/Tokyo", "X-Client-Offset-Min": tokyo_off},
                    )
                    adm2 = r2.json()
                    assert (await _wait_terminal(ac, adm2["attempt_id"]))["status"] == "completed"

                    # 4. Also test fork(recover) on a failed no-input starter thread (idx 3 fails, idx 4 recovers)
                    r3 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "starter_id": "workout_feedback"},
                    )
                    adm3 = r3.json()
                    assert (await _wait_terminal(ac, adm3["attempt_id"]))["status"] == "failed"

                    r4 = await ac.post(
                        f"/api/assistant/threads/{adm3['thread_id']}/fork",
                        json={
                            "provider": "claude",
                            "action": "recover",
                            "expected_attempt_id": adm3["attempt_id"],
                        },
                    )
                    adm4 = r4.json()
                    assert (await _wait_terminal(ac, adm4["attempt_id"]))["status"] == "completed"
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())
        prompts_seen = [json.loads(ln) for ln in prompt_log.read_text().splitlines()]
        assert len(prompts_seen) == 5

        # idx 1 (read-only retry without sync_note): carries refreshed America/New_York clock!
        assert "America/New_York" in prompts_seen[1]
        # idx 2 (fork apply from Asia/Tokyo): <approved_proposal_snapshot> froze America/New_York!
        snap_start = prompts_seen[2].index("<approved_proposal_snapshot>")
        snap_end = prompts_seen[2].index("</approved_proposal_snapshot>")
        snap_section = prompts_seen[2][snap_start:snap_end]
        assert "America/New_York" in snap_section
        assert "Asia/Tokyo" not in snap_section
        # idx 4 (fork recover of failed no-input workout_feedback starter): keeps full template!
        assert "Workflow: Post-workout feedback." in prompts_seen[4]
        assert "garmy-localdb" in prompts_seen[4]

    def test_m1_10_early_cli_exit_with_simultaneous_stdout_and_held_pipe_drains_fast(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-10: CLI emits a progress frame, spawns a child holding stdout open, and exits 0
        without a result frame -> bounded 250ms drain triggers immediately (< 3s, not 360s)."""
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_m110.py",
            "import json, subprocess, sys\n"
            "_ = sys.stdin.read()\n"
            # Child inherits stdout pipe and sleeps 20s
            "subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(20)'])\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-m110'}), flush=True)\n"
            "sys.exit(0)\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        app = FastAPI()
        router = create_router(
            db_dir / "assistant.db",
            coach_db_path=db_dir / "coach.db",
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    t0 = time.monotonic()
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Early exit held pipe"},
                    )
                    settled = await _wait_terminal(ac, r.json()["attempt_id"], timeout=6.0)
                    elapsed = time.monotonic() - t0
                    assert settled["status"] == "failed"
                    assert elapsed < 5.0
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())

    def test_m1_11_and_m1_12_fifo_nonblocking_rejection_and_symlink_socket_dir_protection(
        self, tmp_path: Path
    ):
        """M1-11 & M1-12:
        - FIFOs at `.assistant_ro_guard`, `agy` oauth token, or sync-back destination fail
          immediately with `O_NONBLOCK` without blocking.
        - A symlink at `assistant_gates` raises `ELOOP` without `chmod`ing the symlink target."""
        # 1. FIFO at .assistant_ro_guard
        coach_db = tmp_path / "coach.db"
        create_coach_router(coach_db)
        gpath = guard_path_for_coach_db(coach_db)
        os.mkfifo(gpath)
        t0 = time.monotonic()
        with pytest.raises(PermissionError):
            check_coach_ro_guard(coach_db)
        assert time.monotonic() - t0 < 0.3
        gpath.unlink()

        # 2. FIFO at agy_workspace sync-back file
        ws = tmp_path / "ws"
        llm = tmp_path / "llm"
        (ws / ".git").mkdir(parents=True)
        (llm / "plans").mkdir(parents=True)
        (ws / "plans").mkdir(parents=True)
        (ws / "plans" / "p.md").write_text("# New\n")
        os.mkfifo(llm / "plans" / "p.md")
        t1 = time.monotonic()
        with pytest.raises(AgySyncConflictError):
            sync_agy_workspace_markdown_to_llm_dir(ws, llm, {"plans/p.md": "deadbeef"})
        assert time.monotonic() - t1 < 0.3

        # 3. Symlink at assistant_gates directory preserves target permissions (0755)
        victim_dir = tmp_path / "victim_dir"
        victim_dir.mkdir()
        victim_dir.chmod(0o755)
        gates_link = tmp_path / "assistant_gates"
        os.symlink(str(victim_dir), str(gates_link))

        with pytest.raises(OSError) as exc_info:
            _open_socket_dir_addr(gates_link / "att.sock", create_dir=True)
        assert exc_info.value.errno == errno.ELOOP
        assert (victim_dir.stat().st_mode & 0o777) == 0o755

    def test_m1_13_m1_14_m1_15_m1_17_m1_18_validation_dedup_precedence_and_retention(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-13, M1-14, M1-15, M1-17, M1-18:
        - M1-13: Exception in orphan cancel worker still unregisters `orphan_tasks` and sets `done_event`.
        - M1-14: `StrictInt` rejects `"2"`, `2.0`, `True` on `proposal_message_id`; `1 << 70` path ID -> `404`.
        - M1-15: Reusing committed `client_request_id` with `action: "bogus"` returns `409 request_id_conflict`;
                 fresh `action: ""` returns `422 validation_error`.
        - M1-17: Expired (>7d) `attempt_receipts` row is ignored on `GET /attempts/{id}` and `/stop`.
        - M1-18: Starter template >64 KiB UTF-8 (<=32,768 4-byte chars) fails config validation."""
        # M1-18: 20,000 4-byte emoji = 20,000 chars (<=32,768) but 80,000 UTF-8 bytes (>65,536)
        bad_cfg = tmp_path / "bad_assistant.json"
        bad_cfg.write_text(
            json.dumps(
                {
                    "starters": [
                        {
                            "id": "huge_utf8",
                            "label": "Huge",
                            "description": "Oversized UTF-8 template",
                            "requires_input": False,
                            "prompt_template": "\U0001f3cb" * 20_000,
                        }
                    ]
                }
            ),
            encoding="utf-8",
        )
        with pytest.raises(AssistantConfigError, match="UTF-8 bytes"):
            load_assistant_config(bad_cfg)

        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_m114.py",
            "import json, sys\n"
            "_ = sys.stdin.read()\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-m114'}), flush=True)\n"
            "print(json.dumps({'type':'result','is_error':False,'result':'Done\\n\\n[proposal]'}), flush=True)\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        asst_db = db_dir / "assistant.db"
        app = FastAPI()
        router = create_router(
            asst_db,
            coach_db_path=db_dir / "coach.db",
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")
        coord = router.state_coordinator

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    # M1-14: Oversized 64-bit path ID returns clean 404 (never SQLite OverflowError)
                    huge_id = 1 << 70
                    r_huge = await ac.get(f"/api/assistant/threads/{huge_id}")
                    assert r_huge.status_code == 404
                    assert r_huge.json()["error_code"] == "thread_not_found"

                    # Create valid thread with a committed client_request_id
                    req_id = str(uuid.uuid4())
                    r_create = await ac.post(
                        "/api/assistant/threads",
                        json={
                            "client_request_id": req_id,
                            "provider": "claude",
                            "message": "Initial message",
                        },
                    )
                    assert r_create.status_code == 201
                    tid = r_create.json()["thread_id"]
                    await _wait_terminal(ac, r_create.json()["attempt_id"])

                    # M1-14: Coercive proposal_message_id ("2", 2.0, True) rejected as schema 422
                    for bad_pid in ("2", 2.0, True):
                        r_bad = await ac.post(
                            f"/api/assistant/threads/{tid}/messages",
                            json={"action": "apply", "proposal_message_id": bad_pid},
                        )
                        assert r_bad.status_code == 422
                        assert isinstance(r_bad.json()["detail"], list)

                    # M1-15: Reusing committed req_id with action="bogus" returns 409 request_id_conflict!
                    r_conflict = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={"client_request_id": req_id, "action": "bogus", "message": "hi"},
                    )
                    assert r_conflict.status_code == 409
                    assert r_conflict.json()["error_code"] == "request_id_conflict"

                    r_retry_conflict = await ac.post(
                        f"/api/assistant/threads/{tid}/retry",
                        json={"client_request_id": req_id, "expected_attempt_id": "   "},
                    )
                    assert r_retry_conflict.status_code == 409
                    assert r_retry_conflict.json()["error_code"] == "request_id_conflict"

                    # Explicit empty action="" on fresh request returns 422 validation_error
                    r_empty_act = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={"action": "", "message": "hello"},
                    )
                    assert r_empty_act.status_code == 422
                    assert r_empty_act.json()["error_code"] == "validation_error"

                    # M1-17: Expired >7d attempt_receipts row is ignored on read
                    with get_db(asst_db) as conn:
                        conn.execute(
                            """
                            INSERT INTO attempt_receipts
                                (attempt_id, thread_id, message_id, status, coach_mutated, completed_at)
                            VALUES ('att-expired-8d', 999, 999, 'completed', 0, '2020-01-01T00:00:00.000000Z')
                            """
                        )
                        conn.commit()
                    r_exp_get = await ac.get("/api/assistant/attempts/att-expired-8d")
                    assert r_exp_get.status_code == 404
                    assert r_exp_get.json()["error_code"] == "attempt_not_found"

                    r_exp_stop = await ac.post(
                        "/api/assistant/threads/999/stop",
                        json={"attempt_id": "att-expired-8d"},
                    )
                    assert r_exp_stop.status_code == 404
                    assert r_exp_stop.json()["error_code"] == "thread_not_found"

                    # M1-13: Exception inside orphan cancel worker still cleans orphan_tasks & sets done_event
                    import modules.assistant as asst_mod

                    monkeypatch.setattr(
                        asst_mod,
                        "evaluate_group_state",
                        lambda *a, **k: (_ for _ in ()).throw(RuntimeError("boom")),
                    )
                    entry = coord._start_or_reuse_orphan_cancel_locked(
                        {
                            "id": 123,
                            "attempt_id": "att-boom-m113",
                            "runner_pgid": 12345,
                            "runner_birth_id": "12345",
                            "runner_boot_id": coord._boot_id,
                        }
                    )
                    await asyncio.wait_for(entry.done_event.wait(), timeout=2.0)
                    assert "att-boom-m113" not in coord.orphan_tasks
            finally:
                await coord.shutdown()

        _run_async(_run())
