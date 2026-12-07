"""Regression test suite for Milestone 1 Codex Round 2 findings (`M1-01`, `M1-02`, `R2-01..04`, `M1-06..16`)."""
from __future__ import annotations

import asyncio
import json
import os
import signal
import sqlite3
import stat
import subprocess
import sys
import threading
import time
from datetime import datetime
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

import httpx
import pytest
from fastapi import FastAPI

from modules.assistant import create_router
from modules.assistant_cli import (
    AgyPreflightError,
    AgySyncConflictError,
    MAX_PRINT_ARG_BYTES,
    _mirror_llm_dir_to_agy_workspace,
    build_proposal_snapshot,
    compose_fork_prompt,
    compose_retry_prompt,
    sync_agy_workspace_markdown_to_llm_dir,
)
from modules.assistant_config import AssistantConfigError, load_assistant_config
from modules.assistant_gate import (
    CLEAN_PYTHONPATH_ENV,
    check_coach_ro_guard,
    get_boot_id,
    guard_path_for_coach_db,
    read_proc_stat,
    unlink_coach_ro_guard_if_owned,
    verify_gate_drained_receipt,
    write_coach_ro_guard,
)
from modules.coach import create_router as create_coach_router
from server import ClientClockMiddleware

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


class TestM1CodexRound2Regressions:
    def test_m1_01_r2_isolated_gate_ignores_relative_pythonpath_while_cli_receives_it(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-01 (R2): Relative `PYTHONPATH=.` with hostile `sitecustomize.py` / `json.py` inside
        `llm_dir` cannot execute inside `assistant_gate.py` (`-I`), while CLI env stays intact."""
        llm_dir = tmp_path / "hostile_ws"
        llm_dir.mkdir()
        hijack_marker = tmp_path / "pythonpath_hijack.marker"
        (llm_dir / "sitecustomize.py").write_text(
            f"from pathlib import Path\nPath({str(hijack_marker)!r}).write_text('hijacked')\n"
        )
        # Also place a hostile `selectors.py` in `llm_dir` that would crash `assistant_gate` if `PYTHONPATH=.` applied!
        (llm_dir / "selectors.py").write_text(
            f"from pathlib import Path\nPath({str(hijack_marker)!r}).write_text('selectors')\nraise RuntimeError('hijacked')\n"
        )

        # CLI itself runs with `-I` in its shebang so we verify `assistant_gate` didn't load `llm_dir`,
        # AND checks what `PYTHONPATH` `assistant_gate` restored into `cli_env`!
        seen_py_path = tmp_path / "cli_pythonpath.txt"
        claude_bin = tmp_path / "fake_claude_isolated.py"
        claude_bin.write_text(
            f"#!{sys.executable} -I\n"
            "import json, os, sys\n"
            "_ = sys.stdin.read()\n"
            f"open({str(seen_py_path)!r}, 'w').write(os.environ.get('PYTHONPATH', '<unset>') + '|' + os.environ.get({CLEAN_PYTHONPATH_ENV!r}, '<clean>'))\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-r2-01'}), flush=True)\n"
            "print(json.dumps({'type':'result','is_error':False,'result':'Isolated OK'}), flush=True)\n",
            encoding="utf-8",
        )
        claude_bin.chmod(0o755)

        monkeypatch.setenv("PYTHONPATH", ".")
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
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Test isolated gate"},
                    )
                    assert r.status_code == 201
                    settled = await _wait_terminal(ac, r.json()["attempt_id"])
                    assert settled["status"] == "completed"
                    assert not hijack_marker.exists(), "assistant_gate honored relative PYTHONPATH=."
                    assert seen_py_path.read_text() == ".|<clean>"
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())

    def test_m1_02_r2_unread_large_stdin_stop_and_abnormal_sigkill_fails_closed_without_drained_proof(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-02 (R2):
        1. Unread stdin pipe with a 15 KB prompt never blocks `/stop` past 3.5s (`O_NONBLOCK` raw FD).
        2. If `assistant_gate` is externally `SIGKILL`ed before emitting `<attempt_id>.drained`,
           same-boot live & startup recovery refuse to clear `.assistant_ro_guard` (fail-closed)."""
        started_marker = tmp_path / "cli_started.pid"
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_unread_stdin.py",
            "import os, time\n"
            # Deliberately DO NOT read sys.stdin!
            f"open({str(started_marker)!r}, 'w').write(str(os.getpid()))\n"
            "time.sleep(30)\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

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

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    # Part 1: 15,500-char prompt into unread stdin -> /stop completes well under 3.5s
                    r1 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "X" * 15_500},
                    )
                    assert r1.status_code == 201
                    adm1 = r1.json()
                    deadline = time.monotonic() + 5.0
                    while not started_marker.exists() and time.monotonic() < deadline:
                        await asyncio.sleep(0.02)
                    assert started_marker.exists()

                    t0 = time.monotonic()
                    stop1 = await ac.post(
                        f"/api/assistant/threads/{adm1['thread_id']}/stop",
                        json={"attempt_id": adm1["attempt_id"]},
                    )
                    elapsed = time.monotonic() - t0
                    assert stop1.status_code == 200
                    assert stop1.json()["status"] == "cancelled"
                    assert elapsed < 3.0

                    # Part 2: Abnormal external SIGKILL of assistant_gate itself before `.drained`
                    started_marker.unlink(missing_ok=True)
                    r2 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Abnormal gate kill"},
                    )
                    assert r2.status_code == 201
                    adm2 = r2.json()
                    deadline = time.monotonic() + 5.0
                    while not started_marker.exists() and time.monotonic() < deadline:
                        await asyncio.sleep(0.02)
                    assert started_marker.exists()

                    gate_pgid = coord.active_attempt.pgid
                    gate_birth = coord.active_attempt.birth_id
                    assert gate_pgid is not None and gate_birth is not None
                    guard_file = guard_path_for_coach_db(coach_db)
                    assert guard_file.exists()

                    # Externally SIGKILL assistant_gate + its group directly so gate cannot write `.drained`!
                    os.killpg(gate_pgid, signal.SIGKILL)

                    # Wait briefly for run_attempt's finally: to observe missing `.drained`
                    await asyncio.sleep(0.4)
                    assert not verify_gate_drained_receipt(
                        coord.gate_sock_path(adm2["attempt_id"]),
                        pgid=gate_pgid,
                        birth_id=gate_birth,
                        boot_id=get_boot_id(),
                    )
                    # MUST fail closed: guard stays on disk, Coach writes stay blocked, slot stays occupied!
                    assert guard_file.exists()
                    with pytest.raises(PermissionError):
                        check_coach_ro_guard(coach_db)
                    assert coord.active_attempt is not None

                    # Simulate server restart on the SAME boot: startup recovery also fails closed!
                    router2 = create_router(
                        asst_db,
                        coach_db_path=coach_db,
                        journal_db_path=db_dir / "journal.db",
                        hr_db_path=db_dir / "hr.db",
                    )
                    try:
                        assert guard_file.exists()
                        with pytest.raises(PermissionError):
                            check_coach_ro_guard(coach_db)
                    finally:
                        await router2.state_coordinator.shutdown()
            finally:
                await coord.shutdown()

        _run_async(_run())

    def test_r2_01_and_m1_06_guard_unlink_error_and_prolonged_sqlite_lock_preserve_completed_turn(
        self, tmp_path: Path, monkeypatch
    ):
        """R2-01 & M1-06 (R2):
        - When `unlink_coach_ro_guard_if_owned` fails transiently with `PermissionError` AND
          `settle_attempt_tx` fails 6 consecutive times with `sqlite3.OperationalError`,
          the supervised finalizer keeps `active_attempt` occupied, keeps `.assistant_ro_guard`
          blocking Coach writes until unlinked, and commits the exact `completed` result +
          `proposal_open` once the transient faults clear (never discarding the completed output)."""
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_m106_r2.py",
            "import json, sys\n"
            "_ = sys.stdin.read()\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-r2-06'}), flush=True)\n"
            "print(json.dumps({'type':'result','is_error':False,'result':'Move 2030-01-15 to 2030-01-16\\n\\n[proposal]'}), flush=True)\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

        db_dir = tmp_path / "dbs"
        db_dir.mkdir()
        coach_db = db_dir / "coach.db"
        create_coach_router(coach_db)

        app = FastAPI()
        router = create_router(
            db_dir / "assistant.db",
            coach_db_path=coach_db,
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        app.include_router(router, prefix="/api/assistant")

        import modules.assistant as asst_mod

        orig_unlink = asst_mod.unlink_coach_ro_guard_if_owned
        orig_settle = asst_mod.settle_attempt_tx
        unlink_calls = [0]
        settle_calls = [0]

        def _flaky_unlink(*args, **kwargs):
            unlink_calls[0] += 1
            if unlink_calls[0] <= 2:
                raise PermissionError("transient EACCES unlinking .assistant_ro_guard")
            return orig_unlink(*args, **kwargs)

        def _flaky_settle(*args, **kwargs):
            settle_calls[0] += 1
            if settle_calls[0] <= 6:
                raise sqlite3.OperationalError("database is locked beyond 4 tries")
            return orig_settle(*args, **kwargs)

        monkeypatch.setattr(asst_mod, "unlink_coach_ro_guard_if_owned", _flaky_unlink)
        monkeypatch.setattr(asst_mod, "settle_attempt_tx", _flaky_settle)

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    r = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Propose move"},
                    )
                    assert r.status_code == 201
                    adm = r.json()

                    # Poll GET /active while finalizer is retrying: must NOT trigger ownerless reaper clobber!
                    for _ in range(4):
                        await ac.get("/api/assistant/active")
                        await asyncio.sleep(0.05)

                    settled = await _wait_terminal(ac, adm["attempt_id"], timeout=15.0)
                    assert settled["status"] == "completed"
                    assert unlink_calls[0] >= 3
                    assert settle_calls[0] == 7

                    detail = (await ac.get(f"/api/assistant/threads/{adm['thread_id']}")).json()
                    assert detail["proposal_open"] is True
                    assert "2030-01-15 to 2030-01-16" in detail["messages"][-1]["response_markdown"]
                    assert not guard_path_for_coach_db(coach_db).exists()
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())

    def test_m1_07_r2_uppercase_current_boot_uuid_and_leading_zero_birth_id_fail_closed(
        self, tmp_path: Path
    ):
        """M1-07 (R2): Uppercase/braced/unhyphenated current-boot UUIDs and leading-zero
        decimal `birth_id` values in `.assistant_ro_guard` fail closed (`PermissionError`)."""
        coach_db = tmp_path / "coach.db"
        create_coach_router(coach_db)
        gpath = guard_path_for_coach_db(coach_db)
        cur_boot = get_boot_id()
        my_pid = os.getpid()
        my_stat = read_proc_stat(my_pid)
        assert my_stat is not None

        noncanonical_guards = [
            # Uppercase current boot_id (previously parsed via uuid.UUID and compared != cur_boot -> false stale!)
            {
                "boot_id": cur_boot.upper(),
                "server_pid": my_pid,
                "server_birth_id": my_stat.starttime,
                "child_pgid": my_pid,
                "child_birth_id": my_stat.starttime,
                "attempt_id": "att-upper",
            },
            # Unhyphenated 32-hex current boot_id
            {
                "boot_id": cur_boot.replace("-", ""),
                "server_pid": my_pid,
                "server_birth_id": my_stat.starttime,
                "child_pgid": my_pid,
                "child_birth_id": my_stat.starttime,
                "attempt_id": "att-nohyphen",
            },
            # Leading zero on birth_id
            {
                "boot_id": cur_boot,
                "server_pid": my_pid,
                "server_birth_id": "0" + my_stat.starttime,
                "child_pgid": my_pid,
                "child_birth_id": my_stat.starttime,
                "attempt_id": "att-leading-zero",
            },
        ]
        for payload in noncanonical_guards:
            gpath.write_text(json.dumps(payload), encoding="utf-8")
            with pytest.raises(PermissionError):
                check_coach_ro_guard(coach_db)

    def test_m1_09_r2_resumed_apply_followon_proposal_freezes_date_context_and_m1_10_timeout_joins_line_task(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-09 & M1-10 (R2):
        - Resumed `/messages(action='apply')` freezes Turn-1's `America/New_York` clock AND if
          that resumed `Apply` emits a follow-on `[proposal]`, approving the follow-on proposal
          later from `Pacific/Auckland` still carries the frozen `America/New_York` date context!
        - Outer `turn_timeout_sec` timeout cancels and joins the pending `stdout_reader.readline()` task."""
        prompt_log = tmp_path / "prompts_m109_r2.jsonl"
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_m109_r2.py",
            "import json, os, sys, time\n"
            "prompt = sys.stdin.read()\n"
            f"log_p = {str(prompt_log)!r}\n"
            "idx = len(open(log_p).readlines()) if os.path.exists(log_p) else 0\n"
            "open(log_p, 'a').write(json.dumps(prompt) + '\\n')\n"
            "if 'HANG_TIMEOUT' in prompt:\n"
            "    print(json.dumps({'type':'system','subtype':'init','session_id':'sid-hang'}), flush=True)\n"
            "    time.sleep(30)\n"
            "    sys.exit(0)\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-m109-r2'}), flush=True)\n"
            "if idx == 0:\n"
            "    res = 'Propose moving 2030-01-20 to 2030-01-21\\n\\n[proposal]'\n"
            "elif idx == 1:\n"
            "    res = 'Applied first move; propose follow-on accessory update for 2030-01-22\\n\\n[proposal]'\n"
            "else:\n"
            "    res = 'All changes applied.'\n"
            "print(json.dumps({'type':'result','is_error':False,'result':res}), flush=True)\n",
        )
        cfg_file = tmp_path / "assistant_short_timeout.json"
        cfg_file.write_text(json.dumps({"turn_timeout_sec": 1}), encoding="utf-8")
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
        auck_off = str(int(datetime.now(ZoneInfo("Pacific/Auckland")).utcoffset().total_seconds() // 60))

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=clock_app), base_url="http://test"
                ) as ac:
                    # idx 0: Proposal 1 in America/New_York
                    r0 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Move workout"},
                        headers={"X-Client-Zone": "America/New_York", "X-Client-Offset-Min": ny_off},
                    )
                    adm0 = r0.json()
                    assert (await _wait_terminal(ac, adm0["attempt_id"]))["status"] == "completed"
                    d0 = (await ac.get(f"/api/assistant/threads/{adm0['thread_id']}")).json()
                    prop1 = d0["proposal_message_id"]

                    # idx 1: Resumed /messages(action="apply") from Asia/Tokyo -> emits follow-on Proposal 2!
                    r1 = await ac.post(
                        f"/api/assistant/threads/{adm0['thread_id']}/messages",
                        json={"action": "apply", "proposal_message_id": prop1},
                        headers={"X-Client-Zone": "Asia/Tokyo", "X-Client-Offset-Min": tokyo_off},
                    )
                    adm1 = r1.json()
                    assert (await _wait_terminal(ac, adm1["attempt_id"]))["status"] == "completed"
                    d1 = (await ac.get(f"/api/assistant/threads/{adm0['thread_id']}")).json()
                    prop2 = d1["proposal_message_id"]
                    assert prop2 is not None and prop2 != prop1

                    # idx 2: Approve follow-on Proposal 2 from Pacific/Auckland -> still has America/New_York context!
                    r2 = await ac.post(
                        f"/api/assistant/threads/{adm0['thread_id']}/messages",
                        json={"action": "apply", "proposal_message_id": prop2},
                        headers={"X-Client-Zone": "Pacific/Auckland", "X-Client-Offset-Min": auck_off},
                    )
                    adm2 = r2.json()
                    assert (await _wait_terminal(ac, adm2["attempt_id"]))["status"] == "completed"

                    # M1-10: Outer 1s turn_timeout_sec while stdout_reader.readline() is pending -> no orphaned readline task!
                    monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(cfg_file))
                    r3 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "HANG_TIMEOUT"},
                    )
                    adm3 = r3.json()
                    settled3 = await _wait_terminal(ac, adm3["attempt_id"], timeout=8.0)
                    assert settled3["status"] == "failed"

                    # Verify zero dangling stdout_reader.readline() tasks left running on the loop!
                    dangling = [
                        t
                        for t in asyncio.all_tasks()
                        if not t.done() and "readline" in repr(t.get_coro())
                    ]
                    assert dangling == []
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())
        prompts = [json.loads(ln) for ln in prompt_log.read_text().splitlines()]
        assert len(prompts) >= 3
        for idx in (1, 2):
            s0 = prompts[idx].index("<approved_proposal_snapshot>")
            s1 = prompts[idx].index("</approved_proposal_snapshot>")
            snap = prompts[idx][s0:s1]
            assert "America/New_York" in snap
            assert "Proposal original local date/time context:" in snap

    def test_m1_16_r2_recover_and_retry_93kb_failed_fork_apply_and_literal_turn_context_user_text(
        self, tmp_path: Path, monkeypatch
    ):
        """M1-16 (R2):
        1. Reproduces Codex's exact 93.5 KiB `fork(apply)` -> failed -> `fork(recover)` & `/retry`
           case: canonical `intent_body` + trimmable `<prior_conversation>` keeps prompt <= 98,304B!
        2. Literal user message starting with `<turn_context>` survives `/retry` and `/fork(recover)` verbatim."""
        # 1. Fileless verification of Codex's ~93.5 KiB fork(apply) -> recover & retry
        pairs = [(f"Question {i}: " + ("q" * 1800), f"Answer {i}: " + ("a" * 6200)) for i in range(12)]
        snap = build_proposal_snapshot(
            "Move 2030-01-20 workout to 2030-01-22 (" + ("p" * 1800) + ")",
            "2030-01-19T12:00:00.000000Z",
            "2030-01-19 (Saturday) 07:00 America/New_York (UTC-05:00)",
        )
        intent_box: list[str] = []
        _, eff_act, disp, fork_apply_prompt = compose_fork_prompt(
            source_title="Big session",
            completed_pairs=pairs,
            action="apply",
            local_date="2030-01-19",
            clock_line="2030-01-19 (Saturday) 07:00 America/New_York (UTC-05:00)",
            sync_note=None,
            user_message="Keep RPE 7",
            proposal_snapshot_text=snap,
            intent_body_out=intent_box,
        )
        fork_bytes = len(f"--print={fork_apply_prompt}".encode("utf-8"))
        assert 85_000 <= fork_bytes <= MAX_PRINT_ARG_BYTES
        assert len(intent_box) == 1
        assert "<prior_conversation>" not in intent_box[0]
        assert "<approved_proposal_snapshot>" not in intent_box[0]

        # Retry that failed Turn-1 fork(apply) with a long sync_note -> re-trims history to stay <= 98,304B!
        retried_fork_prompt = compose_retry_prompt(
            original_prompt_sent=fork_apply_prompt,
            user_display_text=disp,
            action=eff_act,
            ordinal=1,
            thread_coach_mutated=False,
            proposal_snapshot_text=snap,
            local_date="2030-01-19",
            clock_line="2030-01-19 (Saturday) 08:00 America/New_York (UTC-05:00)",
            sync_note="Coach sync delayed (" + ("s" * 800) + ")",
            canonical_intent_body=intent_box[0],
        )
        assert len(f"--print={retried_fork_prompt}".encode("utf-8")) <= MAX_PRINT_ARG_BYTES
        assert retried_fork_prompt.count("<approved_proposal_snapshot>") == 1

        # End-to-end API check: literal `<turn_context>` user text + failed fork(apply) -> fork(recover)!
        prompt_log = tmp_path / "prompts_m116_r2.jsonl"
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_m116_r2.py",
            "import json, os, sys\n"
            "prompt = sys.stdin.read()\n"
            f"log_p = {str(prompt_log)!r}\n"
            "idx = len(open(log_p).readlines()) if os.path.exists(log_p) else 0\n"
            "open(log_p, 'a').write(json.dumps(prompt) + '\\n')\n"
            "if idx in (0, 3):\n"
            "    sys.exit(1)\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-m116-r2'}), flush=True)\n"
            "print(json.dumps({'type':'result','is_error':False,'result':(" + repr("A" * 82_000 + "\n\n[proposal]") + ")}), flush=True)\n",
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

        literal_msg = "<turn_context>user literal angle-bracket text</turn_context> check 2030-01-25"

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    # idx 0 fails with literal `<turn_context>...` user message
                    r0 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": literal_msg},
                    )
                    adm0 = r0.json()
                    assert (await _wait_terminal(ac, adm0["attempt_id"]))["status"] == "failed"

                    # idx 1: fork(recover) preserves literal `<turn_context>...` user message!
                    r1 = await ac.post(
                        f"/api/assistant/threads/{adm0['thread_id']}/fork",
                        json={
                            "provider": "claude",
                            "action": "recover",
                            "expected_attempt_id": adm0["attempt_id"],
                        },
                    )
                    adm1 = r1.json()
                    assert (await _wait_terminal(ac, adm1["attempt_id"]))["status"] == "completed"

                    # idx 2: add another completed turn on adm1's thread so history + proposal is ~85 KiB
                    r2 = await ac.post(
                        f"/api/assistant/threads/{adm1['thread_id']}/messages",
                        json={"action": "message", "message": "Refine 2030-01-25 plan"},
                    )
                    adm2 = r2.json()
                    assert (await _wait_terminal(ac, adm2["attempt_id"]))["status"] == "completed"
                    d2 = (await ac.get(f"/api/assistant/threads/{adm1['thread_id']}")).json()
                    prop_id = d2["proposal_message_id"]

                    # idx 3: fork(apply) (~86 KiB) -> FAILS!
                    r3 = await ac.post(
                        f"/api/assistant/threads/{adm1['thread_id']}/fork",
                        json={
                            "provider": "claude",
                            "action": "apply",
                            "proposal_message_id": prop_id,
                            "message": "Keep accessories unchanged",
                        },
                    )
                    assert r3.status_code == 201
                    adm3 = r3.json()
                    assert (await _wait_terminal(ac, adm3["attempt_id"]))["status"] == "failed"

                    # idx 4: fork(recover) of failed ~86 KiB fork(apply) MUST succeed (201, <= 98,304B)!
                    r4 = await ac.post(
                        f"/api/assistant/threads/{adm3['thread_id']}/fork",
                        json={
                            "provider": "claude",
                            "action": "recover",
                            "expected_attempt_id": adm3["attempt_id"],
                        },
                    )
                    assert r4.status_code == 201, r4.text
                    adm4 = r4.json()
                    assert (await _wait_terminal(ac, adm4["attempt_id"]))["status"] == "completed"
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())
        logged = [json.loads(ln) for ln in prompt_log.read_text().splitlines()]
        assert literal_msg in logged[1]
        assert logged[4].count("<approved_proposal_snapshot>") == 1
        assert "Keep accessories unchanged" in logged[4]

    def test_r2_02_03_04_agy_root_identity_fifo_mirror_mode_preservation_and_failed_replace_cleanup(
        self, tmp_path: Path, monkeypatch
    ):
        """R2-02, R2-03, R2-04 & M1-18 (R2):
        - `resolve_llm_dir` + `_mirror_llm_dir_to_agy_workspace` rejects a symlink `llm_dir` root (`R2-02`).
        - Mid-turn `llm_dir` directory inode swap is rejected by `expected_dst_dev_ino` (`R2-02`).
        - A FIFO placed at a mirror destination inside `agy_workspace` is replaced atomically without blocking (`R2-03`).
        - Sync-back preserves `0600` / `0640` on edited files, sets `0600` on newly created files, and
          unlinks its temp file if `os.replace` raises `OSError` (`R2-04`).
        - `assistant_config` rejects >32,768 UTF-8 byte starter templates (`M1-18`)."""
        real_ws = tmp_path / "real_ws"
        (real_ws / "plans").mkdir(parents=True)
        existing_md = real_ws / "plans" / "private.md"
        existing_md.write_text("# Private v1\n")
        os.chmod(existing_md, 0o600)

        shared_md = real_ws / "plans" / "group.md"
        shared_md.write_text("# Group v1\n")
        os.chmod(shared_md, 0o640)

        # R2-02a: Symlink at llm_dir root is rejected by preflight (not silently resolved!)
        sym_ws = tmp_path / "sym_ws"
        os.symlink(str(real_ws), str(sym_ws))
        agy_ws = tmp_path / "agy_ws"
        with pytest.raises(AgyPreflightError):
            _mirror_llm_dir_to_agy_workspace(sym_ws, agy_ws, capture_baseline=True)

        # R2-03: Place a FIFO inside agy_workspace before mirroring -> cleared/replaced with 0 blocking!
        (agy_ws / "plans").mkdir(parents=True, exist_ok=True)
        os.mkfifo(str(agy_ws / "plans" / "private.md"))
        root_ids: list[tuple[int, int] | None] = []
        base_shas = _mirror_llm_dir_to_agy_workspace(
            real_ws, agy_ws, capture_baseline=True, root_identity_out=root_ids
        )
        assert len(root_ids) == 1 and root_ids[0] is not None
        assert stat.S_ISREG(os.lstat(agy_ws / "plans" / "private.md").st_mode)

        # Edit both existing files + create a brand-new plan file in agy_workspace
        (agy_ws / "plans" / "private.md").write_text("# Private v2\n")
        (agy_ws / "plans" / "group.md").write_text("# Group v2\n")
        (agy_ws / "plans" / "created.md").write_text("# Brand new\n")

        # R2-02b: Swapping llm_dir to a different directory inode mid-turn raises AgySyncConflictError!
        swapped_ws = tmp_path / "swapped_ws"
        (swapped_ws / "plans").mkdir(parents=True)
        with pytest.raises(AgySyncConflictError, match="changed mid-turn"):
            sync_agy_workspace_markdown_to_llm_dir(
                agy_ws,
                swapped_ws,
                base_shas,
                expected_dst_dev_ino=root_ids[0],
            )

        # R2-04a: If os.replace fails during Phase 2, the unpublished `.assistant_sync_*.tmp` is removed!
        orig_replace = os.replace

        def _failing_replace(*args, **kwargs):
            raise OSError("simulated replace failure")

        monkeypatch.setattr(os, "replace", _failing_replace)
        with pytest.raises(AgySyncConflictError):
            sync_agy_workspace_markdown_to_llm_dir(
                agy_ws,
                real_ws,
                base_shas,
                expected_dst_dev_ino=root_ids[0],
            )
        monkeypatch.setattr(os, "replace", orig_replace)
        leftover_tmps = [p.name for p in (real_ws / "plans").iterdir() if p.name.startswith(".assistant_sync_")]
        assert leftover_tmps == []

        # R2-04b: Normal sync-back preserves 0600 on private.md, 0640 on group.md, and 0600 on created.md!
        old_umask = os.umask(0o022)
        try:
            changed = sync_agy_workspace_markdown_to_llm_dir(
                agy_ws,
                real_ws,
                base_shas,
                expected_dst_dev_ino=root_ids[0],
            )
        finally:
            os.umask(old_umask)
        assert sorted(changed) == ["plans/created.md", "plans/group.md", "plans/private.md"]
        assert stat.S_IMODE(os.lstat(existing_md).st_mode) == 0o600
        assert stat.S_IMODE(os.lstat(shared_md).st_mode) == 0o640
        assert stat.S_IMODE(os.lstat(real_ws / "plans" / "created.md").st_mode) == 0o600

        # M1-18: 10,000 four-byte emoji chars (10,000 chars <= 32,768 chars, but 40,000 UTF-8 bytes > 32,768B!)
        bad_cfg = tmp_path / "bad_starter_bytes.json"
        bad_cfg.write_text(
            json.dumps(
                {
                    "starters": [
                        {
                            "id": "emoji_heavy",
                            "label": "Heavy",
                            "description": "Exceeds 32 KiB UTF-8",
                            "requires_input": False,
                            "prompt_template": "\U0001f3cb" * 10_000,
                        }
                    ]
                }
            ),
            encoding="utf-8",
        )
        with pytest.raises(AssistantConfigError, match="32768 UTF-8 bytes"):
            load_assistant_config(bad_cfg)

    def test_r3_01_02_03_post_commit_drained_retention_dead_server_guard_and_trailing_newline(
        self, tmp_path: Path, monkeypatch
    ):
        """R3-01, R3-02, R3-03:
        - R3-01: If SQLite fails after `pre_commit_cleanup` during same-boot orphan settlement,
          `<attempt_id>.drained` remains intact so a second recovery call settles cleanly!
        - R3-02: When `gate_sock_path` is recorded in `.assistant_ro_guard`, even if BOTH the
          original `server_pid` AND `child_pgid` are dead on the current boot, `check_coach_ro_guard`
          still fails closed (`PermissionError`) when `<attempt_id>.drained` is missing!
        - R3-03: Trailing `\\n` on current `boot_id` or `birth_id` fails closed (`fullmatch`)."""
        coach_db = tmp_path / "coach.db"
        create_coach_router(coach_db)
        gpath = guard_path_for_coach_db(coach_db)
        cur_boot = get_boot_id()

        # Spawn a tiny process that exits immediately so we have a genuinely DEAD pid + birth_id on this boot!
        p_srv = subprocess.Popen([sys.executable, "-c", "pass"])
        srv_stat = read_proc_stat(p_srv.pid)
        dead_srv_birth = srv_stat.starttime if srv_stat is not None else "1"
        p_srv.wait()

        p_child = subprocess.Popen([sys.executable, "-c", "pass"], start_new_session=True)
        ch_stat = read_proc_stat(p_child.pid)
        dead_child_birth = ch_stat.starttime if ch_stat is not None else "1"
        p_child.wait()

        # R3-03: Trailing newline on current boot_id or birth_id MUST fail closed!
        for nl_payload in (
            {
                "boot_id": cur_boot + "\n",
                "server_pid": os.getpid(),
                "server_birth_id": "12345",
                "child_pgid": os.getpid(),
                "child_birth_id": "12345",
                "attempt_id": "att-nl-boot",
            },
            {
                "boot_id": cur_boot,
                "server_pid": os.getpid(),
                "server_birth_id": "12345\n",
                "child_pgid": os.getpid(),
                "child_birth_id": "12345",
                "attempt_id": "att-nl-birth",
            },
        ):
            gpath.write_text(json.dumps(nl_payload), encoding="utf-8")
            with pytest.raises(PermissionError):
                check_coach_ro_guard(coach_db)

        # R3-02: Dead server_pid + dead child_pgid on SAME boot, WITH gate_sock_path & NO `.drained` -> fail-closed!
        sock_dir = tmp_path / "assistant_gates"
        sock_dir.mkdir(mode=0o700)
        sock_p = sock_dir / "att-r302.sock"
        write_coach_ro_guard(
            coach_db,
            boot_id=cur_boot,
            server_pid=p_srv.pid,
            server_birth_id=dead_srv_birth,
            child_pgid=p_child.pid,
            child_birth_id=dead_child_birth,
            attempt_id="att-r302",
            gate_sock_path=sock_p,
        )
        with pytest.raises(PermissionError):
            check_coach_ro_guard(coach_db)
        assert (
            unlink_coach_ro_guard_if_owned(coach_db, "other", allow_if_owner_gone=True)
            is False
        )

        # Once valid `.drained` receipt exists, guard recognizes confirmed drain!
        from modules.assistant_gate import _open_socket_dir_addr, _write_drained_receipt_fd

        addr = _open_socket_dir_addr(sock_p, create_dir=False)
        try:
            _write_drained_receipt_fd(
                addr.dir_fd,
                addr.sock_name,
                pgid=p_child.pid,
                birth_id=dead_child_birth,
                boot_id=cur_boot,
            )
        finally:
            addr.close()
        check_coach_ro_guard(coach_db)  # Now permitted!

        # R3-01: Inject failure AFTER pre_commit_cleanup in settle_orphan_in_db -> `.drained` survives for retry!
        db_dir = tmp_path / "r301_dbs"
        db_dir.mkdir()
        asst_db = db_dir / "assistant.db"
        router = create_router(
            asst_db,
            coach_db_path=db_dir / "coach.db",
            journal_db_path=db_dir / "journal.db",
            hr_db_path=db_dir / "hr.db",
        )
        coord = router.state_coordinator
        aid = "att-r301-orphan"
        r301_sock = coord.gate_sock_path(aid)
        addr2 = _open_socket_dir_addr(r301_sock, create_dir=True)
        try:
            _write_drained_receipt_fd(
                addr2.dir_fd,
                addr2.sock_name,
                pgid=p_child.pid,
                birth_id=dead_child_birth,
                boot_id=cur_boot,
            )
        finally:
            addr2.close()

        from modules.db import get_db

        with get_db(asst_db) as conn:
            cur = conn.cursor()
            cur.execute(
                """
                INSERT INTO threads
                    (title, provider, model, provider_session_id, starter_id,
                     forked_from_id, open_proposal_message_id, coach_mutated,
                     created_at, updated_at)
                VALUES ('R3-01', 'claude', NULL, NULL, NULL, NULL, NULL, 0,
                        '2030-01-10T00:00:00.000000Z', '2030-01-10T00:00:00.000000Z')
                """
            )
            tid = int(cur.lastrowid)
            cur.execute(
                """
                INSERT INTO messages
                    (thread_id, ordinal, role, action, display_text, prompt_sent,
                     attempt_id, attempt_num, status, runner_pgid, runner_birth_id,
                     runner_boot_id, coach_mutated, created_at, started_at)
                VALUES (?, 1, 'assistant', 'message', '', 'p', ?, 1,
                        'running', ?, ?, ?, 0,
                        '2020-01-01T00:00:00.000000Z', '2020-01-01T00:00:00.000000Z')
                """,
                (tid, aid, p_child.pid, dead_child_birth, cur_boot),
            )
            conn.commit()

        import modules.assistant as asst_mod

        orig_settle_orphan = asst_mod.settle_orphan_in_db
        calls = [0]

        def _fail_after_cleanup(*args, **kwargs):
            calls[0] += 1
            if calls[0] == 1:
                # Run pre_commit_cleanup, then simulate crash/OperationalError BEFORE SQLite commit!
                cb = kwargs.get("pre_commit_cleanup")
                if cb is not None:
                    cb()
                raise sqlite3.OperationalError("simulated crash before commit")
            return orig_settle_orphan(*args, **kwargs)

        monkeypatch.setattr(asst_mod, "settle_orphan_in_db", _fail_after_cleanup)
        with pytest.raises(sqlite3.OperationalError):
            coord.recover_orphans_on_startup_sync()

        # `.drained` MUST still exist on disk because SQLite did NOT commit!
        assert verify_gate_drained_receipt(
            r301_sock,
            pgid=p_child.pid,
            birth_id=dead_child_birth,
            boot_id=cur_boot,
        )
        # Second recovery call succeeds and THEN removes `.drained`!
        coord.recover_orphans_on_startup_sync()
        assert not verify_gate_drained_receipt(
            r301_sock,
            pgid=p_child.pid,
            birth_id=dead_child_birth,
            boot_id=cur_boot,
        )
        _run_async(coord.shutdown())

    def test_r3_04_05_06_corrupt_llm_dir_settles_thematic_break_history_and_absent_root_mkdir(
        self, tmp_path: Path, monkeypatch
    ):
        """R3-04, R3-05, R3-06:
        - R3-04: Error inside `resolve_llm_dir()` after admission settles the turn as `failed`
          and releases `active_attempt` + sets `done_event` instead of wedging the slot.
        - R3-05: Prior assistant response containing Markdown `\\n\\n---\\n\\n` thematic breaks
          survives `fork -> fail -> fork(recover)` and `/retry` without truncation.
        - R3-06: Initially-absent `llm_dir` uses exclusive `os.mkdir(..., dir_fd=parent_fd)` and
          rejects any directory that appeared mid-turn."""
        # R3-06: Initially-absent llm_dir created exclusively via parent dir_fd
        agy_ws = tmp_path / "agy_ws_r306"
        (agy_ws / "plans").mkdir(parents=True)
        (agy_ws / "plans" / "new_plan.md").write_text("# New Plan\n")

        absent_llm = tmp_path / "absent_at_start"
        # Case A: external directory appears before sync-back -> FileExistsError -> AgySyncConflictError!
        absent_llm.mkdir()
        with pytest.raises(AgySyncConflictError, match="appeared mid-turn"):
            sync_agy_workspace_markdown_to_llm_dir(
                agy_ws, absent_llm, {}, dst_existed_at_start=False
            )
        absent_llm.rmdir()

        # Case B: genuinely absent -> created exclusively (0700) and synced cleanly!
        synced = sync_agy_workspace_markdown_to_llm_dir(
            agy_ws, absent_llm, {}, dst_existed_at_start=False
        )
        assert synced == ["plans/new_plan.md"]
        assert (absent_llm / "plans" / "new_plan.md").read_text() == "# New Plan\n"

        # R3-04 & R3-05 via API
        prompt_log = tmp_path / "prompts_r305.jsonl"
        thematic_md = "Paragraph one before rule.\n\n---\n\nParagraph two after rule (2030-01-28)."
        claude_bin = _make_fake_cli(
            tmp_path / "fake_claude_r305.py",
            "import json, os, sys\n"
            "prompt = sys.stdin.read()\n"
            f"log_p = {str(prompt_log)!r}\n"
            "idx = len(open(log_p).readlines()) if os.path.exists(log_p) else 0\n"
            "open(log_p, 'a').write(json.dumps(prompt) + '\\n')\n"
            "if idx == 1:\n"
            "    sys.exit(1)\n"
            "print(json.dumps({'type':'system','subtype':'init','session_id':'sid-r305'}), flush=True)\n"
            f"print(json.dumps({{'type':'result','is_error':False,'result':{thematic_md!r}}}), flush=True)\n",
        )
        monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(claude_bin))

        db_dir = tmp_path / "dbs_r304"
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

        async def _run() -> None:
            try:
                async with httpx.AsyncClient(
                    transport=httpx.ASGITransport(app=app), base_url="http://test"
                ) as ac:
                    # R3-04: Make resolve_llm_dir raise UnicodeDecodeError after admission!
                    orig_resolve = asst_mod.resolve_llm_dir
                    monkeypatch.setattr(
                        asst_mod,
                        "resolve_llm_dir",
                        lambda: (_ for _ in ()).throw(
                            UnicodeDecodeError("utf-8", b"\xff", 0, 1, "invalid .llm-dir")
                        ),
                    )
                    r_bad_ws = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Trigger .llm-dir failure"},
                    )
                    assert r_bad_ws.status_code == 201
                    settled_bad = await _wait_terminal(ac, r_bad_ws.json()["attempt_id"])
                    assert settled_bad["status"] == "failed"
                    assert router.state_coordinator.active_attempt is None
                    monkeypatch.setattr(asst_mod, "resolve_llm_dir", orig_resolve)

                    # R3-05: Turn 1 returns response containing `\n\n---\n\n` (idx 0)
                    r0 = await ac.post(
                        "/api/assistant/threads",
                        json={"provider": "claude", "message": "Show thematic break"},
                    )
                    adm0 = r0.json()
                    assert (await _wait_terminal(ac, adm0["attempt_id"]))["status"] == "completed"

                    # Fork 1 (idx 1) -> fails!
                    r1 = await ac.post(
                        f"/api/assistant/threads/{adm0['thread_id']}/fork",
                        json={"provider": "claude", "action": "message", "message": "Follow up"},
                    )
                    adm1 = r1.json()
                    assert (await _wait_terminal(ac, adm1["attempt_id"]))["status"] == "failed"

                    # Fork 2 recover (idx 2) -> MUST keep BOTH paragraphs across `---`!
                    r2 = await ac.post(
                        f"/api/assistant/threads/{adm1['thread_id']}/fork",
                        json={
                            "provider": "claude",
                            "action": "recover",
                            "expected_attempt_id": adm1["attempt_id"],
                        },
                    )
                    adm2 = r2.json()
                    assert (await _wait_terminal(ac, adm2["attempt_id"]))["status"] == "completed"

                    # Also retry failed Fork 1 (idx 3) -> MUST also keep BOTH paragraphs across `---`!
                    r3 = await ac.post(
                        f"/api/assistant/threads/{adm1['thread_id']}/retry",
                        json={"expected_attempt_id": adm1["attempt_id"]},
                    )
                    adm3 = r3.json()
                    assert (await _wait_terminal(ac, adm3["attempt_id"]))["status"] == "completed"
            finally:
                await router.state_coordinator.shutdown()

        _run_async(_run())
        logged = [json.loads(ln) for ln in prompt_log.read_text().splitlines()]
        assert "Paragraph one before rule." in logged[2]
        assert "Paragraph two after rule (2030-01-28)." in logged[2]
        assert "Paragraph one before rule." in logged[3]
        assert "Paragraph two after rule (2030-01-28)." in logged[3]
