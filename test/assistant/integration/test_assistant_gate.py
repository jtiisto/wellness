"""`assistant_gate` subreaper lifecycle and in-process unit tests.

1. `python -m src.modules.assistant_gate` real subprocess lifecycle inside a deep
   directory path (`> 140` chars to exercise `/proc/self/fd/<dir_fd>/<name>`
   `AF_UNIX` socket binding): `gate_ready` handshake, pre-release close without
   spawning CLI, post-release immediate `cli_exit` + `status_r` EOF while a
   reparented grandchild holds `stdout` open, and post-crash orphan shutdown over
   `<attempt_id>.sock` (`SO_PEERCRED` + `starttime` verification and `SIGTERM` ->
   `SIGKILL` escalation via `os.pidfd_open` + `signal.pidfd_send_signal`).
2. In-process `run_gate_main`, gate helpers, and `DatabaseManager` branches.
"""
from __future__ import annotations

import json
import os
import select
import signal
import stat
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

import pytest

from coach_mcp.config import MCPConfig
from coach_mcp.database import DatabaseManager
from modules.assistant_gate import (
    CLEAN_PYTHONPATH_ENV,
    PR_SET_CHILD_SUBREAPER,
    SIGTERM_ESCALATE_SEC,
    UNSET_PYTHONPATH_SENTINEL,
    GroupState,
    _build_clean_cli_env,
    _safe_write_status,
    evaluate_group_state,
    get_boot_id,
    pidfd_signal_members,
    read_proc_stat,
    request_orphan_gate_shutdown,
    run_gate_main,
)
from modules.coach import init_database as init_coach_database
from modules.db import DbAccessor

REPO_ROOT = Path(__file__).resolve().parents[3]


# ==================== Synthetic Fixtures & Process Helpers ====================


@pytest.fixture
def coach_db(tmp_path: Path) -> Path:
    """Initialize an isolated synthetic `coach.db` via the shared migrations."""
    db_path = tmp_path / "coach_gate_test.db"
    init_coach_database(DbAccessor(db_path))
    return db_path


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



# ==================== Process-Group State ====================


@pytest.mark.unit
class TestGroupStateLivenessAndStaleness:
    """Live leader, exited leader with live member, stale `boot_id`, and PID/PGID reuse."""

    _SLEEPER = [sys.executable, "-c", "import time; time.sleep(30)"]
    _PRIOR_BOOT = "00000000-0000-4000-8000-000000000001"

    @staticmethod
    def _kill_and_reap(proc: subprocess.Popen) -> None:
        if proc.poll() is None:
            proc.kill()
        proc.wait(timeout=5.0)

    def test_live_group_leader_is_live_or_ambiguous(self):
        leader = subprocess.Popen(self._SLEEPER, start_new_session=True)
        try:
            leader_stat = read_proc_stat(leader.pid)
            assert leader_stat is not None
            assert (
                evaluate_group_state(leader.pid, leader_stat.starttime, get_boot_id())
                == GroupState.LIVE_OR_AMBIGUOUS
            )
        finally:
            self._kill_and_reap(leader)

    def test_exited_group_leader_with_live_nonleader_member_is_live_or_ambiguous(self):
        """Leader of the group has exited and been reaped; a surviving non-leader member
        keeps the group LIVE_OR_AMBIGUOUS until it exits too (then VERIFIED_GONE).

        The leader gets its own group in pytest's session (`process_group=0`), not a new
        session: setpgid cannot join a group in another session, so a member could not
        be placed in a `start_new_session` leader's group.
        """
        leader = subprocess.Popen(self._SLEEPER, process_group=0)
        try:
            member = subprocess.Popen(self._SLEEPER, process_group=leader.pid)
            try:
                leader_stat = read_proc_stat(leader.pid)
                assert leader_stat is not None
                leader_birth = leader_stat.starttime

                self._kill_and_reap(leader)
                assert read_proc_stat(leader.pid) is None
                member_stat = read_proc_stat(member.pid)
                assert member_stat is not None and member_stat.pgrp == leader.pid

                assert (
                    evaluate_group_state(leader.pid, leader_birth, get_boot_id())
                    == GroupState.LIVE_OR_AMBIGUOUS
                )

                self._kill_and_reap(member)
                assert (
                    evaluate_group_state(leader.pid, leader_birth, get_boot_id())
                    == GroupState.VERIFIED_GONE
                )
            finally:
                self._kill_and_reap(member)
        finally:
            self._kill_and_reap(leader)

    def test_different_boot_id_is_verified_gone(self):
        """The same live pgid and birth id are gone when recorded on a previous OS boot."""
        leader = subprocess.Popen(self._SLEEPER, start_new_session=True)
        try:
            leader_stat = read_proc_stat(leader.pid)
            assert leader_stat is not None
            assert (
                evaluate_group_state(leader.pid, leader_stat.starttime, get_boot_id())
                == GroupState.LIVE_OR_AMBIGUOUS
            )
            assert (
                evaluate_group_state(leader.pid, leader_stat.starttime, self._PRIOR_BOOT)
                == GroupState.VERIFIED_GONE
            )
        finally:
            self._kill_and_reap(leader)

    def test_pid_reuse_with_different_birth_id_is_verified_gone(self):
        """A live group under the recorded PGID with a different `starttime` is reuse:
        VERIFIED_GONE; with the matching `starttime` it is LIVE_OR_AMBIGUOUS."""
        reused = subprocess.Popen(self._SLEEPER, start_new_session=True)
        try:
            reused_stat = read_proc_stat(reused.pid)
            assert reused_stat is not None
            stale_birth = str(int(reused_stat.starttime) + 999_999)
            assert (
                evaluate_group_state(reused.pid, stale_birth, get_boot_id())
                == GroupState.VERIFIED_GONE
            )
            assert (
                evaluate_group_state(reused.pid, reused_stat.starttime, get_boot_id())
                == GroupState.LIVE_OR_AMBIGUOUS
            )
        finally:
            self._kill_and_reap(reused)


# ==================== Subreaper Gate Lifecycle & Orphan Teardown ====================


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


# ==================== In-Process Unit Coverage for Gate & DB Helpers ====================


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

        # `DatabaseManager` write/rollback/error branches.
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
        self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
    ):
        import socket
        import threading
        import modules.assistant_gate as ag

        # 1. `EPERM` on `killpg(pgid, 0)` without readable `/proc/<pgid>/stat` reuse
        #    proof MUST fail closed (`GroupState.LIVE_OR_AMBIGUOUS`).
        def _raise_perm(*_args, **_kwargs):
            raise PermissionError("simulated EPERM")

        with monkeypatch.context() as mp:
            mp.setattr(os, "killpg", _raise_perm)
            mp.setattr(ag, "read_proc_stat", _raise_perm)
            assert (
                evaluate_group_state(424242, "100", get_boot_id())
                == GroupState.LIVE_OR_AMBIGUOUS
            )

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


