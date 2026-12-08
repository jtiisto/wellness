"""Pre-exec subreaper gate and process-group lifecycle.

Responsibilities:
1. Subreaper gate (`python -m src.modules.assistant_gate ...`):
   - Runs as session/process-group leader (`pid == pgid`), sets
     `PR_SET_CHILD_SUBREAPER` on Linux, ignores `SIGPIPE`, catches `SIGTERM`
     so the gate survives while descendants exit, binds
     `<data_dir>/assistant_gates/<attempt_id>.sock` (`0600`), emits
     `gate_ready` on `status_w`, and blocks on `gate_r`.
   - On `b"1"` release, spawns the target CLI with `close_fds=True` so neither
     the CLI nor descendants inherit `status_w` or the control socket.
   - Emits `cli_exit` and closes `status_w` as soon as the direct CLI child
     exits, and services `SO_PEERCRED`-authenticated `"SHUTDOWN\\n"` requests
     using `os.pidfd_open` + post-open `/proc/<pid>/stat` revalidation +
     `signal.pidfd_send_signal` across `pid != pgid` members before replying
     `"GONE\\n"`, unlinking `<attempt_id>.sock`, and exiting last.
2. Read-only `GroupState` (`VERIFIED_GONE` vs `LIVE_OR_AMBIGUOUS`) evaluation.
"""
from __future__ import annotations

import ctypes
import enum
import errno
import fcntl
import json
import os
import selectors
import signal
import socket
import stat
import struct
import subprocess
import sys
import time
import uuid
from dataclasses import dataclass
from pathlib import Path

PR_SET_CHILD_SUBREAPER = 36
CLEAN_PYTHONPATH_ENV = "WELLNESS_GATE_CLEAN_PYTHONPATH"
UNSET_PYTHONPATH_SENTINEL = "__WELLNESS_UNSET__"
SIGTERM_ESCALATE_SEC = 1.0


class GroupState(enum.Enum):
    VERIFIED_GONE = "verified_gone"
    LIVE_OR_AMBIGUOUS = "live_or_ambiguous"


@dataclass(frozen=True)
class ProcStat:
    pid: int
    state: str
    ppid: int
    pgrp: int
    starttime: str


def get_boot_id() -> str:
    """Return the current Linux kernel boot_id string in canonical lowercase form."""
    return Path("/proc/sys/kernel/random/boot_id").read_text(encoding="ascii").strip().lower()


def read_proc_stat(pid: int) -> ProcStat | None:
    """Parse `/proc/<pid>/stat` safely across comm strings containing spaces or `)`.

    Returns `None` when the process does not exist (`FileNotFoundError` / `ESRCH`).
    Raises `PermissionError` if `/proc/<pid>/stat` is unreadable due to permissions
    so callers that must fail closed can distinguish `EPERM` from `ESRCH`.
    """
    if pid <= 0:
        return None
    try:
        raw = Path(f"/proc/{pid}/stat").read_text(encoding="utf-8", errors="replace").strip()
    except (FileNotFoundError, ProcessLookupError):
        return None
    except OSError as exc:
        if exc.errno in (errno.ENOENT, errno.ESRCH):
            return None
        if exc.errno in (errno.EACCES, errno.EPERM):
            raise PermissionError(str(exc)) from exc
        raise

    lparen = raw.find("(")
    rparen = raw.rfind(")")
    if lparen <= 0 or rparen <= lparen or rparen + 2 >= len(raw):
        raise ValueError(f"Malformed /proc/{pid}/stat")
    parsed_pid = int(raw[:lparen].strip())
    rest = raw[rparen + 2:].split()
    if len(rest) < 20:
        raise ValueError(f"Truncated /proc/{pid}/stat")
    return ProcStat(
        pid=parsed_pid,
        state=rest[0],
        ppid=int(rest[1]),
        pgrp=int(rest[2]),
        starttime=rest[19],
    )


def evaluate_group_state(
    runner_pgid: int | None,
    runner_birth_id: str | None,
    runner_boot_id: str | None,
    current_boot_id: str | None = None,
) -> GroupState:
    """Read-only evaluation of whether a runner process group is `VERIFIED_GONE`.

    Never sends a terminating signal (only `os.killpg(pgid, 0)` and `/proc` reads).
    """
    if runner_pgid is None or runner_pgid <= 0:
        return GroupState.VERIFIED_GONE

    cur_boot = current_boot_id if current_boot_id is not None else get_boot_id()
    if runner_boot_id and runner_boot_id != cur_boot:
        return GroupState.VERIFIED_GONE

    try:
        os.killpg(runner_pgid, 0)
    except ProcessLookupError:
        return GroupState.VERIFIED_GONE
    except PermissionError:
        pass

    # Group ID exists in kernel PID table. Because Linux never reallocates PID P
    # while any process still holds pgrp == P or sid == P, a readable
    # `/proc/<runner_pgid>/stat` on `cur_boot` with a *different* `starttime`
    # proves our entire original group exited and `<runner_pgid>` was reused.
    if runner_birth_id and (not runner_boot_id or runner_boot_id == cur_boot):
        try:
            stat = read_proc_stat(runner_pgid)
        except (PermissionError, OSError, ValueError):
            return GroupState.LIVE_OR_AMBIGUOUS
        if stat is not None and stat.starttime != str(runner_birth_id):
            return GroupState.VERIFIED_GONE

    return GroupState.LIVE_OR_AMBIGUOUS


# ==================== UNIX Control Socket & Orphan Shutdown ====================


@dataclass
class _DirFdSocketAddr:
    dir_fd: int
    connect_path: str
    sock_name: str

    def close(self) -> None:
        if self.dir_fd >= 0:
            try:
                os.close(self.dir_fd)
            except OSError:
                pass
            self.dir_fd = -1


def _open_socket_dir_addr(sock_path: Path, *, create_dir: bool) -> _DirFdSocketAddr:
    """Open `sock_path.parent` with `O_DIRECTORY | O_NOFOLLOW` and `fchmod` the verified fd."""
    parent = sock_path.parent
    if os.path.islink(parent):
        raise OSError(errno.ELOOP, "Symlink socket directory forbidden", str(parent))
    if create_dir:
        parent.mkdir(parents=True, exist_ok=True)
    dir_fd = os.open(str(parent), os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.set_inheritable(dir_fd, False)
        if create_dir:
            os.fchmod(dir_fd, 0o700)
    except BaseException:
        os.close(dir_fd)
        raise
    name = sock_path.name
    return _DirFdSocketAddr(
        dir_fd=dir_fd,
        connect_path=f"/proc/self/fd/{dir_fd}/{name}",
        sock_name=name,
    )


def request_orphan_gate_shutdown(
    sock_path: Path,
    *,
    runner_pgid: int,
    runner_birth_id: str,
    timeout_sec: float = 2.5,
) -> bool:
    """Request `pidfd`-anchored shutdown from a surviving `assistant_gate` over `.sock`.

    Verifies `SO_PEERCRED` (`peer_uid == os.getuid()`, `peer_pid == runner_pgid`,
    and `/proc/<peer_pid>/stat` `starttime == runner_birth_id`) before writing
    `"SHUTDOWN\\n"`. Never sends external numeric `killpg`. Returns `True` iff
    the authenticated gate replied `"GONE"`.
    """
    try:
        st = os.lstat(sock_path)
    except FileNotFoundError:
        return False
    except OSError:
        return False
    if (st.st_mode & 0o170000) != 0o140000:  # S_IFSOCK
        return False

    try:
        addr = _open_socket_dir_addr(sock_path, create_dir=False)
    except OSError:
        return False

    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as cli:
            cli.settimeout(timeout_sec)
            try:
                cli.connect(addr.connect_path)
            except OSError:
                return False

            try:
                ucred_fmt = "iii"
                raw_cred = cli.getsockopt(
                    socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize(ucred_fmt)
                )
                peer_pid, peer_uid, _ = struct.unpack(ucred_fmt, raw_cred)
                if peer_uid != os.getuid() or peer_pid != runner_pgid:
                    return False
                peer_stat = read_proc_stat(peer_pid)
                if peer_stat is None or peer_stat.starttime != str(runner_birth_id):
                    return False

                cli.sendall(b"SHUTDOWN\n")
            except (OSError, ValueError):
                return False
            buf = b""
            deadline = time.monotonic() + timeout_sec
            while b"\n" not in buf and len(buf) < 256:
                rem = deadline - time.monotonic()
                if rem <= 0:
                    break
                cli.settimeout(rem)
                try:
                    chunk = cli.recv(64)
                except OSError:
                    break
                if not chunk:
                    break
                buf += chunk
            return buf.strip() == b"GONE"
    finally:
        addr.close()


# ==================== Subreaper Gate Process Internals ====================


def _set_child_subreaper() -> None:
    """Enable `PR_SET_CHILD_SUBREAPER` on Linux so double-forked descendants reparent here."""
    if not sys.platform.startswith("linux"):
        return
    libc = ctypes.CDLL(None, use_errno=True)
    rc = libc.prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0)
    if rc != 0:
        err = ctypes.get_errno()
        raise OSError(err, os.strerror(err), "prctl(PR_SET_CHILD_SUBREAPER)")


def _safe_write_status(status_w: int, obj: dict) -> None:
    """Best-effort write of a JSON status line; ignores `BrokenPipeError`."""
    if status_w < 0:
        return
    line = (json.dumps(obj, separators=(",", ":")) + "\n").encode("utf-8")
    try:
        view = memoryview(line)
        sent = 0
        while sent < len(view):
            sent += os.write(status_w, view[sent:])
    except (BrokenPipeError, OSError):
        pass


def _iter_proc_pids() -> list[int]:
    pids: list[int] = []
    try:
        for name in os.listdir("/proc"):
            if name.isdigit():
                pids.append(int(name))
    except OSError:
        pass
    return pids


def _has_other_group_or_child_members(gate_pid: int, gate_birth_int: int) -> bool:
    """True if any non-self process in `/proc` still belongs to our group or subreaper."""
    for pid in _iter_proc_pids():
        if pid == gate_pid:
            continue
        try:
            st = read_proc_stat(pid)
        except (PermissionError, OSError, ValueError):
            continue
        if st is None or st.state == "Z":
            continue
        try:
            st_birth = int(st.starttime)
        except ValueError:
            continue
        if (st.pgrp == gate_pid or st.ppid == gate_pid) and st_birth >= gate_birth_int:
            return True
    return False


def pidfd_signal_members(gate_pid: int, gate_birth_id: str, sig: int) -> int:
    """Send `sig` via `pidfd_open` + post-open `/proc` revalidation + `pidfd_send_signal`.

    Never signals `gate_pid` itself and never calls raw `os.kill(pid, sig)`, so a
    member PID that exits and recycles mid-scan cannot be signalled.
    """
    gate_birth_int = int(gate_birth_id)
    signalled = 0
    for member_pid in _iter_proc_pids():
        if member_pid == gate_pid:
            continue
        try:
            pre = read_proc_stat(member_pid)
        except (PermissionError, OSError, ValueError):
            continue
        if pre is None or pre.state == "Z":
            continue
        if pre.pgrp != gate_pid and pre.ppid != gate_pid:
            continue

        try:
            pidfd = os.pidfd_open(member_pid, 0)
        except (ProcessLookupError, PermissionError, OSError):
            continue

        try:
            try:
                post = read_proc_stat(member_pid)
            except (PermissionError, OSError, ValueError):
                continue
            if post is None:
                continue
            try:
                post_birth = int(post.starttime)
            except ValueError:
                continue
            if (post.pgrp == gate_pid or post.ppid == gate_pid) and post_birth >= gate_birth_int:
                try:
                    signal.pidfd_send_signal(pidfd, sig)
                    signalled += 1
                except (ProcessLookupError, PermissionError, OSError):
                    pass
        finally:
            try:
                os.close(pidfd)
            except OSError:
                pass
    return signalled


def _build_clean_cli_env() -> dict[str, str]:
    """Strip internal gate `PYTHONPATH` bootstrap before launching the CLI child."""
    env = os.environ.copy()
    if CLEAN_PYTHONPATH_ENV in env:
        orig = env.pop(CLEAN_PYTHONPATH_ENV)
        if orig == UNSET_PYTHONPATH_SENTINEL:
            env.pop("PYTHONPATH", None)
        else:
            env["PYTHONPATH"] = orig
    return env


def _accept_shutdown_client(
    listener: socket.socket,
    waiting_clients: list[socket.socket],
) -> bool:
    """Accept pending `.sock` client(s); return True if `"SHUTDOWN"` was requested."""
    got_shutdown = False
    ucred_fmt = "iii"
    my_uid = os.getuid()
    while True:
        try:
            conn, _ = listener.accept()
        except BlockingIOError:
            break
        except OSError:
            break

        os.set_inheritable(conn.fileno(), False)
        try:
            raw_cred = conn.getsockopt(
                socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize(ucred_fmt)
            )
            _, peer_uid, _ = struct.unpack(ucred_fmt, raw_cred)
            if peer_uid != my_uid:
                conn.close()
                continue
            conn.settimeout(0.25)
            data = conn.recv(64)
            if data.strip() == b"SHUTDOWN":
                conn.setblocking(False)
                waiting_clients.append(conn)
                got_shutdown = True
            else:
                conn.close()
        except OSError:
            try:
                conn.close()
            except OSError:
                pass
    return got_shutdown


def _drained_leaf_for_sock_name(sock_name: str) -> str:
    base = sock_name[:-5] if sock_name.endswith(".sock") else sock_name
    return f"{base}.drained"


def _write_drained_receipt_fd(
    dir_fd: int,
    sock_name: str,
    *,
    pgid: int,
    birth_id: str,
    boot_id: str,
) -> None:
    """Atomically publish `<attempt_id>.drained` inside `dir_fd` after confirmed drain."""
    leaf = _drained_leaf_for_sock_name(sock_name)
    tmp_name = f".drain_{uuid.uuid4().hex}.tmp"
    payload = (
        json.dumps(
            {"pgid": int(pgid), "birth_id": str(birth_id), "boot_id": str(boot_id)},
            separators=(",", ":"),
        )
        + "\n"
    ).encode("utf-8")
    fd = os.open(
        tmp_name,
        os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
        0o600,
        dir_fd=dir_fd,
    )
    try:
        os.fchmod(fd, 0o600)
        os.write(fd, payload)
        os.fsync(fd)
    except BaseException:
        os.close(fd)
        try:
            os.unlink(tmp_name, dir_fd=dir_fd)
        except OSError:
            pass
        raise
    os.close(fd)
    try:
        os.replace(tmp_name, leaf, src_dir_fd=dir_fd, dst_dir_fd=dir_fd)
    except BaseException:
        try:
            os.unlink(tmp_name, dir_fd=dir_fd)
        except OSError:
            pass
        raise


def verify_gate_drained_receipt(
    sock_path: Path | str,
    *,
    pgid: int,
    birth_id: str,
    boot_id: str,
) -> bool:
    """Verify positive subreaper descendant-drain receipt `<attempt_id>.drained`."""
    try:
        addr = _open_socket_dir_addr(Path(sock_path), create_dir=False)
    except (FileNotFoundError, OSError):
        return False
    try:
        leaf = _drained_leaf_for_sock_name(addr.sock_name)
        fd = os.open(
            leaf,
            os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
            dir_fd=addr.dir_fd,
        )
        try:
            st = os.fstat(fd)
            if not stat.S_ISREG(st.st_mode) or st.st_size > 4096:
                return False
            raw = os.read(fd, 4096)
        finally:
            os.close(fd)
        obj = json.loads(raw.decode("utf-8"))
        if not isinstance(obj, dict):
            return False
        return (
            obj.get("pgid") == int(pgid)
            and obj.get("birth_id") == str(birth_id)
            and obj.get("boot_id") == str(boot_id).strip().lower()
        )
    except (OSError, UnicodeDecodeError, ValueError):
        return False
    finally:
        addr.close()


def unlink_gate_drained_receipt(sock_path: Path | str) -> None:
    """Remove `<attempt_id>.drained` via `O_DIRECTORY | O_NOFOLLOW` `dir_fd`."""
    try:
        addr = _open_socket_dir_addr(Path(sock_path), create_dir=False)
    except FileNotFoundError:
        return
    try:
        leaf = _drained_leaf_for_sock_name(addr.sock_name)
        try:
            os.unlink(leaf, dir_fd=addr.dir_fd)
        except FileNotFoundError:
            pass
    finally:
        addr.close()


def _reply_and_cleanup(
    waiting_clients: list[socket.socket],
    listener: socket.socket | None,
    addr: _DirFdSocketAddr | None,
    status_w: int,
    *,
    drained_confirmed: bool,
    pgid: int = 0,
    birth_id: str = "",
    boot_id: str = "",
) -> None:
    if listener is not None:
        try:
            listener.close()
        except OSError:
            pass

    if addr is not None and addr.dir_fd >= 0:
        if drained_confirmed and pgid > 0 and birth_id and boot_id:
            try:
                _write_drained_receipt_fd(
                    addr.dir_fd,
                    addr.sock_name,
                    pgid=pgid,
                    birth_id=birth_id,
                    boot_id=boot_id,
                )
            except OSError:
                drained_confirmed = False
        try:
            os.unlink(addr.sock_name, dir_fd=addr.dir_fd)
        except OSError:
            pass
        addr.close()

    if status_w >= 0:
        try:
            os.close(status_w)
        except OSError:
            pass

    for conn in waiting_clients:
        try:
            if drained_confirmed:
                conn.setblocking(True)
                conn.settimeout(0.2)
                conn.sendall(b"GONE\n")
        except OSError:
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass
    waiting_clients.clear()


def run_gate_main(argv: list[str]) -> int:
    """Entrypoint: `<gate_r> <status_w> <sock_path> <cli_bin> [cli_argv...]`."""
    if len(argv) < 4:
        sys.stderr.write("Usage: assistant_gate <gate_r> <status_w> <sock_path> <cli_bin> [args...]\n")
        return 2

    gate_r = int(argv[0])
    status_w = int(argv[1])
    sock_path = Path(argv[2])
    cli_bin = argv[3]
    cli_argv = argv[4:]

    os.set_inheritable(gate_r, False)
    os.set_inheritable(status_w, False)
    signal.signal(signal.SIGPIPE, signal.SIG_IGN)
    _set_child_subreaper()

    my_pid = os.getpid()
    my_stat = read_proc_stat(my_pid)
    if my_stat is None:
        raise RuntimeError("Unable to read own /proc/self/stat")
    my_birth_id = my_stat.starttime
    my_birth_int = int(my_birth_id)
    my_boot_id = get_boot_id()

    wakeup_r, wakeup_w = os.pipe()
    os.set_inheritable(wakeup_r, False)
    os.set_inheritable(wakeup_w, False)
    os.set_blocking(wakeup_r, False)
    os.set_blocking(wakeup_w, False)

    term_received = [False]

    def _on_sigterm(signum, frame):
        term_received[0] = True

    def _on_sigchld(signum, frame):
        pass

    signal.signal(signal.SIGTERM, _on_sigterm)
    signal.signal(signal.SIGCHLD, _on_sigchld)
    signal.set_wakeup_fd(wakeup_w, warn_on_full_buffer=False)

    addr: _DirFdSocketAddr | None = None
    listener: socket.socket | None = None
    waiting_clients: list[socket.socket] = []
    sel = selectors.DefaultSelector()

    try:
        addr = _open_socket_dir_addr(sock_path, create_dir=True)
        for stale_leaf in (addr.sock_name, _drained_leaf_for_sock_name(addr.sock_name)):
            try:
                os.unlink(stale_leaf, dir_fd=addr.dir_fd)
            except FileNotFoundError:
                pass

        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        os.set_inheritable(listener.fileno(), False)
        old_umask = os.umask(0o177)
        try:
            listener.bind(addr.connect_path)
        finally:
            os.umask(old_umask)
        listener.listen(4)
        listener.setblocking(False)

        _safe_write_status(
            status_w,
            {"event": "gate_ready", "pgid": my_pid, "birth_id": my_birth_id},
        )

        # Phase 1: block on gate_r until released with b"1" (or closed / shutdown).
        os.set_blocking(gate_r, False)
        sel.register(wakeup_r, selectors.EVENT_READ, "wakeup")
        sel.register(listener, selectors.EVENT_READ, "sock")
        sel.register(gate_r, selectors.EVENT_READ, "gate")

        release_token = b""
        pre_shutdown = False
        while True:
            if term_received[0]:
                pre_shutdown = True
                break
            events = sel.select(timeout=0.5)
            gate_ready_to_read = False
            for key, _ in events:
                if key.data == "wakeup":
                    try:
                        while os.read(wakeup_r, 256):
                            pass
                    except BlockingIOError:
                        pass
                elif key.data == "sock":
                    if _accept_shutdown_client(listener, waiting_clients):
                        pre_shutdown = True
                elif key.data == "gate":
                    gate_ready_to_read = True

            if pre_shutdown:
                break
            if gate_ready_to_read:
                try:
                    release_token = os.read(gate_r, 1)
                    break
                except BlockingIOError:
                    continue

        sel.unregister(gate_r)
        try:
            os.close(gate_r)
        except OSError:
            pass
        gate_r = -1

        if pre_shutdown or term_received[0] or release_token != b"1":
            _reply_and_cleanup(
                waiting_clients,
                listener,
                addr,
                status_w,
                drained_confirmed=True,
                pgid=my_pid,
                birth_id=my_birth_id,
                boot_id=my_boot_id,
            )
            status_w = -1
            listener = None
            addr = None
            return 0

        # Phase 2: spawn CLI child in our process group with close_fds=True.
        cli_env = _build_clean_cli_env()
        try:
            cli_proc = subprocess.Popen([cli_bin, *cli_argv], env=cli_env, close_fds=True)
        except OSError as exc:
            _safe_write_status(
                status_w,
                {"event": "cli_exit", "cli_returncode": 127, "error": str(exc)},
            )
            _reply_and_cleanup(
                waiting_clients,
                listener,
                addr,
                status_w,
                drained_confirmed=True,
                pgid=my_pid,
                birth_id=my_birth_id,
                boot_id=my_boot_id,
            )
            status_w = -1
            listener = None
            addr = None
            return 127

        cli_pid = cli_proc.pid
        cli_exit_sent = False
        all_children_reaped = False
        shutdown_started_at: float | None = None

        while True:
            if term_received[0] and shutdown_started_at is None:
                shutdown_started_at = time.monotonic()
                pidfd_signal_members(my_pid, my_birth_id, signal.SIGTERM)

            # Reap any exited children (direct CLI and reparented subreaper grandchildren).
            while True:
                try:
                    wpid, wstatus = os.waitpid(-1, os.WNOHANG)
                except ChildProcessError:
                    all_children_reaped = True
                    break
                if wpid == 0:
                    all_children_reaped = False
                    break
                if wpid == cli_pid and not cli_exit_sent:
                    cli_exit_sent = True
                    rc = os.waitstatus_to_exitcode(wstatus)
                    _safe_write_status(
                        status_w,
                        {"event": "cli_exit", "cli_returncode": rc},
                    )
                    try:
                        os.close(status_w)
                    except OSError:
                        pass
                    status_w = -1

            if all_children_reaped and not _has_other_group_or_child_members(my_pid, my_birth_int):
                if not cli_exit_sent:
                    cli_exit_sent = True
                    _safe_write_status(status_w, {"event": "cli_exit", "cli_returncode": 0})
                _reply_and_cleanup(
                    waiting_clients,
                    listener,
                    addr,
                    status_w,
                    drained_confirmed=True,
                    pgid=my_pid,
                    birth_id=my_birth_id,
                    boot_id=my_boot_id,
                )
                status_w = -1
                listener = None
                addr = None
                return 0

            # Once the direct CLI leader has exited, automatically sweep any
            # lingering background / setsid descendants so the subreaper drains.
            if cli_exit_sent and shutdown_started_at is None:
                shutdown_started_at = time.monotonic()
                pidfd_signal_members(my_pid, my_birth_id, signal.SIGTERM)

            if shutdown_started_at is not None:
                if time.monotonic() - shutdown_started_at >= SIGTERM_ESCALATE_SEC:
                    pidfd_signal_members(my_pid, my_birth_id, signal.SIGKILL)
                else:
                    pidfd_signal_members(my_pid, my_birth_id, signal.SIGTERM)

            timeout = 0.05 if (shutdown_started_at is not None or cli_exit_sent) else 0.25
            events = sel.select(timeout=timeout)
            for key, _ in events:
                if key.data == "wakeup":
                    try:
                        while os.read(wakeup_r, 256):
                            pass
                    except BlockingIOError:
                        pass
                elif key.data == "sock":
                    if _accept_shutdown_client(listener, waiting_clients):
                        if shutdown_started_at is None:
                            shutdown_started_at = time.monotonic()
                        pidfd_signal_members(my_pid, my_birth_id, signal.SIGTERM)
    finally:
        if gate_r >= 0:
            try:
                os.close(gate_r)
            except OSError:
                pass
        try:
            sel.close()
        except OSError:
            pass
        try:
            signal.set_wakeup_fd(-1)
        except (ValueError, OSError):
            pass
        for fd in (wakeup_r, wakeup_w):
            try:
                os.close(fd)
            except OSError:
                pass
        _reply_and_cleanup(
            waiting_clients,
            listener,
            addr,
            status_w,
            drained_confirmed=False,
        )


if __name__ == "__main__":
    fcntl.fcntl(sys.stderr.fileno(), fcntl.F_GETFD)  # touch fcntl import cleanly
    sys.exit(run_gate_main(sys.argv[1:]))
