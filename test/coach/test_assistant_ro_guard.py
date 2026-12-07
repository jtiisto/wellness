"""Tests for Coach `.assistant_ro_guard` enforcement and `assistant_gate` lifecycle.

Covers:
1. `DatabaseManager` & `SQLiteConnection` read-only guard enforcement across live
   server PID, exited server PID with live child process group (including exited
   group leader with surviving non-leader group member), corrupt/malformed/symlink
   guard files (`O_NOFOLLOW`), cross-reboot stale `boot_id`, and `VERIFIED_GONE`
   owners (including PID/PGID reuse simulation via mismatched `starttime`).
2. Real `coach_mcp` write tools failing closed under `.assistant_ro_guard` while
   read tools succeed, and write tools (including `remove_exercise` and
   `remove_block(force=True)` log-orphaning) succeeding immediately once
   `unlink_coach_ro_guard_if_owned` clears the guard.
3. `python -m src.modules.assistant_gate` real subprocess lifecycle inside a deep
   directory path (`> 140` chars to exercise `/proc/self/fd/<dir_fd>/<name>`
   `AF_UNIX` socket binding): `gate_ready` handshake, pre-release close without
   spawning CLI, post-release immediate `cli_exit` + `status_r` EOF while a
   reparented grandchild holds `stdout` open, and post-crash orphan shutdown over
   `<attempt_id>.sock` (`SO_PEERCRED` + `starttime` verification and `SIGTERM` ->
   `SIGKILL` escalation via `os.pidfd_open` + `signal.pidfd_send_signal`).
"""
from __future__ import annotations

import json
import os
import select
import signal
import sqlite3
import stat
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

import pytest

from coach_mcp.config import MCPConfig
from coach_mcp.database import DatabaseManager, SQLiteConnection
from coach_mcp.server import create_mcp_server
from mcp_tools import extract_tools
from modules.assistant_gate import (
    CLEAN_PYTHONPATH_ENV,
    PR_SET_CHILD_SUBREAPER,
    SIGTERM_ESCALATE_SEC,
    UNSET_PYTHONPATH_SENTINEL,
    GroupState,
    _build_clean_cli_env,
    _safe_write_status,
    check_coach_ro_guard,
    evaluate_group_state,
    get_boot_id,
    guard_path_for_coach_db,
    pidfd_signal_members,
    read_proc_stat,
    request_orphan_gate_shutdown,
    run_gate_main,
    unlink_coach_ro_guard_if_owned,
    write_coach_ro_guard,
)
from modules.coach import init_database as init_coach_database
from modules.db import DbAccessor

REPO_ROOT = Path(__file__).resolve().parents[2]


# ==================== Synthetic Fixtures & Process Helpers ====================


@pytest.fixture
def coach_db(tmp_path: Path) -> Path:
    """Initialize an isolated synthetic `coach.db` via the shared migrations."""
    db_path = tmp_path / "coach_ro_guard_test.db"
    init_coach_database(DbAccessor(db_path))
    return db_path


def _synthetic_plan(day_name: str = "Synthetic Upper Strength") -> dict[str, Any]:
    return {
        "day_name": day_name,
        "location": "Home",
        "phase": "Foundation",
        "blocks": [
            {
                "block_type": "warmup",
                "title": "Warmup",
                "exercises": [
                    {
                        "id": "warmup_0",
                        "name": "Mobility Prep",
                        "type": "checklist",
                        "items": ["Cat-Cow x10", "Bird-Dog x5/side"],
                    }
                ],
            },
            {
                "block_type": "strength",
                "title": "Main Lifts",
                "rest_guidance": "Rest 2 min",
                "exercises": [
                    {
                        "id": "ex_1",
                        "name": "KB Goblet Squat",
                        "type": "strength",
                        "target_sets": 3,
                        "target_reps": "10",
                    }
                ],
            },
        ],
    }


def _current_pid_and_birth() -> tuple[int, str]:
    pid = os.getpid()
    st = read_proc_stat(pid)
    assert st is not None
    return pid, st.starttime


def _spawn_exited_pid() -> tuple[int, str]:
    """Spawn and reap a short-lived process to obtain a guaranteed-dead `(pid, starttime)`."""
    proc = subprocess.Popen(
        [
            sys.executable,
            "-c",
            (
                "from pathlib import Path; "
                "raw = Path('/proc/self/stat').read_text(); "
                "rest = raw[raw.rfind(')') + 2:].split(); "
                "print(rest[19], flush=True)"
            ),
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    out, err = proc.communicate(timeout=5.0)
    assert proc.returncode == 0, err
    return proc.pid, out.strip()


def _safe_pidfd_kill(pid: int, expected_starttime: str | None = None) -> None:
    """Best-effort `pidfd`-validated `SIGKILL` cleanup so tests never leak processes."""
    if pid <= 0:
        return
    try:
        pidfd = os.pidfd_open(pid, 0)
    except OSError:
        return
    try:
        st = read_proc_stat(pid)
        if st is None:
            return
        if expected_starttime is not None and st.starttime != expected_starttime:
            return
        try:
            signal.pidfd_send_signal(pidfd, signal.SIGKILL)
        except OSError:
            pass
    finally:
        try:
            os.close(pidfd)
        except OSError:
            pass


def _read_fd_line(fd: int, timeout_sec: float = 5.0) -> bytes:
    """Read one newline-terminated line (or EOF) from a raw pipe fd with a timeout."""
    buf = b""
    deadline = time.monotonic() + timeout_sec
    while not buf.endswith(b"\n"):
        rem = deadline - time.monotonic()
        if rem <= 0:
            raise TimeoutError(f"Timed out reading line from fd {fd}; partial={buf!r}")
        ready, _, _ = select.select([fd], [], [], rem)
        if not ready:
            raise TimeoutError(f"Timed out waiting on fd {fd}; partial={buf!r}")
        chunk = os.read(fd, 256)
        if not chunk:
            break
        buf += chunk
    return buf


def _wait_until(predicate, timeout_sec: float = 2.0, interval_sec: float = 0.005) -> bool:
    deadline = time.monotonic() + timeout_sec
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(interval_sec)
    return bool(predicate())


# ==================== 1. DatabaseManager & SQLiteConnection Guard ====================


@pytest.mark.unit
class TestDatabaseManagerRoGuard:
    """Direct `DatabaseManager` and `SQLiteConnection` `.assistant_ro_guard` enforcement."""

    def test_live_server_pid_blocks_all_write_paths_while_reads_succeed(
        self, coach_db: Path
    ):
        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))
        # Seed one baseline row before guarding so read queries have concrete data.
        inserted = db_manager.execute_write(
            "INSERT INTO workout_sessions (date, day_name, last_modified, modified_by) "
            "VALUES (?, ?, ?, ?)",
            ["2030-01-05", "Seeded Day", "2030-01-05T08:00:00Z", "test"],
        )
        assert inserted == 1

        # Construct a lazy write connection object BEFORE writing the guard to prove
        # `SQLiteConnection.__enter__` also enforces the guard independently.
        precreated_rw_conn = SQLiteConnection(coach_db, read_only=False)

        srv_pid, srv_birth = _current_pid_and_birth()
        dead_pgid, dead_birth = _spawn_exited_pid()
        guard_path = write_coach_ro_guard(
            coach_db,
            boot_id=get_boot_id(),
            server_pid=srv_pid,
            server_birth_id=srv_birth,
            child_pgid=dead_pgid,
            child_birth_id=dead_birth,
            attempt_id="att_live_srv_001",
        )
        assert guard_path == guard_path_for_coach_db(coach_db)
        assert (os.lstat(guard_path).st_mode & 0o777) == 0o600

        with pytest.raises(PermissionError, match="att_live_srv_001"):
            db_manager.get_connection(read_only=False)

        with pytest.raises(PermissionError, match="att_live_srv_001"):
            with precreated_rw_conn:
                pass

        with pytest.raises(PermissionError, match="att_live_srv_001"):
            with SQLiteConnection(coach_db, read_only=False):
                pass

        with pytest.raises(PermissionError, match="att_live_srv_001"):
            db_manager.execute_write(
                "INSERT INTO workout_sessions (date, day_name, last_modified) "
                "VALUES (?, ?, ?)",
                ["2030-01-06", "Blocked Day", "2030-01-06T08:00:00Z"],
            )

        with pytest.raises(PermissionError, match="att_live_srv_001"):
            db_manager.execute_query(
                "UPDATE workout_sessions SET day_name = ? WHERE date = ?",
                ["Mutated", "2030-01-05"],
                read_only=False,
            )

        with pytest.raises(PermissionError, match="att_live_srv_001"):
            with db_manager.transaction() as cursor:
                cursor.execute("DELETE FROM workout_sessions WHERE date = '2030-01-05'")

        # Symlinked db_path must resolve to `<resolved_coach_db_path>.assistant_ro_guard`.
        symlink_db = coach_db.parent / "symlink_to_coach.db"
        symlink_db.symlink_to(coach_db)
        symlink_mgr = DatabaseManager(MCPConfig(db_path=symlink_db))
        with pytest.raises(PermissionError, match="att_live_srv_001"):
            symlink_mgr.get_connection(read_only=False)

        # Read paths succeed while guarded (and SQLite itself enforces `?mode=ro`).
        rows = db_manager.execute_query(
            "SELECT date, day_name FROM workout_sessions", read_only=True
        )
        assert rows == [{"date": "2030-01-05", "day_name": "Seeded Day"}]

        with db_manager.get_connection(read_only=True) as ro_conn:
            row = ro_conn.execute(
                "SELECT day_name FROM workout_sessions WHERE date = ?",
                ("2030-01-05",),
            ).fetchone()
            assert row["day_name"] == "Seeded Day"
            with pytest.raises(sqlite3.OperationalError):
                ro_conn.execute("DELETE FROM workout_sessions")


@pytest.mark.unit
class TestGuardOwnerLivenessAndStaleness:
    """Exited-server + live-child safety, stale `boot_id`, and PID/PGID reuse."""

    def test_exited_server_with_live_child_group_leader_blocks_writes(
        self, coach_db: Path
    ):
        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))
        dead_srv_pid, dead_srv_birth = _spawn_exited_pid()
        assert read_proc_stat(dead_srv_pid) is None

        child_proc = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(30)"],
            start_new_session=True,
        )
        child_stat = read_proc_stat(child_proc.pid)
        assert child_stat is not None
        try:
            write_coach_ro_guard(
                coach_db,
                boot_id=get_boot_id(),
                server_pid=dead_srv_pid,
                server_birth_id=dead_srv_birth,
                child_pgid=child_proc.pid,
                child_birth_id=child_stat.starttime,
                attempt_id="att_dead_srv_live_child",
            )

            assert (
                evaluate_group_state(child_proc.pid, child_stat.starttime, get_boot_id())
                == GroupState.LIVE_OR_AMBIGUOUS
            )
            with pytest.raises(PermissionError, match="att_dead_srv_live_child"):
                db_manager.get_connection(read_only=False)
            with pytest.raises(PermissionError, match="att_dead_srv_live_child"):
                db_manager.execute_write(
                    "INSERT INTO workout_sessions (date, day_name, last_modified) "
                    "VALUES (?, ?, ?)",
                    ["2030-01-08", "Blocked", "2030-01-08T00:00:00Z"],
                )

            # Another attempt may NOT unlink a guard whose child group is still live.
            assert (
                unlink_coach_ro_guard_if_owned(
                    coach_db, "att_other", allow_if_owner_gone=True
                )
                is False
            )
            assert guard_path_for_coach_db(coach_db).exists()
        finally:
            child_proc.kill()
            child_proc.wait(timeout=5.0)

    def test_exited_server_and_exited_group_leader_with_live_nonleader_member_blocks_writes(
        self, coach_db: Path, tmp_path: Path
    ):
        """Post-crash safety when BOTH `server_pid` AND the `child_pgid` leader process
        have exited, leaving only a surviving non-leader descendant in `pgrp == child_pgid`."""
        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))
        dead_srv_pid, dead_srv_birth = _spawn_exited_pid()

        member_pid_file = tmp_path / "nonleader_member.pid"
        leader_code = (
            "import subprocess, sys\n"
            f"p = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(30)'], "
            "stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)\n"
            f"open({str(member_pid_file)!r}, 'w').write(str(p.pid))\n"
        )
        leader_proc = subprocess.Popen(
            [sys.executable, "-c", leader_code],
            start_new_session=True,
        )
        leader_pgid = leader_proc.pid
        # Wait for the leader to record the member PID and exit completely.
        assert _wait_until(lambda: member_pid_file.exists() and member_pid_file.read_text().strip() != "")
        member_pid = int(member_pid_file.read_text().strip())
        member_stat = read_proc_stat(member_pid)
        assert member_stat is not None
        leader_birth_guess = member_stat.starttime
        leader_proc.wait(timeout=5.0)

        try:
            # Group leader itself is completely gone from `/proc`, yet `member_pid` still
            # inhabits `pgrp == leader_pgid`!
            assert read_proc_stat(leader_pgid) is None
            live_member = read_proc_stat(member_pid)
            assert live_member is not None and live_member.pgrp == leader_pgid

            write_coach_ro_guard(
                coach_db,
                boot_id=get_boot_id(),
                server_pid=dead_srv_pid,
                server_birth_id=dead_srv_birth,
                child_pgid=leader_pgid,
                child_birth_id=leader_birth_guess,
                attempt_id="att_exited_leader_live_member",
            )

            assert (
                evaluate_group_state(leader_pgid, leader_birth_guess, get_boot_id())
                == GroupState.LIVE_OR_AMBIGUOUS
            )
            with pytest.raises(PermissionError, match="att_exited_leader_live_member"):
                db_manager.get_connection(read_only=False)
            with pytest.raises(PermissionError, match="att_exited_leader_live_member"):
                with db_manager.transaction():
                    pass

            # Once the surviving non-leader member dies, the process group vanishes
            # (`ESRCH`) and writes are immediately unblocked.
            _safe_pidfd_kill(member_pid, member_stat.starttime)
            assert _wait_until(lambda: read_proc_stat(member_pid) is None)
            assert (
                evaluate_group_state(leader_pgid, leader_birth_guess, get_boot_id())
                == GroupState.VERIFIED_GONE
            )
            check_coach_ro_guard(coach_db)
            assert (
                db_manager.execute_write(
                    "INSERT INTO workout_sessions (date, day_name, last_modified) "
                    "VALUES (?, ?, ?)",
                    ["2030-01-09", "Unblocked After Member Exit", "2030-01-09T00:00:00Z"],
                )
                == 1
            )
        finally:
            _safe_pidfd_kill(member_pid, member_stat.starttime)

    def test_different_boot_id_allows_writes_and_ownerless_cleanup(self, coach_db: Path):
        """A guard from a previous OS boot allows writes even if PIDs & starttimes match."""
        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))
        srv_pid, srv_birth = _current_pid_and_birth()
        prior_boot_uuid = "00000000-0000-4000-8000-000000000001"
        write_coach_ro_guard(
            coach_db,
            boot_id=prior_boot_uuid,
            server_pid=srv_pid,
            server_birth_id=srv_birth,
            child_pgid=os.getpgrp(),
            child_birth_id=srv_birth,
            attempt_id="att_prior_boot",
        )

        assert (
            evaluate_group_state(
                os.getpgrp(), srv_birth, prior_boot_uuid
            )
            == GroupState.VERIFIED_GONE
        )
        assert (
            db_manager.execute_write(
                "INSERT INTO workout_sessions (date, day_name, last_modified) "
                "VALUES (?, ?, ?)",
                ["2030-01-10", "Post-Reboot Write", "2030-01-10T00:00:00Z"],
            )
            == 1
        )
        assert (
            unlink_coach_ro_guard_if_owned(
                coach_db, "att_unrelated", allow_if_owner_gone=True
            )
            is True
        )
        assert not guard_path_for_coach_db(coach_db).exists()

    def test_verified_gone_and_pid_reuse_allow_writes_and_selective_unlink(
        self, coach_db: Path
    ):
        """When BOTH `server_pid` and `child_pgid` are `VERIFIED_GONE` — including when
        their numeric IDs are currently occupied by live processes with different
        `starttime`s (PID/PGID reuse) — writes succeed and `allow_if_owner_gone=True`
        cleans up the stale guard while refusing to unlink a live attempt's guard."""
        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))
        srv_pid, srv_birth = _current_pid_and_birth()

        # Spawn a live process group leader to simulate PGID reuse by an unrelated group.
        reused_group_proc = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(30)"],
            start_new_session=True,
        )
        reused_stat = read_proc_stat(reused_group_proc.pid)
        assert reused_stat is not None
        try:
            stale_srv_birth = str(int(srv_birth) + 999_999)
            stale_child_birth = str(int(reused_stat.starttime) + 999_999)

            assert (
                evaluate_group_state(
                    reused_group_proc.pid, stale_child_birth, get_boot_id()
                )
                == GroupState.VERIFIED_GONE
            )

            write_coach_ro_guard(
                coach_db,
                boot_id=get_boot_id(),
                server_pid=srv_pid,
                server_birth_id=stale_srv_birth,
                child_pgid=reused_group_proc.pid,
                child_birth_id=stale_child_birth,
                attempt_id="att_stale_reused_pids",
            )

            # Both numeric PIDs are live right now, yet `starttime` mismatch proves reuse!
            check_coach_ro_guard(coach_db)
            assert (
                db_manager.execute_write(
                    "INSERT INTO workout_sessions (date, day_name, last_modified) "
                    "VALUES (?, ?, ?)",
                    ["2030-01-11", "PID Reuse Allowed", "2030-01-11T00:00:00Z"],
                )
                == 1
            )

            # Without `allow_if_owner_gone=True`, a non-owner attempt_id refuses to unlink.
            assert (
                unlink_coach_ro_guard_if_owned(
                    coach_db, "att_different", allow_if_owner_gone=False
                )
                is False
            )
            assert guard_path_for_coach_db(coach_db).exists()

            # With `allow_if_owner_gone=True`, stale guard is unlinked.
            assert (
                unlink_coach_ro_guard_if_owned(
                    coach_db, "att_different", allow_if_owner_gone=True
                )
                is True
            )
            assert not guard_path_for_coach_db(coach_db).exists()

            # Now write a LIVE guard owned by `att_live_owner` (matching `reused_stat.starttime`)
            # and verify `allow_if_owner_gone=True` REFUSES to unlink it for `att_intruder`.
            dead_srv_pid, dead_srv_birth = _spawn_exited_pid()
            write_coach_ro_guard(
                coach_db,
                boot_id=get_boot_id(),
                server_pid=dead_srv_pid,
                server_birth_id=dead_srv_birth,
                child_pgid=reused_group_proc.pid,
                child_birth_id=reused_stat.starttime,
                attempt_id="att_live_owner",
            )
            assert (
                unlink_coach_ro_guard_if_owned(
                    coach_db, "att_intruder", allow_if_owner_gone=False
                )
                is False
            )
            assert (
                unlink_coach_ro_guard_if_owned(
                    coach_db, "att_intruder", allow_if_owner_gone=True
                )
                is False
            )
            assert guard_path_for_coach_db(coach_db).exists()

            # The actual owner `att_live_owner` CAN unlink its own guard on turn completion.
            assert (
                unlink_coach_ro_guard_if_owned(
                    coach_db, "att_live_owner", allow_if_owner_gone=False
                )
                is True
            )
            assert not guard_path_for_coach_db(coach_db).exists()
        finally:
            reused_group_proc.kill()
            reused_group_proc.wait(timeout=5.0)


@pytest.mark.unit
class TestGuardFailClosedCorruption:
    """Malformed, truncated, wrong-typed, oversized, or symlinked guards fail closed."""

    @pytest.mark.parametrize(
        "raw_payload",
        [
            b"",
            b"{",
            b'{"boot_id":"incomplete"',
            b"not-json",
            b"\xff\xfe\x00\x81",
            b"[]",
            b'"just-a-string"',
            b"42",
        ],
        ids=[
            "empty",
            "open_brace",
            "truncated_json",
            "plain_text",
            "invalid_utf8",
            "json_array",
            "json_string",
            "json_number",
        ],
    )
    def test_malformed_or_truncated_guard_fails_closed(
        self, coach_db: Path, raw_payload: bytes
    ):
        guard_path = guard_path_for_coach_db(coach_db)
        guard_path.write_bytes(raw_payload)
        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))

        with pytest.raises(PermissionError, match="malformed or unreadable"):
            db_manager.get_connection(read_only=False)
        with pytest.raises(PermissionError, match="malformed or unreadable"):
            db_manager.execute_write(
                "INSERT INTO workout_sessions (date, day_name, last_modified) "
                "VALUES ('2030-01-12', 'Blocked', '2030-01-12T00:00:00Z')"
            )
        # Read-only queries still succeed even when the guard file is corrupt.
        assert db_manager.execute_query("SELECT COUNT(*) AS c FROM workout_sessions") == [
            {"c": 0}
        ]

    @pytest.mark.parametrize(
        "field_overrides",
        [
            {"boot_id": ""},
            {"boot_id": 123},
            {"server_birth_id": None},
            {"child_birth_id": ""},
            {"attempt_id": ""},
            {"attempt_id": 999},
            {"server_pid": "1234"},
            {"server_pid": 0},
            {"server_pid": -7},
            {"server_pid": True},
            {"child_pgid": "5678"},
            {"child_pgid": 0},
            {"child_pgid": False},
        ],
    )
    def test_wrong_field_types_fail_closed(
        self, coach_db: Path, field_overrides: dict[str, Any]
    ):
        dead_pid, dead_birth = _spawn_exited_pid()
        # Start from a payload whose PIDs are dead (so if validation were skipped, it
        # would erroneously allow writes!) and override one field with a bad value.
        payload: dict[str, Any] = {
            "boot_id": get_boot_id(),
            "server_pid": dead_pid,
            "server_birth_id": dead_birth,
            "child_pgid": dead_pid,
            "child_birth_id": dead_birth,
            "attempt_id": "att_schema_check",
        }
        payload.update(field_overrides)
        guard_path = guard_path_for_coach_db(coach_db)
        guard_path.write_text(json.dumps(payload), encoding="utf-8")

        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))
        with pytest.raises(PermissionError, match="malformed or unreadable"):
            db_manager.get_connection(read_only=False)
        with pytest.raises(PermissionError, match="malformed or unreadable"):
            with db_manager.transaction():
                pass

    def test_oversized_guard_file_fails_closed(self, coach_db: Path):
        dead_pid, dead_birth = _spawn_exited_pid()
        payload = {
            "boot_id": get_boot_id(),
            "server_pid": dead_pid,
            "server_birth_id": dead_birth,
            "child_pgid": dead_pid,
            "child_birth_id": dead_birth,
            "attempt_id": "a" * 70_000,
        }
        guard_path = guard_path_for_coach_db(coach_db)
        guard_path.write_text(json.dumps(payload), encoding="utf-8")

        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))
        with pytest.raises(PermissionError, match="malformed or unreadable"):
            db_manager.get_connection(read_only=False)

    def test_symlink_and_directory_guard_fail_closed_with_o_nofollow(
        self, coach_db: Path, tmp_path: Path
    ):
        """A symlink at `.assistant_ro_guard` (pointing to a valid stale-guard JSON or
        dangling) or a directory at `.assistant_ro_guard` must fail closed (`O_NOFOLLOW`)."""
        dead_pid, dead_birth = _spawn_exited_pid()
        target_file = tmp_path / "real_stale_guard.json"
        target_file.write_text(
            json.dumps(
                {
                    "boot_id": "00000000-0000-4000-8000-000000000099",
                    "server_pid": dead_pid,
                    "server_birth_id": dead_birth,
                    "child_pgid": dead_pid,
                    "child_birth_id": dead_birth,
                    "attempt_id": "att_symlink_target",
                }
            ),
            encoding="utf-8",
        )

        guard_path = guard_path_for_coach_db(coach_db)
        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))

        # 1. Symlink pointing to a stale guard file that would allow writes if followed!
        guard_path.symlink_to(target_file)
        with pytest.raises(PermissionError, match="malformed or unreadable"):
            db_manager.get_connection(read_only=False)
        guard_path.unlink()

        # 2. Dangling symlink (`os.lstat` sees the symlink even though target is missing).
        guard_path.symlink_to(tmp_path / "nonexistent_guard_target.json")
        with pytest.raises(PermissionError, match="malformed or unreadable"):
            db_manager.get_connection(read_only=False)
        guard_path.unlink()

        # 3. Directory at guard path (not a regular file).
        guard_path.mkdir()
        try:
            with pytest.raises(PermissionError, match="malformed or unreadable"):
                db_manager.get_connection(read_only=False)
        finally:
            guard_path.rmdir()


# ==================== 2. Real Coach MCP Write/Read Tools Under Guard ====================


@pytest.mark.integration
class TestCoachMcpToolsRoGuard:
    """End-to-end `coach_mcp` tool enforcement with `.assistant_ro_guard`."""

    DATE_A = "2030-01-10"
    DATE_MOVE_DST = "2030-01-11"
    DATE_LOGGED_EX = "2030-01-15"
    DATE_LOGGED_BLK = "2030-01-16"
    DATE_NEW_SET = "2030-01-20"
    DATE_NEW_INGEST = "2030-01-22"

    def _seed_logged_exercise(
        self, tools: dict[str, Any], db_path: Path, date_str: str, ex_key: str
    ) -> int:
        plan = {
            "day_name": f"Logged Day {date_str}",
            "blocks": [
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [
                        {
                            "id": ex_key,
                            "name": "Barbell Bench Press",
                            "type": "strength",
                            "target_sets": 3,
                            "target_reps": "8",
                        }
                    ],
                }
            ],
        }
        res = tools["set_workout_plan"](date=date_str, plan=plan)
        assert res["success"] is True

        conn = sqlite3.connect(db_path)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys = ON")
        try:
            pe = conn.execute(
                "SELECT pe.id, pe.session_id FROM planned_exercises pe "
                "JOIN workout_sessions ws ON pe.session_id = ws.id "
                "WHERE ws.date = ? AND pe.exercise_key = ?",
                (date_str, ex_key),
            ).fetchone()
            assert pe is not None
            conn.execute(
                "INSERT INTO workout_session_logs (session_id, date, last_modified) "
                "VALUES (?, ?, ?)",
                (pe["session_id"], date_str, f"{date_str}T09:00:00Z"),
            )
            log_id = conn.execute("SELECT last_insert_rowid()").fetchone()[0]
            conn.execute(
                "INSERT INTO exercise_logs "
                "(session_log_id, exercise_id, exercise_key, last_modified) "
                "VALUES (?, ?, ?, ?)",
                (log_id, pe["id"], ex_key, f"{date_str}T09:00:00Z"),
            )
            conn.commit()
            return int(pe["id"])
        finally:
            conn.close()

    @staticmethod
    def _fetch_exercise_log(db_path: Path, date_str: str, ex_key: str) -> sqlite3.Row | None:
        conn = sqlite3.connect(db_path)
        conn.row_factory = sqlite3.Row
        try:
            return conn.execute(
                "SELECT el.exercise_id, el.exercise_key "
                "FROM exercise_logs el "
                "JOIN workout_session_logs sl ON el.session_log_id = sl.id "
                "WHERE sl.date = ? AND el.exercise_key = ?",
                (date_str, ex_key),
            ).fetchone()
        finally:
            conn.close()

    def test_write_tools_fail_closed_while_guarded_and_succeed_once_unguarded(
        self, coach_db: Path
    ):
        seed_tools = extract_tools(create_mcp_server(MCPConfig(db_path=coach_db)))
        assert (
            seed_tools["set_workout_plan"](date=self.DATE_A, plan=_synthetic_plan())["success"]
            is True
        )
        pe_logged_ex_id = self._seed_logged_exercise(
            seed_tools, coach_db, self.DATE_LOGGED_EX, "ex_logged"
        )
        pe_logged_blk_id = self._seed_logged_exercise(
            seed_tools, coach_db, self.DATE_LOGGED_BLK, "ex_block_logged"
        )

        # Activate `.assistant_ro_guard` for a live proposal turn.
        srv_pid, srv_birth = _current_pid_and_birth()
        dead_pgid, dead_birth = _spawn_exited_pid()
        write_coach_ro_guard(
            coach_db,
            boot_id=get_boot_id(),
            server_pid=srv_pid,
            server_birth_id=srv_birth,
            child_pgid=dead_pgid,
            child_birth_id=dead_birth,
            attempt_id="att_coach_mcp_turn",
        )

        # Spawn a fresh Coach MCP server instance WHILE the guard is active (mirrors
        # `coach-localdb` starting inside an Assistant proposal turn).
        guarded_mcp = create_mcp_server(MCPConfig(db_path=coach_db))
        tools = extract_tools(guarded_mcp)

        # 1. Read tools succeed while `.assistant_ro_guard` is active.
        plans = tools["get_workout_plan"](
            start_date="2030-01-01", end_date="2030-01-31"
        )
        assert [p["date"] for p in plans] == [
            self.DATE_A,
            self.DATE_LOGGED_EX,
            self.DATE_LOGGED_BLK,
        ]
        assert tools["list_scheduled_dates"](
            start_date="2030-01-01", end_date="2030-01-31"
        ) == [self.DATE_A, self.DATE_LOGGED_EX, self.DATE_LOGGED_BLK]
        logs = tools["get_workout_logs"](
            start_date="2030-01-01", end_date="2030-01-31"
        )
        assert len(logs) == 2
        assert any(
            e["slug"] == "kb_goblet_squat"
            for e in tools["search_exercises"](query="Goblet")
        )

        # 2. Every write tool fails closed while `.assistant_ro_guard` is active,
        #    leaving `coach.db` untouched.
        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["set_workout_plan"](
                date=self.DATE_NEW_SET,
                plan=_synthetic_plan("Blocked New Plan"),
            )

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["move_workout_plan"](
                from_date=self.DATE_A,
                to_date=self.DATE_MOVE_DST,
            )

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["update_exercise"](
                date=self.DATE_A,
                exercise_id="ex_1",
                updates={"target_sets": 5},
            )

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["add_exercise"](
                date=self.DATE_A,
                exercise={
                    "id": "ex_blocked",
                    "name": "DB Romanian Deadlift",
                    "type": "strength",
                    "target_sets": 3,
                    "target_reps": "10",
                },
                block_position=1,
            )

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["update_plan_metadata"](
                date=self.DATE_A,
                updates={"day_name": "Should Not Persist"},
            )

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["add_block"](
                date=self.DATE_A,
                block={"block_type": "cardio", "title": "Blocked Finisher"},
            )

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["update_block"](
                date=self.DATE_A,
                block_position=1,
                updates={"title": "Blocked Block Title"},
            )

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["reorder_blocks"](date=self.DATE_A, order=[1, 0])

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["delete_workout_plan"](date=self.DATE_A)

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["remove_exercise"](
                date=self.DATE_LOGGED_EX,
                exercise_id="ex_logged",
            )

        with pytest.raises((PermissionError, ValueError), match="att_coach_mcp_turn"):
            tools["remove_block"](
                date=self.DATE_LOGGED_BLK,
                block_position=0,
                force=True,
            )

        ingest_res = tools["ingest_training_program"](
            plans={self.DATE_NEW_INGEST: _synthetic_plan("Blocked Ingest")}
        )
        assert ingest_res["success_count"] == 0
        assert ingest_res["failed_count"] == 1
        assert "att_coach_mcp_turn" in ingest_res["failed"][0]["error"]

        # Confirm zero mutations landed in `coach.db` while guarded.
        assert tools["list_scheduled_dates"](
            start_date="2030-01-01", end_date="2030-01-31"
        ) == [self.DATE_A, self.DATE_LOGGED_EX, self.DATE_LOGGED_BLK]
        plan_a = tools["get_workout_plan"](start_date=self.DATE_A, end_date=self.DATE_A)[0][
            "plan"
        ]
        assert plan_a["day_name"] == "Synthetic Upper Strength"
        assert plan_a["blocks"][1]["exercises"][0]["target_sets"] == 3
        assert (
            self._fetch_exercise_log(coach_db, self.DATE_LOGGED_EX, "ex_logged")[
                "exercise_id"
            ]
            == pe_logged_ex_id
        )
        assert (
            self._fetch_exercise_log(coach_db, self.DATE_LOGGED_BLK, "ex_block_logged")[
                "exercise_id"
            ]
            == pe_logged_blk_id
        )

        # 3. Remove `.assistant_ro_guard` via `unlink_coach_ro_guard_if_owned` and
        #    verify write tools immediately work again, preserving log-orphaning.
        assert unlink_coach_ro_guard_if_owned(coach_db, "att_coach_mcp_turn") is True
        assert not guard_path_for_coach_db(coach_db).exists()

        set_res = tools["set_workout_plan"](
            date=self.DATE_NEW_SET,
            plan=_synthetic_plan("Unguarded Plan"),
        )
        assert set_res["success"] is True

        upd_res = tools["update_exercise"](
            date=self.DATE_A,
            exercise_id="ex_1",
            updates={"target_sets": 5},
        )
        assert upd_res["success"] is True
        assert upd_res["updated_exercise"]["target_sets"] == 5

        move_res = tools["move_workout_plan"](
            from_date=self.DATE_A,
            to_date=self.DATE_MOVE_DST,
        )
        assert move_res["success"] is True
        assert tools["get_workout_plan"](start_date=self.DATE_A, end_date=self.DATE_A) == []
        moved = tools["get_workout_plan"](
            start_date=self.DATE_MOVE_DST, end_date=self.DATE_MOVE_DST
        )
        assert len(moved) == 1
        assert moved[0]["plan"]["blocks"][1]["exercises"][0]["target_sets"] == 5

        rem_ex_res = tools["remove_exercise"](
            date=self.DATE_LOGGED_EX,
            exercise_id="ex_logged",
        )
        assert rem_ex_res["success"] is True
        ex_log_after = self._fetch_exercise_log(coach_db, self.DATE_LOGGED_EX, "ex_logged")
        assert ex_log_after is not None
        assert ex_log_after["exercise_id"] is None
        assert ex_log_after["exercise_key"] == "ex_logged"

        rem_blk_res = tools["remove_block"](
            date=self.DATE_LOGGED_BLK,
            block_position=0,
            force=True,
        )
        assert rem_blk_res["success"] is True
        blk_log_after = self._fetch_exercise_log(
            coach_db, self.DATE_LOGGED_BLK, "ex_block_logged"
        )
        assert blk_log_after is not None
        assert blk_log_after["exercise_id"] is None
        assert blk_log_after["exercise_key"] == "ex_block_logged"


# ==================== 3. Subreaper Gate Lifecycle & Orphan Teardown ====================


def _make_deep_sock_path(base_dir: Path, attempt_id: str) -> Path:
    """Create a socket path strictly `> 140` chars to force `/proc/self/fd` binding
    beyond Linux's 107-byte `sockaddr_un.sun_path` limit."""
    deep_dir = (
        base_dir
        / ("assistant_deep_segment_alpha_" + "x" * 45)
        / ("assistant_deep_segment_beta_" + "y" * 45)
        / "assistant_gates"
    )
    sock_path = deep_dir / f"{attempt_id}.sock"
    assert len(str(sock_path)) > 140, f"Expected >140 chars, got {len(str(sock_path))}"
    return sock_path


@pytest.mark.integration
class TestAssistantGateSubprocessLifecycle:
    """Real `python -m src.modules.assistant_gate` subprocess lifecycle & orphan shutdown."""

    def test_prerelease_close_exits_cleanly_without_spawning_cli(self, tmp_path: Path):
        sock_path = _make_deep_sock_path(tmp_path, "att_prerelease_cancel_01")
        marker_file = tmp_path / "cli_should_never_run.marker"

        gate_r, gate_w = os.pipe()
        status_r, status_w = os.pipe()
        proc: subprocess.Popen[bytes] | None = None
        try:
            proc = subprocess.Popen(
                [
                    sys.executable,
                    "-m",
                    "src.modules.assistant_gate",
                    str(gate_r),
                    str(status_w),
                    str(sock_path),
                    sys.executable,
                    "-c",
                    f"from pathlib import Path; Path({str(marker_file)!r}).write_text('ran')",
                ],
                cwd=str(REPO_ROOT),
                start_new_session=True,
                pass_fds=(gate_r, status_w),
                close_fds=True,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            os.close(gate_r)
            gate_r = -1
            os.close(status_w)
            status_w = -1

            ready_line = _read_fd_line(status_r, timeout_sec=5.0)
            ready = json.loads(ready_line.decode("utf-8"))
            assert ready["event"] == "gate_ready"
            assert ready["pgid"] == proc.pid
            gate_stat = read_proc_stat(proc.pid)
            assert gate_stat is not None
            assert ready["birth_id"] == gate_stat.starttime

            st_sock = os.lstat(sock_path)
            assert stat.S_ISSOCK(st_sock.st_mode)
            assert (st_sock.st_mode & 0o777) == 0o600
            assert (os.lstat(sock_path.parent).st_mode & 0o777) == 0o700
            assert not marker_file.exists()

            # Close `gate_w` WITHOUT writing `b"1"`: gate must exit 0, never spawn
            # the CLI, hit EOF on `status_r`, and unlink `<attempt_id>.sock`.
            os.close(gate_w)
            gate_w = -1

            eof = _read_fd_line(status_r, timeout_sec=5.0)
            assert eof == b""
            rc = proc.wait(timeout=5.0)
            assert rc == 0
            assert not marker_file.exists()
            assert not sock_path.exists()
        finally:
            for fd in (gate_r, gate_w, status_r, status_w):
                if fd >= 0:
                    try:
                        os.close(fd)
                    except OSError:
                        pass
            if proc is not None:
                if proc.poll() is None:
                    proc.kill()
                proc.wait(timeout=5.0)
                if proc.stdout:
                    proc.stdout.close()
                if proc.stderr:
                    proc.stderr.close()

    def test_postrelease_cli_exit_arrives_immediately_while_subreaper_holds_grandchild(
        self, tmp_path: Path
    ):
        """When the direct CLI spawns a background grandchild that inherits `stdout` and
        sleeps while the direct CLI exits `0` immediately:
        - `cli_exit` (`cli_returncode == 0`) arrives immediately on `status_r`;
        - `status_r` immediately hits EOF (`close_fds=True` prevented `status_w` inheritance);
        - `PR_SET_CHILD_SUBREAPER` reparents the grandchild to `assistant_gate`, and the
          gate stays alive until the grandchild terminates."""
        sock_path = _make_deep_sock_path(tmp_path, "att_postrelease_subreaper_02")
        grandchild_pid_file = tmp_path / "grandchild.pid"

        cli_script = (
            "import subprocess, sys, time\n"
            "from pathlib import Path\n"
            "gc = subprocess.Popen(\n"
            "    [sys.executable, '-c', 'import sys, time; sys.stdout.write(\"gc_alive\\\\n\"); sys.stdout.flush(); time.sleep(30)']\n"
            ")\n"
            f"Path({str(grandchild_pid_file)!r}).write_text(str(gc.pid))\n"
            "sys.stdout.write('cli_done\\n')\n"
            "sys.stdout.flush()\n"
            "sys.exit(0)\n"
        )

        gate_r, gate_w = os.pipe()
        status_r, status_w = os.pipe()
        proc: subprocess.Popen[bytes] | None = None
        grandchild_pid = -1
        grandchild_birth: str | None = None
        try:
            proc = subprocess.Popen(
                [
                    sys.executable,
                    "-m",
                    "src.modules.assistant_gate",
                    str(gate_r),
                    str(status_w),
                    str(sock_path),
                    sys.executable,
                    "-c",
                    cli_script,
                ],
                cwd=str(REPO_ROOT),
                start_new_session=True,
                pass_fds=(gate_r, status_w),
                close_fds=True,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            os.close(gate_r)
            gate_r = -1
            os.close(status_w)
            status_w = -1

            ready = json.loads(_read_fd_line(status_r, timeout_sec=5.0).decode("utf-8"))
            assert ready["event"] == "gate_ready"
            assert ready["pgid"] == proc.pid

            # Release the gate (`b"1"`).
            t_release = time.monotonic()
            os.write(gate_w, b"1")
            os.close(gate_w)
            gate_w = -1

            # `cli_exit` must arrive well before the grandchild's 30s sleep!
            exit_line = _read_fd_line(status_r, timeout_sec=4.0)
            elapsed_cli_exit = time.monotonic() - t_release
            cli_exit = json.loads(exit_line.decode("utf-8"))
            assert cli_exit == {"event": "cli_exit", "cli_returncode": 0}
            assert elapsed_cli_exit < 4.0

            # `status_r` MUST immediately return EOF (`b""`) because `close_fds=True`
            # prevented the surviving grandchild from inheriting `status_w`!
            assert _read_fd_line(status_r, timeout_sec=1.0) == b""

            assert _wait_until(lambda: grandchild_pid_file.exists())
            grandchild_pid = int(grandchild_pid_file.read_text().strip())
            gc_stat = read_proc_stat(grandchild_pid)
            assert gc_stat is not None
            grandchild_birth = gc_stat.starttime

            # Wait for the kernel to reparent the double-forked grandchild to the
            # `PR_SET_CHILD_SUBREAPER` gate (`ppid == proc.pid`).
            assert _wait_until(
                lambda: (st := read_proc_stat(grandchild_pid)) is not None
                and st.ppid == proc.pid
            )
            gc_reparented = read_proc_stat(grandchild_pid)
            assert gc_reparented is not None
            assert gc_reparented.ppid == proc.pid
            assert gc_reparented.pgrp == proc.pid

            # Subreaper gate stays alive and keeps `.sock` while the grandchild lives,
            # and `proc.stdout` has NOT reached EOF because the grandchild holds it open.
            assert proc.poll() is None
            assert sock_path.exists()
            assert proc.stdout is not None
            first_stdout_line = proc.stdout.readline()
            assert first_stdout_line in (b"cli_done\n", b"gc_alive\n")
            assert proc.poll() is None

            # Terminating the grandchild lets the subreaper gate reap it, unlink
            # `<attempt_id>.sock`, close stdout to EOF, and exit 0.
            _safe_pidfd_kill(grandchild_pid, grandchild_birth)
            rc = proc.wait(timeout=5.0)
            assert rc == 0
            assert not sock_path.exists()
            assert read_proc_stat(grandchild_pid) is None
        finally:
            if grandchild_pid > 0:
                _safe_pidfd_kill(grandchild_pid, grandchild_birth)
            for fd in (gate_r, gate_w, status_r, status_w):
                if fd >= 0:
                    try:
                        os.close(fd)
                    except OSError:
                        pass
            if proc is not None:
                if proc.poll() is None:
                    proc.kill()
                proc.wait(timeout=5.0)
                if proc.stdout:
                    proc.stdout.close()
                if proc.stderr:
                    proc.stderr.close()

    def test_postcrash_orphan_shutdown_rejects_mismatch_and_sigkills_sigterm_ignorer(
        self, tmp_path: Path
    ):
        """Simulate a server crash (intermediate launcher spawns `assistant_gate`,
        releases it, and exits so `assistant_gate` is an orphan):
        - `request_orphan_gate_shutdown` rejects mismatched `runner_birth_id` (and
          mismatched `runner_pgid`) via `SO_PEERCRED` + `/proc/<pid>/stat` WITHOUT
          sending `SHUTDOWN`;
        - Matching `runner_pgid` + `runner_birth_id` escalates `SIGTERM` -> `SIGKILL`
          via `os.pidfd_open` + `signal.pidfd_send_signal` against a `SIGTERM`-ignoring
          grandchild, returns `True` (`"GONE"`), unlinks `<attempt_id>.sock`, and
          transitions `evaluate_group_state` to `GroupState.VERIFIED_GONE`."""
        sock_path = _make_deep_sock_path(tmp_path, "att_orphan_sigkill_03")
        gc_ready_file = tmp_path / "sigterm_ignorer_ready.json"

        # Grandchild ignores SIGTERM, publishes its PID + starttime once SIG_IGN is
        # installed, and sleeps; direct CLI exits 0 immediately after.
        grandchild_script = (
            "import json, os, signal, time\n"
            "from pathlib import Path\n"
            "signal.signal(signal.SIGTERM, signal.SIG_IGN)\n"
            "raw = Path('/proc/self/stat').read_text()\n"
            "birth = raw[raw.rfind(')') + 2:].split()[19]\n"
            f"Path({str(gc_ready_file)!r}).write_text(json.dumps({{'pid': os.getpid(), 'birth_id': birth}}))\n"
            "while True:\n"
            "    time.sleep(0.5)\n"
        )
        cli_script = (
            "import subprocess, sys, time\n"
            "from pathlib import Path\n"
            f"subprocess.Popen([sys.executable, '-c', {grandchild_script!r}], "
            "stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)\n"
            f"p = Path({str(gc_ready_file)!r})\n"
            "deadline = time.monotonic() + 5.0\n"
            "while not p.exists() and time.monotonic() < deadline:\n"
            "    time.sleep(0.01)\n"
            "sys.exit(0)\n"
        )

        # Intermediate launcher process spawns `assistant_gate` (`start_new_session=True`),
        # reads `gate_ready`, releases `gate_w`, waits for `cli_exit`, and exits —
        # leaving `assistant_gate` + its `SIGTERM`-ignoring grandchild genuinely orphaned.
        launcher_script = (
            "import json, os, subprocess, sys\n"
            "gate_r, gate_w = os.pipe()\n"
            "status_r, status_w = os.pipe()\n"
            "p = subprocess.Popen(\n"
            "    [\n"
            "        sys.executable, '-m', 'src.modules.assistant_gate',\n"
            f"        str(gate_r), str(status_w), {str(sock_path)!r},\n"
            f"        sys.executable, '-c', {cli_script!r},\n"
            "    ],\n"
            f"    cwd={str(REPO_ROOT)!r},\n"
            "    start_new_session=True,\n"
            "    pass_fds=(gate_r, status_w),\n"
            "    close_fds=True,\n"
            "    stdin=subprocess.DEVNULL,\n"
            "    stdout=subprocess.DEVNULL,\n"
            "    stderr=subprocess.DEVNULL,\n"
            ")\n"
            "os.close(gate_r)\n"
            "os.close(status_w)\n"
            "ready = b''\n"
            "while not ready.endswith(b'\\n'):\n"
            "    chunk = os.read(status_r, 256)\n"
            "    if not chunk:\n"
            "        break\n"
            "    ready += chunk\n"
            "os.write(gate_w, b'1')\n"
            "os.close(gate_w)\n"
            "cli_exit = b''\n"
            "while not cli_exit.endswith(b'\\n'):\n"
            "    chunk = os.read(status_r, 256)\n"
            "    if not chunk:\n"
            "        break\n"
            "    cli_exit += chunk\n"
            "os.close(status_r)\n"
            "print(ready.decode('utf-8').strip(), flush=True)\n"
            "print(cli_exit.decode('utf-8').strip(), flush=True)\n"
        )

        gate_pgid = -1
        gate_birth_id = ""
        gc_pid = -1
        gc_birth_id = ""
        boot_id = get_boot_id()
        try:
            launcher_res = subprocess.run(
                [sys.executable, "-c", launcher_script],
                cwd=str(REPO_ROOT),
                capture_output=True,
                text=True,
                timeout=10.0,
            )
            assert launcher_res.returncode == 0, launcher_res.stderr
            lines = launcher_res.stdout.strip().splitlines()
            assert len(lines) == 2
            ready_info = json.loads(lines[0])
            cli_exit_info = json.loads(lines[1])
            assert ready_info["event"] == "gate_ready"
            assert cli_exit_info == {"event": "cli_exit", "cli_returncode": 0}

            gate_pgid = int(ready_info["pgid"])
            gate_birth_id = str(ready_info["birth_id"])

            assert gc_ready_file.exists()
            gc_info = json.loads(gc_ready_file.read_text(encoding="utf-8"))
            gc_pid = int(gc_info["pid"])
            gc_birth_id = str(gc_info["birth_id"])

            # Confirm both the orphaned subreaper gate and the SIGTERM-ignoring
            # reparented grandchild are live on current boot_id.
            gate_stat = read_proc_stat(gate_pgid)
            gc_stat = read_proc_stat(gc_pid)
            assert gate_stat is not None and gate_stat.starttime == gate_birth_id
            assert gc_stat is not None and gc_stat.ppid == gate_pgid
            assert sock_path.exists()
            assert (
                evaluate_group_state(gate_pgid, gate_birth_id, boot_id)
                == GroupState.LIVE_OR_AMBIGUOUS
            )

            # 1. Mismatched `runner_birth_id` MUST be rejected BEFORE sending SHUTDOWN.
            wrong_birth = str(int(gate_birth_id) + 54321)
            assert (
                request_orphan_gate_shutdown(
                    sock_path,
                    runner_pgid=gate_pgid,
                    runner_birth_id=wrong_birth,
                    timeout_sec=2.5,
                )
                is False
            )
            # Mismatched `runner_pgid` is also rejected without sending SHUTDOWN.
            assert (
                request_orphan_gate_shutdown(
                    sock_path,
                    runner_pgid=gate_pgid + 100_000,
                    runner_birth_id=gate_birth_id,
                    timeout_sec=2.5,
                )
                is False
            )

            # Pause briefly to ensure no delayed shutdown was triggered by the rejected calls.
            time.sleep(0.15)
            assert sock_path.exists()
            assert read_proc_stat(gate_pgid) is not None
            assert read_proc_stat(gc_pid) is not None
            assert (
                evaluate_group_state(gate_pgid, gate_birth_id, boot_id)
                == GroupState.LIVE_OR_AMBIGUOUS
            )

            # 2. Matching `runner_pgid` + `runner_birth_id` sends SHUTDOWN, escalates
            #    from SIGTERM to SIGKILL after `SIGTERM_ESCALATE_SEC` (1.5s) via
            #    `pidfd_open` + `pidfd_send_signal`, and returns `True` ("GONE").
            t0 = time.monotonic()
            assert (
                request_orphan_gate_shutdown(
                    sock_path,
                    runner_pgid=gate_pgid,
                    runner_birth_id=gate_birth_id,
                    timeout_sec=5.0,
                )
                is True
            )
            elapsed = time.monotonic() - t0
            assert elapsed >= SIGTERM_ESCALATE_SEC - 0.15

            # Grandchild was already reaped before `assistant_gate` sent `"GONE"`.
            assert read_proc_stat(gc_pid) is None

            # Wait briefly for `assistant_gate` itself to finish its final unlink + exit.
            assert _wait_until(lambda: not sock_path.exists(), timeout_sec=1.5)
            assert _wait_until(
                lambda: evaluate_group_state(gate_pgid, gate_birth_id, boot_id)
                == GroupState.VERIFIED_GONE,
                timeout_sec=1.5,
            )
        finally:
            if gc_pid > 0:
                _safe_pidfd_kill(gc_pid, gc_birth_id or None)
            if gate_pgid > 0:
                _safe_pidfd_kill(gate_pgid, gate_birth_id or None)

    @pytest.mark.unit
    def test_request_orphan_gate_shutdown_handles_missing_or_non_socket_paths(
        self, tmp_path: Path
    ):
        missing = tmp_path / "missing.sock"
        assert (
            request_orphan_gate_shutdown(
                missing, runner_pgid=os.getpid(), runner_birth_id="1"
            )
            is False
        )

        regular_file = tmp_path / "not_a_socket.sock"
        regular_file.write_text("not a socket", encoding="utf-8")
        assert (
            request_orphan_gate_shutdown(
                regular_file, runner_pgid=os.getpid(), runner_birth_id="1"
            )
            is False
        )

    @pytest.mark.unit
    def test_pidfd_signal_members_targets_only_post_gate_descendants(self):
        """`pidfd_signal_members` kills a matching group/child member without touching
        `gate_pid` itself or unrelated processes."""
        leader_code = (
            "import subprocess, sys, time\n"
            "m = subprocess.Popen(\n"
            "    [sys.executable, '-c', 'import time; time.sleep(30)'],\n"
            "    stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,\n"
            ")\n"
            "print(m.pid, flush=True)\n"
            "time.sleep(30)\n"
        )
        leader = subprocess.Popen(
            [sys.executable, "-c", leader_code],
            start_new_session=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        unrelated = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(30)"],
            start_new_session=True,
        )
        member_pid = -1
        member_birth: str | None = None
        try:
            assert leader.stdout is not None
            member_pid = int(leader.stdout.readline().strip())
            leader_stat = read_proc_stat(leader.pid)
            member_stat = read_proc_stat(member_pid)
            assert leader_stat is not None
            assert member_stat is not None
            member_birth = member_stat.starttime
            assert member_stat.pgrp == leader.pid
            assert member_stat.ppid == leader.pid

            count = pidfd_signal_members(
                leader.pid, leader_stat.starttime, signal.SIGKILL
            )
            assert count == 1
            assert _wait_until(
                lambda: (st := read_proc_stat(member_pid)) is None or st.state == "Z"
            )

            # `leader` (`gate_pid` itself) and `unrelated` were NOT signalled.
            assert leader.poll() is None
            assert unrelated.poll() is None
        finally:
            if member_pid > 0:
                _safe_pidfd_kill(member_pid, member_birth)
            for p in (leader, unrelated):
                if p.poll() is None:
                    p.kill()
                p.wait(timeout=5.0)
            if leader.stdout:
                leader.stdout.close()
            if leader.stderr:
                leader.stderr.close()


# ==================== 4. In-Process Unit Coverage for Gate & DB Helpers ====================


def _run_gate_main_restoring_process_state(argv: list[str]) -> int:
    """Invoke `run_gate_main` in-process while restoring signal dispositions and
    `PR_SET_CHILD_SUBREAPER` in `finally:` so pytest's process state stays untouched."""
    import ctypes

    old_sigterm = signal.getsignal(signal.SIGTERM)
    old_sigchld = signal.getsignal(signal.SIGCHLD)
    old_sigpipe = signal.getsignal(signal.SIGPIPE)
    try:
        return run_gate_main(argv)
    finally:
        signal.signal(signal.SIGTERM, old_sigterm)
        signal.signal(signal.SIGCHLD, old_sigchld)
        signal.signal(signal.SIGPIPE, old_sigpipe)
        if sys.platform.startswith("linux"):
            ctypes.CDLL(None, use_errno=True).prctl(PR_SET_CHILD_SUBREAPER, 0, 0, 0, 0)


@pytest.mark.unit
class TestAssistantGateInProcessUnit:
    """In-process unit tests for `assistant_gate` and `DatabaseManager` branches."""

    def test_gate_helper_edge_cases_and_clean_pythonpath(
        self, coach_db: Path, monkeypatch: pytest.MonkeyPatch
    ):
        assert read_proc_stat(0) is None
        assert read_proc_stat(-5) is None
        assert evaluate_group_state(None, None, None) == GroupState.VERIFIED_GONE
        assert evaluate_group_state(0, "1", "boot") == GroupState.VERIFIED_GONE
        assert run_gate_main(["only_one_arg"]) == 2

        # Missing guard file -> unlink returns False.
        assert unlink_coach_ro_guard_if_owned(coach_db, "att_none") is False

        # Corrupt guard file -> unlink returns False when allow_if_owner_gone=False,
        # and cleans up when allow_if_owner_gone=True.
        gpath = guard_path_for_coach_db(coach_db)
        gpath.write_text("{corrupt", encoding="utf-8")
        assert (
            unlink_coach_ro_guard_if_owned(
                coach_db, "att_none", allow_if_owner_gone=False
            )
            is False
        )
        assert gpath.exists()
        assert (
            unlink_coach_ro_guard_if_owned(
                coach_db, "att_none", allow_if_owner_gone=True
            )
            is True
        )
        assert not gpath.exists()

        # `_build_clean_cli_env` restores or strips PYTHONPATH based on sentinel.
        monkeypatch.setenv("PYTHONPATH", "/internal/bootstrap")
        monkeypatch.setenv(CLEAN_PYTHONPATH_ENV, UNSET_PYTHONPATH_SENTINEL)
        env_unset = _build_clean_cli_env()
        assert "PYTHONPATH" not in env_unset
        assert CLEAN_PYTHONPATH_ENV not in env_unset

        monkeypatch.setenv("PYTHONPATH", "/internal/bootstrap")
        monkeypatch.setenv(CLEAN_PYTHONPATH_ENV, "/caller/custom_py")
        env_restored = _build_clean_cli_env()
        assert env_restored["PYTHONPATH"] == "/caller/custom_py"
        assert CLEAN_PYTHONPATH_ENV not in env_restored

        # `DatabaseManager` unguarded write/rollback/error branches.
        db_manager = DatabaseManager(MCPConfig(db_path=coach_db))
        db_manager.execute_query(
            "INSERT INTO workout_sessions (date, day_name, last_modified) "
            "VALUES (?, ?, ?)",
            ["2030-01-25", "Query Write Path", "2030-01-25T00:00:00Z"],
            read_only=False,
        )
        with pytest.raises(ValueError, match="Database error"):
            db_manager.execute_query("SELECT * FROM no_such_table_xyz")
        with pytest.raises(ValueError, match="Database error"):
            db_manager.execute_write("INSERT INTO no_such_table_xyz VALUES (1)")
        with pytest.raises(RuntimeError, match="boom"):
            with db_manager.transaction() as cur:
                cur.execute(
                    "INSERT INTO workout_sessions (date, day_name, last_modified) "
                    "VALUES ('2030-01-26', 'Rolled Back', '2030-01-26T00:00:00Z')"
                )
                raise RuntimeError("boom")
        assert db_manager.execute_query(
            "SELECT date FROM workout_sessions WHERE date = '2030-01-26'"
        ) == []

    def test_inprocess_run_gate_main_missing_cli_returns_127(self, tmp_path: Path):
        import threading

        sock_path = _make_deep_sock_path(tmp_path, "att_inproc_127")
        gate_r, gate_w = os.pipe()
        status_r, status_w = os.pipe()
        events: list[dict[str, Any]] = []

        def _driver() -> None:
            ready = json.loads(_read_fd_line(status_r, timeout_sec=5.0).decode("utf-8"))
            events.append(ready)
            os.write(gate_w, b"1")
            os.close(gate_w)
            exit_msg = json.loads(_read_fd_line(status_r, timeout_sec=5.0).decode("utf-8"))
            events.append(exit_msg)

        t = threading.Thread(target=_driver, daemon=True)
        t.start()
        try:
            rc = _run_gate_main_restoring_process_state(
                [
                    str(gate_r),
                    str(status_w),
                    str(sock_path),
                    str(tmp_path / "definitely_missing_cli_binary"),
                ]
            )
            t.join(timeout=5.0)
            assert rc == 127
            assert events[0]["event"] == "gate_ready"
            assert events[1]["event"] == "cli_exit"
            assert events[1]["cli_returncode"] == 127
            assert not sock_path.exists()
        finally:
            try:
                os.close(status_r)
            except OSError:
                pass

    def test_inprocess_run_gate_main_prerelease_and_postrelease_socket_shutdown(
        self, tmp_path: Path
    ):
        import threading

        # 1. Pre-release SHUTDOWN over `<attempt_id>.sock` replies GONE and exits 0.
        sock_pre = _make_deep_sock_path(tmp_path, "att_inproc_pre_sock")
        gate_r, gate_w = os.pipe()
        status_r, status_w = os.pipe()
        pre_res: list[bool] = []

        def _pre_driver() -> None:
            ready = json.loads(_read_fd_line(status_r, timeout_sec=5.0).decode("utf-8"))
            ok = request_orphan_gate_shutdown(
                sock_pre,
                runner_pgid=int(ready["pgid"]),
                runner_birth_id=str(ready["birth_id"]),
                timeout_sec=3.0,
            )
            pre_res.append(ok)

        t1 = threading.Thread(target=_pre_driver, daemon=True)
        t1.start()
        try:
            rc = _run_gate_main_restoring_process_state(
                [
                    str(gate_r),
                    str(status_w),
                    str(sock_pre),
                    sys.executable,
                    "-c",
                    "raise SystemExit(99)",
                ]
            )
            t1.join(timeout=5.0)
            assert rc == 0
            assert pre_res == [True]
            assert not sock_pre.exists()
        finally:
            for fd in (gate_w, status_r):
                try:
                    os.close(fd)
                except OSError:
                    pass

        # 2. Post-release SHUTDOWN over `<attempt_id>.sock` terminates running CLI via
        #    `pidfd_signal_members(..., SIGTERM)`, emits `cli_exit`, replies GONE, exits 0.
        sock_post = _make_deep_sock_path(tmp_path, "att_inproc_post_sock")
        child_ready = tmp_path / "inproc_child.ready"
        gate_r2, gate_w2 = os.pipe()
        status_r2, status_w2 = os.pipe()
        post_res: list[Any] = []

        def _post_driver() -> None:
            ready = json.loads(_read_fd_line(status_r2, timeout_sec=5.0).decode("utf-8"))
            os.write(gate_w2, b"1")
            os.close(gate_w2)
            assert _wait_until(lambda: child_ready.exists(), timeout_sec=5.0)
            ok = request_orphan_gate_shutdown(
                sock_post,
                runner_pgid=int(ready["pgid"]),
                runner_birth_id=str(ready["birth_id"]),
                timeout_sec=3.0,
            )
            cli_msg = json.loads(_read_fd_line(status_r2, timeout_sec=5.0).decode("utf-8"))
            post_res.extend([ok, cli_msg])

        t2 = threading.Thread(target=_post_driver, daemon=True)
        t2.start()
        try:
            rc2 = _run_gate_main_restoring_process_state(
                [
                    str(gate_r2),
                    str(status_w2),
                    str(sock_post),
                    sys.executable,
                    "-c",
                    (
                        "import time\n"
                        "from pathlib import Path\n"
                        f"Path({str(child_ready)!r}).write_text('ok')\n"
                        "time.sleep(30)\n"
                    ),
                ]
            )
            t2.join(timeout=5.0)
            assert rc2 == 0
            assert post_res[0] is True
            assert post_res[1]["event"] == "cli_exit"
            assert not sock_post.exists()
        finally:
            try:
                os.close(status_r2)
            except OSError:
                pass

    def test_eperm_fail_closed_broken_pipe_and_sigterm_wakeup(
        self, coach_db: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
    ):
        import socket
        import threading
        import modules.assistant_gate as ag

        # 1. `EPERM` on `killpg(pgid, 0)` without readable `/proc/<pgid>/stat` reuse
        #    proof MUST fail closed (`GroupState.LIVE_OR_AMBIGUOUS`), and unreadable
        #    `/proc/<server_pid>/stat` in `check_coach_ro_guard` MUST fail closed.
        def _raise_perm(*_args, **_kwargs):
            raise PermissionError("simulated EPERM")

        with monkeypatch.context() as mp:
            mp.setattr(os, "killpg", _raise_perm)
            mp.setattr(ag, "read_proc_stat", _raise_perm)
            assert (
                evaluate_group_state(424242, "100", get_boot_id())
                == GroupState.LIVE_OR_AMBIGUOUS
            )
            write_coach_ro_guard(
                coach_db,
                boot_id=get_boot_id(),
                server_pid=424242,
                server_birth_id="100",
                child_pgid=424243,
                child_birth_id="100",
                attempt_id="att_eperm_fail_closed",
            )
            with pytest.raises(PermissionError, match="att_eperm_fail_closed"):
                check_coach_ro_guard(coach_db)
        guard_path_for_coach_db(coach_db).unlink(missing_ok=True)

        # 2. `_safe_write_status` swallows `-1` and `BrokenPipeError` cleanly.
        _safe_write_status(-1, {"event": "noop"})
        old_sigpipe = signal.getsignal(signal.SIGPIPE)
        signal.signal(signal.SIGPIPE, signal.SIG_IGN)
        r_bp, w_bp = os.pipe()
        os.close(r_bp)
        try:
            _safe_write_status(w_bp, {"event": "broken_pipe_ignored"})
        finally:
            os.close(w_bp)
            signal.signal(signal.SIGPIPE, old_sigpipe)

        # 3. Non-SHUTDOWN message on `<attempt_id>.sock` is rejected without stopping
        #    the gate, while SIGTERM wakes `wakeup_r`, forwards SIGTERM, and exits 0.
        sock_sig = _make_deep_sock_path(tmp_path, "att_inproc_sigterm")
        child_ready = tmp_path / "sigterm_child.ready"
        gate_r, gate_w = os.pipe()
        status_r, status_w = os.pipe()

        def _sigterm_driver() -> None:
            _read_fd_line(status_r, timeout_sec=5.0)
            # Connect via short `/proc/self/fd` path and send an unknown command.
            dir_fd = os.open(str(sock_sig.parent), os.O_RDONLY | os.O_DIRECTORY)
            try:
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as cli:
                    cli.connect(f"/proc/self/fd/{dir_fd}/{sock_sig.name}")
                    cli.sendall(b"PING\n")
            finally:
                os.close(dir_fd)
            # Gate must still be alive to accept release `b"1"` and spawn the CLI.
            os.write(gate_w, b"1")
            os.close(gate_w)
            assert _wait_until(lambda: child_ready.exists(), timeout_sec=5.0)
            # Close `status_r` early (simulating crashed server) and deliver SIGTERM.
            os.close(status_r)
            os.kill(os.getpid(), signal.SIGTERM)

        t = threading.Thread(target=_sigterm_driver, daemon=True)
        t.start()
        rc = _run_gate_main_restoring_process_state(
            [
                str(gate_r),
                str(status_w),
                str(sock_sig),
                sys.executable,
                "-c",
                (
                    "import time\n"
                    "from pathlib import Path\n"
                    f"Path({str(child_ready)!r}).write_text('ok')\n"
                    "time.sleep(30)\n"
                ),
            ]
        )
        t.join(timeout=5.0)
        assert rc == 0
        assert child_ready.exists()
        assert not sock_sig.exists()


