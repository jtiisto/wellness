"""Deterministic async concurrency, timeout, `/stop`, and orphan recovery tests.

Uses `httpx.AsyncClient(transport=httpx.ASGITransport(app=...))` on an isolated
single event loop per test (`_run_async`) with explicit thread/event pause
points to deterministically verify:
1. Shielded `admit_task` across mid-SQLite HTTP disconnect (`asyncio.shield`).
2. Preflight worker join (`asyncio.shield(inflight_preflight_future)`) on BOTH
   `turn_timeout_sec` expiry and `/stop` cancellation while paused *after*
   `abort_preflight` check (right before `.assistant_ro_guard` write), plus zero
   `os.killpg` calls when `released == False` and zero stale-guard races on an
   immediately following `Apply` turn.
3. Zero `os.killpg` calls when `released == False` across `AgyPreflightError`
   and pre-release `coordinator.shutdown()`.
4. Silent-streaming `turn_timeout_sec` expiry (`VERIFIED_GONE`, `.assistant_ro_guard`
   unlinked, `"Assistant turn timed out after 1s"`).
5. Strict `3.5s` `/stop` deadline while `_wait_proc_sync` is stalled off-loop
   (`409 stop_in_progress`, non-blocked event loop, zero post-deadline DB reads,
   and clean background settlement once released).
6. Ownerless orphan `/stop` and router startup recovery over `<attempt_id>.sock`
   (`pidfd_send_signal` across direct CLI and reparented subreaper descendants).
"""
from __future__ import annotations

import asyncio
import json
import os
import signal
import sqlite3
import subprocess
import sys
import textwrap
import threading
import time
import uuid
from pathlib import Path
from typing import Any

import httpx
import pytest
from fastapi import FastAPI

import modules.assistant as assistant_mod
from config import PROJECT_ROOT
from modules.assistant import AttemptCoordinator, create_router
from modules.assistant_db import init_assistant_db
from modules.assistant_gate import (
    GroupState,
    evaluate_group_state,
    get_boot_id,
    guard_path_for_coach_db,
    request_orphan_gate_shutdown,
    write_coach_ro_guard,
)
from modules.db import DbAccessor, get_utc_now, immediate_transaction

from .test_assistant_endpoints import (
    FakeCliHarness,
    _coach_plan_dates,
    _extract_coordinator,
    _run_async,
    _seed_coach_workout_on_date,
    _wait_until_attempt_terminal,
)

pytestmark = pytest.mark.integration


def _assert_pid_dead(pid: int, timeout_sec: float = 3.0) -> None:
    deadline = time.monotonic() + timeout_sec
    while time.monotonic() < deadline:
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return
        time.sleep(0.03)
    raise AssertionError(f"Expected PID {pid} to be dead within {timeout_sec}s")


def _spawn_detached_orphan_gate(
    *,
    tmp_path: Path,
    data_dir: Path,
    attempt_id: str,
) -> dict[str, Any]:
    """Spawn a real `assistant_gate.py` + sleeping CLI + double-forked grandchild
    via an intermediate exiting launcher subprocess so `assistant_gate` has no
    living parent `Popen` in this test process (matching a real crashed server)."""
    marker_path = tmp_path / f"orphan_pids_{attempt_id}.json"
    sleeper_cli = tmp_path / f"orphan_sleeper_{attempt_id}.py"
    sleeper_cli.write_text(
        f"#!{sys.executable}\n"
        + textwrap.dedent(
            f"""\
            import json
            import os
            import subprocess
            import sys
            import time
            from pathlib import Path

            # Spawn a double-forked grandchild that reparents to assistant_gate's subreaper!
            launcher_code = (
                "import subprocess, sys; "
                "c = subprocess.Popen("
                "[sys.executable, '-c', 'import time; time.sleep(30)'], "
                "stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL"
                "); "
                "print(c.pid)"
            )
            p = subprocess.Popen([sys.executable, "-c", launcher_code], stdout=subprocess.PIPE, text=True)
            out, _ = p.communicate(timeout=5.0)
            grandchild_pid = int(out.strip())

            Path({str(marker_path)!r}).write_text(
                json.dumps({{
                    "cli_pid": os.getpid(),
                    "grandchild_pid": grandchild_pid,
                    "pgid": os.getpgrp(),
                }}),
                encoding="utf-8",
            )
            time.sleep(30)
            """
        ),
        encoding="utf-8",
    )
    os.chmod(sleeper_cli, 0o755)

    sock_path = data_dir / "assistant_gates" / f"{attempt_id}.sock"
    launcher_script = textwrap.dedent(
        f"""\
        import json
        import os
        import subprocess
        import sys

        gate_r, gate_w = os.pipe()
        status_r, status_w = os.pipe()
        os.set_inheritable(gate_w, False)
        os.set_inheritable(status_r, False)

        env = os.environ.copy()
        root = {str(PROJECT_ROOT)!r}
        env["PYTHONPATH"] = root + (":" + env["PYTHONPATH"] if env.get("PYTHONPATH") else "")

        proc = subprocess.Popen(
            [
                sys.executable,
                "-m",
                "src.modules.assistant_gate",
                str(gate_r),
                str(status_w),
                {str(sock_path)!r},
                {str(sleeper_cli)!r},
            ],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            env=env,
            start_new_session=True,
            pass_fds=(gate_r, status_w),
            close_fds=True,
        )
        os.close(gate_r)
        os.close(status_w)

        with os.fdopen(status_r, "rb") as sf:
            ready_line = sf.readline().decode("utf-8").strip()
        ready = json.loads(ready_line)
        os.write(gate_w, b"1")
        os.close(gate_w)
        print(json.dumps(ready))
        """
    )
    res = subprocess.run(
        [sys.executable, "-c", launcher_script],
        capture_output=True,
        text=True,
        check=True,
    )
    ready_info = json.loads(res.stdout.strip())
    pgid = int(ready_info["pgid"])
    birth_id = str(ready_info["birth_id"])

    deadline = time.monotonic() + 5.0
    while not marker_path.exists() and time.monotonic() < deadline:
        time.sleep(0.02)
    if not marker_path.exists():
        request_orphan_gate_shutdown(
            sock_path, runner_pgid=pgid, runner_birth_id=birth_id, timeout_sec=2.0
        )
        raise AssertionError("Orphan sleeper CLI did not write PID marker")
    pids = json.loads(marker_path.read_text(encoding="utf-8"))
    return {
        "pgid": pgid,
        "birth_id": birth_id,
        "boot_id": get_boot_id(),
        "cli_pid": int(pids["cli_pid"]),
        "grandchild_pid": int(pids["grandchild_pid"]),
        "sock_path": sock_path,
    }


def _insert_orphan_turn_in_db(
    acc: DbAccessor,
    *,
    attempt_id: str,
    action: str,
    pgid: int,
    birth_id: str,
    boot_id: str,
) -> tuple[int, int]:
    """Insert a synthetic `2030-01-*` thread and `running` assistant message row."""
    now = get_utc_now()
    with acc.get_db() as conn:
        with immediate_transaction(conn) as cur:
            cur.execute(
                """
                INSERT INTO threads
                    (title, provider, model, provider_session_id, starter_id,
                     forked_from_id, open_proposal_message_id, coach_mutated,
                     created_at, updated_at)
                VALUES ('Orphan thread 2030-01-20', 'agy', 'gemini-4-carbon-high',
                        'agy-orphan-sid', NULL, NULL, NULL, 0, ?, ?)
                """,
                (now, now),
            )
            tid = int(cur.lastrowid)
            cur.execute(
                """
                INSERT INTO messages
                    (thread_id, ordinal, role, action, display_text, prompt_sent,
                     attempt_id, attempt_num, status, coach_mutated,
                     created_at, started_at, completed_at)
                VALUES (?, 0, 'user', ?, 'Orphan request 2030-01-20', 'prompt',
                        '', 1, 'completed', 0, ?, ?, ?)
                """,
                (tid, action, now, now, now),
            )
            cur.execute(
                """
                INSERT INTO messages
                    (thread_id, ordinal, role, action, display_text, prompt_sent,
                     attempt_id, attempt_num, status, runner_pgid, runner_birth_id,
                     runner_boot_id, coach_mutated, created_at, started_at)
                VALUES (?, 1, 'assistant', ?, '', 'prompt',
                        ?, 1, 'running', ?, ?, ?, 0, ?, ?)
                """,
                (tid, action, attempt_id, pgid, birth_id, boot_id, now, now),
            )
            mid = int(cur.lastrowid)
    return tid, mid


# ==================== Test 1: Shielded `admit_task` Across Mid-SQLite Disconnect ====================


class TestShieldedAdmitTask:
    def test_mid_sqlite_http_disconnect_does_not_abort_registration_spawn_or_dedup_receipt(
        self,
        test_app,
        tmp_path: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        harness = FakeCliHarness(tmp_path, monkeypatch)
        ws = tmp_path / "llm_ws_t1"
        ws.mkdir(parents=True, exist_ok=True)
        monkeypatch.setenv("ASSISTANT_LLM_DIR", str(ws))
        harness.enqueue(
            {
                "session_id": "agy-shield-sid",
                "response": "Completed after client disconnected mid-admission.",
            }
        )

        orig_store_dedup = assistant_mod.store_request_dedup
        release_worker = threading.Event()
        cid = str(uuid.uuid4())

        async def _scenario():
            loop = asyncio.get_running_loop()
            entered_worker = asyncio.Event()
            coord = _extract_coordinator(test_app)
            assert coord is not None

            registered_states = []
            orig_run_attempt = coord.run_attempt

            async def _spy_run_attempt(state):
                registered_states.append(state)
                return await orig_run_attempt(state)

            monkeypatch.setattr(coord, "run_attempt", _spy_run_attempt)

            def _paused_store_dedup(cur, client_request_id, method_path, payload_hash, receipt, now):
                orig_store_dedup(cur, client_request_id, method_path, payload_hash, receipt, now)
                if client_request_id == cid:
                    loop.call_soon_threadsafe(entered_worker.set)
                    assert release_worker.wait(timeout=10.0), "Worker thread timed out waiting for release"

            monkeypatch.setattr(assistant_mod, "store_request_dedup", _paused_store_dedup)

            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    payload = {
                        "client_request_id": cid,
                        "provider": "agy",
                        "message": "Check workout schedule for 2030-01-20",
                    }
                    req_task = asyncio.create_task(
                        ac.post("/api/assistant/threads", json=payload)
                    )

                    # Wait until admission is inside the off-loop SQLite transaction BEFORE returning
                    await asyncio.wait_for(entered_worker.wait(), timeout=5.0)
                    assert coord.active_attempt is None

                    # Simulate mid-flight HTTP client disconnect by cancelling the request task
                    req_task.cancel()
                    with pytest.raises(asyncio.CancelledError):
                        await req_task

                    # Shielded admit_task MUST still be retained and alive on coordinator!
                    assert len(coord._retained_tasks) == 1

                    # Allow SQLite admission worker to finish committing and returning
                    release_worker.set()
                    await asyncio.gather(*list(coord._retained_tasks))

                    # AttemptState WAS registered and run_attempt WAS spawned!
                    assert len(registered_states) == 1
                    st = registered_states[0]
                    await asyncio.wait_for(st.done_event.wait(), timeout=10.0)

                    # Replaying client_request_id returns the exact committed 201 receipt verbatim!
                    replay_resp = await ac.post("/api/assistant/threads", json=payload)
                    assert replay_resp.status_code == 201
                    receipt = replay_resp.json()
                    assert receipt == {
                        "thread_id": st.thread_id,
                        "message_id": st.message_id,
                        "attempt_id": st.attempt_id,
                        "attempt_num": 1,
                        "started_at": receipt["started_at"],
                        "status": "pending",
                    }

                    att = await ac.get(f"/api/assistant/attempts/{st.attempt_id}")
                    assert att.status_code == 200
                    assert att.json()["status"] == "completed"
            finally:
                release_worker.set()
                await coord.shutdown()

        _run_async(_scenario())


# ==================== Test 2: Preflight Worker Join on Timeout AND `/stop` ====================


class TestPreflightWorkerJoinAndZeroKillpg:
    def test_preflight_worker_paused_after_abort_check_is_joined_on_turn_timeout_before_guard_unlink_or_slot_release(
        self,
        test_app,
        tmp_path: Path,
        tmp_coach_db: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        _seed_coach_workout_on_date(tmp_coach_db, "2030-01-20")
        harness = FakeCliHarness(tmp_path, monkeypatch)
        ws = tmp_path / "llm_ws_t2a"
        (ws / "plans").mkdir(parents=True, exist_ok=True)
        monkeypatch.setenv("ASSISTANT_LLM_DIR", str(ws))

        harness.enqueue(
            # 1. Setup thread with an open proposal ready for immediate Apply
            {
                "session_id": "agy-ready-apply",
                "response": "Ready proposal: move 2030-01-20 to 2030-01-22.\n\n[proposal]",
            },
            # 2. Immediate Apply turn launched right after timed-out preflight turn releases slot
            {
                "coach_move": {"from_date": "2030-01-20", "to_date": "2030-01-22"},
                "response": "Applied move 2030-01-20 -> 2030-01-22 cleanly with zero stale guard!",
            },
        )

        orig_write_guard = assistant_mod.write_coach_ro_guard
        orig_killpg = os.killpg
        release_guard_write = threading.Event()
        guard_path = guard_path_for_coach_db(tmp_coach_db)

        async def _scenario():
            loop = asyncio.get_running_loop()
            paused_post_abort_check = asyncio.Event()
            coord = _extract_coordinator(test_app)
            assert coord is not None

            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # Step 0: Create a thread with an open proposal so Apply is ready to run next.
                    r_prep = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Prepare move 2030-01-20"},
                    )
                    assert r_prep.status_code == 201
                    prep_tid = r_prep.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, r_prep.json()["attempt_id"])
                    prop_id = (await ac.get(f"/api/assistant/threads/{prep_tid}")).json()[
                        "proposal_message_id"
                    ]

                    # Configure turn_timeout_sec = 1 for the paused preflight turn.
                    cfg_path = tmp_path / "timeout_1s.json"
                    cfg_path.write_text(
                        json.dumps({"default_provider": "agy", "turn_timeout_sec": 1}),
                        encoding="utf-8",
                    )
                    monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(cfg_path))

                    killpg_calls: list[tuple[int, int]] = []

                    def _spy_killpg(pgid: int, sig: int) -> None:
                        killpg_calls.append((pgid, sig))
                        return orig_killpg(pgid, sig)

                    monkeypatch.setattr(os, "killpg", _spy_killpg)

                    pause_armed = {"on": True}

                    def _paused_write_guard(*args, **kwargs):
                        if pause_armed["on"]:
                            pause_armed["on"] = False
                            # At this point _run_preflight_sync has ALREADY evaluated
                            # `if state.action == "message" and not abort_preflight.is_set():`!
                            loop.call_soon_threadsafe(paused_post_abort_check.set)
                            assert release_guard_write.wait(timeout=10.0)
                        return orig_write_guard(*args, **kwargs)

                    monkeypatch.setattr(assistant_mod, "write_coach_ro_guard", _paused_write_guard)

                    # Launch Turn 1 (action == "message") which pauses right before writing .assistant_ro_guard
                    r_to = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Pause in preflight 2030-01-20"},
                    )
                    assert r_to.status_code == 201
                    to_tid = r_to.json()["thread_id"]
                    to_aid = r_to.json()["attempt_id"]

                    await asyncio.wait_for(paused_post_abort_check.wait(), timeout=5.0)

                    # Wait past turn_timeout_sec = 1s while worker is STILL paused!
                    await asyncio.sleep(1.25)

                    # Single-flight slot MUST still be occupied while finally: joins inflight_preflight_future!
                    assert coord.active_attempt is not None
                    assert coord.active_attempt.attempt_id == to_aid
                    busy_try = await ac.post(
                        f"/api/assistant/threads/{prep_tid}/messages",
                        json={"action": "apply", "proposal_message_id": prop_id},
                    )
                    assert busy_try.status_code == 409
                    assert busy_try.json()["error_code"] == "busy"

                    # Now release the paused worker so it writes .assistant_ro_guard and returns;
                    # finally: joins it, reaps unreleased gate, unlinks .assistant_ro_guard, and releases slot!
                    release_guard_write.set()
                    settled_to = await _wait_until_attempt_terminal(ac, to_aid)
                    assert settled_to["status"] == "failed"
                    assert not guard_path.exists(), "Stale .assistant_ro_guard leaked after preflight join!"

                    # Zero os.killpg calls occurred because released == False!
                    assert killpg_calls == []

                    to_detail = (await ac.get(f"/api/assistant/threads/{to_tid}")).json()
                    assert to_detail["messages"][1]["error_message"] == "Assistant turn timed out after 1s"

                    # Restore normal timeout and immediately launch Apply turn — must never hit stale guard!
                    cfg_path.write_text(
                        json.dumps({"default_provider": "agy", "turn_timeout_sec": 60}),
                        encoding="utf-8",
                    )
                    monkeypatch.setattr(os, "killpg", orig_killpg)

                    r_apply = await ac.post(
                        f"/api/assistant/threads/{prep_tid}/messages",
                        json={"action": "apply", "proposal_message_id": prop_id},
                    )
                    assert r_apply.status_code == 201, r_apply.text
                    settled_apply = await _wait_until_attempt_terminal(ac, r_apply.json()["attempt_id"])
                    assert settled_apply["status"] == "completed"
                    assert settled_apply["coach_mutated"] is True
            finally:
                release_guard_write.set()
                await coord.shutdown()

        _run_async(_scenario())
        assert _coach_plan_dates(tmp_coach_db) == ["2030-01-22"]

    def test_preflight_worker_paused_after_abort_check_is_joined_on_stop_before_guard_unlink_or_slot_release(
        self,
        test_app,
        tmp_path: Path,
        tmp_coach_db: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        _seed_coach_workout_on_date(tmp_coach_db, "2030-01-20")
        harness = FakeCliHarness(tmp_path, monkeypatch)
        ws = tmp_path / "llm_ws_t2b"
        (ws / "plans").mkdir(parents=True, exist_ok=True)
        monkeypatch.setenv("ASSISTANT_LLM_DIR", str(ws))

        harness.enqueue(
            {
                "session_id": "agy-stop-pf-sid",
                "response": "Open proposal: move 2030-01-20 to 2030-01-22.\n\n[proposal]",
            },
            {
                "coach_move": {"from_date": "2030-01-20", "to_date": "2030-01-22"},
                "response": "Apply succeeded immediately after preflight /stop!",
            },
        )

        orig_write_guard = assistant_mod.write_coach_ro_guard
        orig_killpg = os.killpg
        release_guard_write = threading.Event()
        guard_path = guard_path_for_coach_db(tmp_coach_db)

        async def _scenario():
            loop = asyncio.get_running_loop()
            paused_post_abort_check = asyncio.Event()
            coord = _extract_coordinator(test_app)
            assert coord is not None

            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # Turn 1 opens proposal
                    r1 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Propose move for 2030-01-20"},
                    )
                    tid = r1.json()["thread_id"]
                    await _wait_until_attempt_terminal(ac, r1.json()["attempt_id"])
                    prop_id = (await ac.get(f"/api/assistant/threads/{tid}")).json()[
                        "proposal_message_id"
                    ]

                    killpg_calls: list[tuple[int, int]] = []

                    def _spy_killpg(pgid: int, sig: int) -> None:
                        killpg_calls.append((pgid, sig))
                        return orig_killpg(pgid, sig)

                    monkeypatch.setattr(os, "killpg", _spy_killpg)

                    pause_armed = {"on": True}

                    def _paused_write_guard(*args, **kwargs):
                        if pause_armed["on"]:
                            pause_armed["on"] = False
                            loop.call_soon_threadsafe(paused_post_abort_check.set)
                            assert release_guard_write.wait(timeout=10.0)
                        return orig_write_guard(*args, **kwargs)

                    monkeypatch.setattr(assistant_mod, "write_coach_ro_guard", _paused_write_guard)

                    # Launch Turn 2 (action == "message") and pause right before writing .assistant_ro_guard
                    r2 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={"action": "message", "message": "Follow-up paused in preflight"},
                    )
                    assert r2.status_code == 201
                    msg_aid = r2.json()["attempt_id"]
                    await asyncio.wait_for(paused_post_abort_check.wait(), timeout=5.0)

                    # Issue /stop while worker is paused post-abort_preflight check!
                    stop_task = asyncio.create_task(
                        ac.post(
                            f"/api/assistant/threads/{tid}/stop",
                            json={"attempt_id": msg_aid},
                        )
                    )
                    await asyncio.sleep(0.15)

                    # /stop and finally: MUST block waiting for inflight_preflight_future before releasing slot!
                    assert not stop_task.done()
                    assert coord.active_attempt is not None
                    assert coord.active_attempt.attempt_id == msg_aid

                    # Release paused preflight worker -> writes guard, finally: unlinks it & settles cancelled!
                    release_guard_write.set()
                    stop_resp = await asyncio.wait_for(stop_task, timeout=5.0)
                    assert stop_resp.status_code == 200
                    assert stop_resp.json() == {
                        "status": "cancelled",
                        "attempt_id": msg_aid,
                        "coach_mutated": False,
                    }
                    assert not guard_path.exists(), "Stale .assistant_ro_guard leaked after /stop join!"
                    assert killpg_calls == []

                    monkeypatch.setattr(os, "killpg", orig_killpg)

                    # Immediately launch Turn 3 Apply (Turn 1's proposal remained open!) -> succeeds!
                    r3 = await ac.post(
                        f"/api/assistant/threads/{tid}/messages",
                        json={"action": "apply", "proposal_message_id": prop_id},
                    )
                    assert r3.status_code == 201, r3.text
                    settled3 = await _wait_until_attempt_terminal(ac, r3.json()["attempt_id"])
                    assert settled3["status"] == "completed"
                    assert settled3["coach_mutated"] is True
            finally:
                release_guard_write.set()
                await coord.shutdown()

        _run_async(_scenario())
        assert _coach_plan_dates(tmp_coach_db) == ["2030-01-22"]


# ==================== Test 3: Zero `os.killpg` Across Preflight Error & Pre-Release Shutdown ====================


class TestZeroKillpgWhenUnreleased:
    def test_zero_killpg_calls_across_agy_preflight_error_and_prerelease_coordinator_shutdown(
        self,
        test_app,
        tmp_path: Path,
        tmp_coach_db: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        FakeCliHarness(tmp_path, monkeypatch)
        ws = tmp_path / "llm_ws_t3"
        ws.mkdir(parents=True, exist_ok=True)
        monkeypatch.setenv("ASSISTANT_LLM_DIR", str(ws))

        orig_killpg = os.killpg
        killpg_calls: list[tuple[int, int]] = []

        def _spy_killpg(pgid: int, sig: int) -> None:
            killpg_calls.append((pgid, sig))
            return orig_killpg(pgid, sig)

        monkeypatch.setattr(os, "killpg", _spy_killpg)

        src_cli_dir = Path(os.environ["ASSISTANT_AGY_SOURCE_HOME"]) / ".gemini" / "antigravity-cli"
        oauth_file = src_cli_dir / "antigravity-oauth-token"
        saved_oauth = oauth_file.read_text(encoding="utf-8")

        orig_write_guard = assistant_mod.write_coach_ro_guard
        release_pf = threading.Event()

        async def _scenario():
            loop = asyncio.get_running_loop()
            paused_pf = asyncio.Event()
            coord = _extract_coordinator(test_app)
            assert coord is not None

            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    # --- Part A: AgyPreflightError (symlinked oauth token) while gate is spawned & unreleased ---
                    oauth_file.unlink()
                    dummy_target = tmp_path / "symlink_oauth_target"
                    dummy_target.write_text("secret\n", encoding="utf-8")
                    os.symlink(dummy_target, oauth_file)

                    r_err = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Trigger AgyPreflightError 2030-01-20"},
                    )
                    assert r_err.status_code == 201
                    err_aid = r_err.json()["attempt_id"]
                    err_tid = r_err.json()["thread_id"]
                    settled_err = await _wait_until_attempt_terminal(ac, err_aid)
                    assert settled_err["status"] == "failed"

                    err_detail = (await ac.get(f"/api/assistant/threads/{err_tid}")).json()
                    assert "antigravity-oauth-token" in (
                        err_detail["messages"][1].get("error_message") or ""
                    )
                    assert not coord.gate_sock_path(err_aid).exists()
                    assert killpg_calls == []

                    # --- Part B: Pre-release coordinator.shutdown() while paused in preflight ---
                    oauth_file.unlink()
                    oauth_file.write_text(saved_oauth, encoding="utf-8")

                    def _pause_on_guard(*args, **kwargs):
                        loop.call_soon_threadsafe(paused_pf.set)
                        assert release_pf.wait(timeout=10.0)
                        return orig_write_guard(*args, **kwargs)

                    monkeypatch.setattr(assistant_mod, "write_coach_ro_guard", _pause_on_guard)

                    r_sd = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Trigger pre-release shutdown 2030-01-20"},
                    )
                    assert r_sd.status_code == 201
                    sd_aid = r_sd.json()["attempt_id"]
                    await asyncio.wait_for(paused_pf.wait(), timeout=5.0)

                    shutdown_task = asyncio.create_task(coord.shutdown())
                    await asyncio.sleep(0.08)
                    release_pf.set()
                    await asyncio.wait_for(shutdown_task, timeout=5.0)

                    settled_sd = await _wait_until_attempt_terminal(ac, sd_aid)
                    assert settled_sd["status"] == "cancelled"
                    assert not coord.gate_sock_path(sd_aid).exists()
                    assert not guard_path_for_coach_db(tmp_coach_db).exists()
                    assert coord.active_attempt is None
                    assert killpg_calls == []
            finally:
                release_pf.set()
                await coord.shutdown()

        _run_async(_scenario())


# ==================== Test 4: Silent-Streaming `turn_timeout_sec` Expiry ====================


class TestSilentStreamingTurnTimeout:
    def test_silent_streaming_past_turn_timeout_terminates_group_unlinks_guard_and_settles_failed(
        self,
        test_app,
        tmp_path: Path,
        tmp_coach_db: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        ws = tmp_path / "llm_ws_t4"
        ws.mkdir(parents=True, exist_ok=True)
        monkeypatch.setenv("ASSISTANT_LLM_DIR", str(ws))

        cfg_path = tmp_path / "silent_timeout_1s.json"
        cfg_path.write_text(
            json.dumps({"default_provider": "agy", "turn_timeout_sec": 1}),
            encoding="utf-8",
        )
        monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(cfg_path))

        pids_marker = tmp_path / "silent_cli_pids.json"
        silent_agy = tmp_path / "silent_agy"
        silent_agy.write_text(
            f"#!{sys.executable}\n"
            + textwrap.dedent(
                f"""\
                import json
                import os
                import subprocess
                import sys
                import time
                from pathlib import Path

                sys.stdout.write(json.dumps({{"event": "init", "conversation_id": "agy-silent-1"}}) + "\\n")
                sys.stdout.flush()

                child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
                Path({str(pids_marker)!r}).write_text(
                    json.dumps({{
                        "cli_pid": os.getpid(),
                        "child_pid": child.pid,
                        "pgid": os.getpgrp(),
                    }}),
                    encoding="utf-8",
                )
                time.sleep(60)
                """
            ),
            encoding="utf-8",
        )
        os.chmod(silent_agy, 0o755)
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(silent_agy))

        guard_path = guard_path_for_coach_db(tmp_coach_db)

        async def _scenario():
            coord = _extract_coordinator(test_app)
            assert coord is not None
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Stream silently past 1s timeout"},
                    )
                    assert r.status_code == 201
                    tid = r.json()["thread_id"]
                    aid = r.json()["attempt_id"]

                    deadline = time.monotonic() + 5.0
                    while not pids_marker.exists() and time.monotonic() < deadline:
                        await asyncio.sleep(0.02)
                    assert pids_marker.exists()
                    assert guard_path.exists()

                    settled = await _wait_until_attempt_terminal(ac, aid, timeout_sec=10.0)
                    assert settled == {
                        "attempt_id": aid,
                        "thread_id": tid,
                        "message_id": r.json()["message_id"],
                        "status": "failed",
                        "coach_mutated": False,
                    }

                    detail = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert detail["status"] == "failed"
                    assert detail["resumable"] is False
                    assert (
                        detail["messages"][1]["error_message"]
                        == "Assistant turn timed out after 1s"
                    )
                    assert not guard_path.exists()
                    assert not coord.gate_sock_path(aid).exists()
            finally:
                await coord.shutdown()

        _run_async(_scenario())

        pids = json.loads(pids_marker.read_text(encoding="utf-8"))
        _assert_pid_dead(int(pids["cli_pid"]))
        _assert_pid_dead(int(pids["child_pid"]))
        assert (
            evaluate_group_state(int(pids["pgid"]), None, get_boot_id())
            == GroupState.VERIFIED_GONE
        )


# ==================== Test 5: Strict `3.5s` `/stop` Budget With Stalled `proc.wait` ====================


class TestStrictStopDeadlineOffLoop:
    def test_stop_returns_409_stop_in_progress_at_3_5s_with_zero_post_deadline_db_reads_when_proc_wait_stalls(
        self,
        test_app,
        tmp_path: Path,
        tmp_coach_db: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        ws = tmp_path / "llm_ws_t5"
        ws.mkdir(parents=True, exist_ok=True)
        monkeypatch.setenv("ASSISTANT_LLM_DIR", str(ws))

        started_marker = tmp_path / "fast_term_cli.json"
        fast_term_agy = tmp_path / "fast_term_agy"
        fast_term_agy.write_text(
            f"#!{sys.executable}\n"
            + textwrap.dedent(
                f"""\
                import json
                import os
                import signal
                import sys
                import time
                from pathlib import Path

                signal.signal(signal.SIGTERM, lambda s, f: sys.exit(0))
                sys.stdout.write(json.dumps({{"event": "init", "conversation_id": "agy-stall-wait"}}) + "\\n")
                sys.stdout.flush()
                Path({str(started_marker)!r}).write_text(json.dumps({{"pid": os.getpid()}}), encoding="utf-8")
                time.sleep(60)
                """
            ),
            encoding="utf-8",
        )
        os.chmod(fast_term_agy, 0o755)
        monkeypatch.setenv("ASSISTANT_AGY_BIN", str(fast_term_agy))

        orig_wait_proc = AttemptCoordinator._wait_proc_sync
        orig_stop_fast_read = assistant_mod.stop_fast_read
        release_proc_wait = threading.Event()
        guard_path = guard_path_for_coach_db(tmp_coach_db)

        async def _scenario():
            loop = asyncio.get_running_loop()
            entered_wait_proc = asyncio.Event()
            coord = _extract_coordinator(test_app)
            assert coord is not None

            def _stalled_wait_proc(proc: subprocess.Popen) -> int:
                loop.call_soon_threadsafe(entered_wait_proc.set)
                assert release_proc_wait.wait(timeout=15.0)
                return orig_wait_proc(proc)

            monkeypatch.setattr(coord, "_wait_proc_sync", _stalled_wait_proc)

            stop_db_read_times: list[float] = []

            def _spy_stop_fast_read(*args, **kwargs):
                stop_db_read_times.append(time.monotonic())
                return orig_stop_fast_read(*args, **kwargs)

            monkeypatch.setattr(assistant_mod, "stop_fast_read", _spy_stop_fast_read)

            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=test_app),
                    base_url="http://testserver",
                ) as ac:
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "agy", "message": "Stall proc.wait on stop 2030-01-20"},
                    )
                    assert r.status_code == 201
                    tid = r.json()["thread_id"]
                    aid = r.json()["attempt_id"]

                    deadline = time.monotonic() + 5.0
                    while not started_marker.exists() and time.monotonic() < deadline:
                        await asyncio.sleep(0.02)
                    assert started_marker.exists()

                    # Track event-loop responsiveness while /stop runs against stalled off-loop proc.wait
                    loop_ticks = {"count": 0, "running": True}

                    async def _heartbeat():
                        while loop_ticks["running"]:
                            await asyncio.sleep(0.1)
                            loop_ticks["count"] += 1

                    hb_task = asyncio.create_task(_heartbeat())
                    t0 = time.monotonic()
                    try:
                        stop_resp = await ac.post(
                            f"/api/assistant/threads/{tid}/stop",
                            json={"attempt_id": aid},
                        )
                    finally:
                        elapsed = time.monotonic() - t0
                        loop_ticks["running"] = False
                        await hb_task

                    assert entered_wait_proc.is_set()
                    assert stop_resp.status_code == 409
                    assert stop_resp.json() == {
                        "detail": "Turn termination is still in progress.",
                        "error_code": "stop_in_progress",
                    }
                    # Promptly fired at ~3.5s monotonic budget without event-loop starvation!
                    assert 3.3 <= elapsed <= 4.4, f"Expected ~3.5s /stop budget, got {elapsed:.3f}s"
                    assert loop_ticks["count"] >= 20, f"Event loop stalled (ticks={loop_ticks['count']})"

                    # Zero post-deadline DB reads! (Only the 2 initial pre-wait stop_fast_read calls ran.)
                    assert len(stop_db_read_times) == 2
                    assert all(ts < t0 + 3.4 for ts in stop_db_read_times)

                    # Guard and single-flight slot remain held while proc.wait is still unfinished!
                    assert guard_path.exists()
                    assert coord.active_attempt is not None
                    assert coord.active_attempt.attempt_id == aid

                    # Even while stalled, non-mutating endpoints remain responsive on the event loop
                    t_cfg = time.monotonic()
                    assert (await ac.get("/api/assistant/config")).status_code == 200
                    assert (time.monotonic() - t_cfg) < 0.5

                    # Now unblock proc.wait -> run_attempt finishes settling `cancelled`!
                    release_proc_wait.set()
                    settled = await _wait_until_attempt_terminal(ac, aid, timeout_sec=5.0)
                    assert settled["status"] == "cancelled"
                    assert settled["coach_mutated"] is False
                    assert not guard_path.exists()
                    assert coord.active_attempt is None

                    # Subsequent /stop returns idempotent 200 from attempt_receipts
                    stop_ok = await ac.post(
                        f"/api/assistant/threads/{tid}/stop",
                        json={"attempt_id": aid},
                    )
                    assert stop_ok.status_code == 200
                    assert stop_ok.json() == {
                        "status": "cancelled",
                        "attempt_id": aid,
                        "coach_mutated": False,
                    }
            finally:
                release_proc_wait.set()
                await coord.shutdown()

        _run_async(_scenario())


# ==================== Test 6: Ownerless Orphan `/stop` & Startup Recovery ====================


class TestOwnerlessOrphanStopAndStartupRecovery:
    @pytest.mark.parametrize(
        ("action", "expected_coach_mutated"),
        [("message", False), ("apply", True)],
    )
    def test_ownerless_orphan_stop_terminates_over_control_socket_with_pidfd_and_settles_cancelled(
        self,
        action: str,
        expected_coach_mutated: bool,
        tmp_path: Path,
        monkeypatch: pytest.MonkeyPatch,
    ):
        db_dir = tmp_path / f"orphan_stop_{action}"
        db_dir.mkdir(parents=True, exist_ok=True)
        asst_db = db_dir / "assistant.db"
        coach_db = db_dir / "coach.db"
        journal_db = db_dir / "journal.db"
        hr_db = db_dir / "hr.db"

        # Build a fresh router first (idle on startup), then simulate a crashed coordinator
        # by spawning a detached real assistant_gate + sleeping CLI + reparented grandchild
        # and inserting a `running` row directly in assistant.db (`coord.active_attempt is None`).
        app = FastAPI()
        router = create_router(
            asst_db,
            coach_db_path=coach_db,
            journal_db_path=journal_db,
            hr_db_path=hr_db,
        )
        app.include_router(router, prefix="/api/assistant")
        coord: AttemptCoordinator = router.state_coordinator
        assert coord.active_attempt is None

        aid = str(uuid.uuid4())
        orphan = _spawn_detached_orphan_gate(
            tmp_path=tmp_path,
            data_dir=db_dir,
            attempt_id=aid,
        )
        tid, _ = _insert_orphan_turn_in_db(
            coord.acc,
            attempt_id=aid,
            action=action,
            pgid=orphan["pgid"],
            birth_id=orphan["birth_id"],
            boot_id=orphan["boot_id"],
        )

        guard_path = guard_path_for_coach_db(coach_db)
        if action == "message":
            write_coach_ro_guard(
                coach_db,
                boot_id=orphan["boot_id"],
                server_pid=99999999,  # non-existent crashed server PID; child_pgid keeps guard live!
                server_birth_id="1",
                child_pgid=orphan["pgid"],
                child_birth_id=orphan["birth_id"],
                attempt_id=aid,
            )
            assert guard_path.exists()

        # Spy os.killpg in server process to confirm server NEVER sends external numeric SIGTERM/SIGKILL!
        orig_killpg = os.killpg
        external_signals: list[tuple[int, int]] = []

        def _spy_killpg(pgid: int, sig: int) -> None:
            if sig != 0:
                external_signals.append((pgid, sig))
            return orig_killpg(pgid, sig)

        monkeypatch.setattr(os, "killpg", _spy_killpg)

        async def _scenario():
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app),
                    base_url="http://testserver",
                ) as ac:
                    assert orphan["sock_path"].exists()
                    assert (
                        evaluate_group_state(
                            orphan["pgid"], orphan["birth_id"], orphan["boot_id"]
                        )
                        == GroupState.LIVE_OR_AMBIGUOUS
                    )

                    stop_resp = await ac.post(
                        f"/api/assistant/threads/{tid}/stop",
                        json={"attempt_id": aid},
                    )
                    assert stop_resp.status_code == 200, stop_resp.text
                    assert stop_resp.json() == {
                        "status": "cancelled",
                        "attempt_id": aid,
                        "coach_mutated": expected_coach_mutated,
                    }

                    detail = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                    assert detail["status"] == "cancelled"
                    assert detail["coach_mutated"] is expected_coach_mutated
                    assert detail["messages"][1]["status"] == "cancelled"
                    assert detail["messages"][1]["coach_mutated"] is expected_coach_mutated

                    rec = (await ac.get(f"/api/assistant/attempts/{aid}")).json()
                    assert rec == {
                        "attempt_id": aid,
                        "thread_id": tid,
                        "message_id": detail["messages"][1]["id"],
                        "status": "cancelled",
                        "coach_mutated": expected_coach_mutated,
                    }
            finally:
                if orphan["sock_path"].exists():
                    request_orphan_gate_shutdown(
                        orphan["sock_path"],
                        runner_pgid=orphan["pgid"],
                        runner_birth_id=orphan["birth_id"],
                        timeout_sec=2.0,
                    )
                await coord.shutdown()

        _run_async(_scenario())

        # Zero external numeric killpg signals sent by server; gate used internal pidfd_send_signal!
        assert external_signals == []
        _assert_pid_dead(orphan["cli_pid"])
        _assert_pid_dead(orphan["grandchild_pid"])
        assert (
            evaluate_group_state(orphan["pgid"], orphan["birth_id"], orphan["boot_id"])
            == GroupState.VERIFIED_GONE
        )
        assert not orphan["sock_path"].exists()
        assert not guard_path.exists()

    def test_startup_recovery_shuts_down_surviving_orphan_gate_and_settles_failed(
        self,
        tmp_path: Path,
    ):
        db_dir = tmp_path / "orphan_startup_recovery"
        db_dir.mkdir(parents=True, exist_ok=True)
        asst_db = db_dir / "assistant.db"
        coach_db = db_dir / "coach.db"

        acc = DbAccessor(asst_db, foreign_keys=True)
        init_assistant_db(acc)

        aid = str(uuid.uuid4())
        orphan = _spawn_detached_orphan_gate(
            tmp_path=tmp_path,
            data_dir=db_dir,
            attempt_id=aid,
        )
        tid, mid = _insert_orphan_turn_in_db(
            acc,
            attempt_id=aid,
            action="apply",
            pgid=orphan["pgid"],
            birth_id=orphan["birth_id"],
            boot_id=orphan["boot_id"],
        )
        guard_path = write_coach_ro_guard(
            coach_db,
            boot_id=orphan["boot_id"],
            server_pid=99999999,
            server_birth_id="1",
            child_pgid=orphan["pgid"],
            child_birth_id=orphan["birth_id"],
            attempt_id=aid,
        )
        assert guard_path.exists()

        try:
            # Booting a fresh router on `asst_db` runs `recover_orphans_on_startup_sync()`
            app = FastAPI()
            router = create_router(
                asst_db,
                coach_db_path=coach_db,
                journal_db_path=db_dir / "journal.db",
                hr_db_path=db_dir / "hr.db",
            )
            app.include_router(router, prefix="/api/assistant")

            _assert_pid_dead(orphan["cli_pid"])
            _assert_pid_dead(orphan["grandchild_pid"])
            assert (
                evaluate_group_state(orphan["pgid"], orphan["birth_id"], orphan["boot_id"])
                == GroupState.VERIFIED_GONE
            )
            assert not orphan["sock_path"].exists()
            assert not guard_path.exists()

            async def _verify():
                try:
                    async with httpx.AsyncClient(
                        transport=httpx.ASGITransport(app=app),
                        base_url="http://testserver",
                    ) as ac:
                        assert (await ac.get("/api/assistant/active")).json() == {}
                        rec = (await ac.get(f"/api/assistant/attempts/{aid}")).json()
                        assert rec == {
                            "attempt_id": aid,
                            "thread_id": tid,
                            "message_id": mid,
                            "status": "failed",
                            "coach_mutated": True,
                        }
                        detail = (await ac.get(f"/api/assistant/threads/{tid}")).json()
                        assert detail["status"] == "failed"
                        assert detail["coach_mutated"] is True
                        assert (
                            detail["messages"][1]["error_message"]
                            == "Server restarted while turn was in progress."
                        )
                finally:
                    await router.state_coordinator.shutdown()

            _run_async(_verify())
        finally:
            if orphan["sock_path"].exists():
                request_orphan_gate_shutdown(
                    orphan["sock_path"],
                    runner_pgid=orphan["pgid"],
                    runner_birth_id=orphan["birth_id"],
                    timeout_sec=2.0,
                )
