"""CLI adapters, MCP isolation, two-phase `agy` sync-back, and prompt contracts.

Implements:
- Canonical `VETTED_MCP_SERVERS` builder and per-provider MCP/hook isolation
  for `agy`, `claude`, and `codex`.
- Isolated `HOME=<data_dir>/agy_home` and `.git`-ceilinged
  `cwd=<data_dir>/agy_workspace` preparation, preflight verification, and
  `dir_fd` + `O_NOFOLLOW` ancestor-walked two-phase `*.md` sync-back.
- Normalized NDJSON stream parsers across `agy`, `claude`, and `codex`.
- CommonMark AST `[proposal]` detection and stripping via `markdown-it-py`.
- Prompt composition (`<assistant_contract>`, `<turn_context>`,
  `<state_inspection_guard>`, `proposal_snapshot_text`, newest-first `/fork`
  history trimming, and `96 KiB` `--print=<prompt>` UTF-8 byte enforcement).
"""
from __future__ import annotations

import errno
import hashlib
import json
import os
import re
import shutil
import stat
import sys
import tempfile
import threading
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone, tzinfo
from pathlib import Path
from typing import Any

from markdown_it import MarkdownIt

from config import PROJECT_ROOT

MAX_PRINT_ARG_BYTES = 98_304  # 96 KiB ceiling on `--print=<prompt>` UTF-8 bytes
FORBIDDEN_WORKSPACE_CONFIG_FILES: frozenset[str] = frozenset(
    {"hooks.json", "mcp_config.json", "plugins.json", "plugin.json", ".mcp.json"}
)

_MD_COMMONMARK = MarkdownIt("commonmark")


class CliTurnError(RuntimeError):
    """Raised when a CLI emits an error result or exits without a terminal result."""


class AgyPreflightError(RuntimeError):
    """Raised before gate release if `agy_home` or `agy_workspace` isolation fails."""


class AgySyncConflictError(RuntimeError):
    """Raised during Phase 1/2 `agy` `*.md` sync-back when a conflict or symlink is found."""


class PromptTooLargeError(ValueError):
    """Raised when mandatory prompt content exceeds the 96 KiB `--print=` ceiling."""


# ==================== Workspace & Vetted MCP Registry ====================


def resolve_llm_dir() -> Path:
    """Resolve coaching source workspace without following a root symlink leaf:
    `ASSISTANT_LLM_DIR` > `ANALYSIS_LLM_DIR` > `.llm-dir` > `PROJECT_ROOT.parent`.
    """
    for env_key in ("ASSISTANT_LLM_DIR", "ANALYSIS_LLM_DIR"):
        val = os.environ.get(env_key, "").strip()
        if val:
            return Path(os.path.abspath(os.path.expanduser(val)))
    dot_file = PROJECT_ROOT / ".llm-dir"
    if dot_file.is_file():
        raw = dot_file.read_text(encoding="utf-8").strip()
        if raw:
            return Path(os.path.abspath(os.path.expanduser(raw)))
    return Path(os.path.abspath(str(PROJECT_ROOT.parent)))


COACH_READ_ONLY_ENV_VAR = "COACH_MCP_READ_ONLY"


def build_vetted_mcp_servers(
    *,
    coach_db_path: Path,
    journal_db_path: Path,
    hr_db_path: Path,
    coach_read_only: bool,
    external_mcp_servers: dict[str, dict[str, Any]] | None = None,
) -> dict[str, dict[str, Any]]:
    """Construct canonical `VETTED_MCP_SERVERS` map for all three CLI adapters.

    `coach_read_only` adds `COACH_MCP_READ_ONLY=1` to the `coach-localdb` env
    (omitted, never `"0"`, when false).

    Uses `os.path.abspath(sys.executable)` rather than `.resolve()` so virtualenv
    `bin/python` symlinks stay intact and keep `pyvenv.cfg` / `fastmcp` active.
    """
    python_bin = os.path.abspath(sys.executable)
    mcp_cwd = str((PROJECT_ROOT / "mcp_servers").resolve())
    coach_resolved = str(Path(coach_db_path).resolve())
    journal_resolved = str(Path(journal_db_path).resolve())
    hr_resolved = str(Path(hr_db_path).resolve())

    registry: dict[str, dict[str, Any]] = {
        "coach-localdb": {
            "command": python_bin,
            "args": ["-m", "coach_mcp"],
            "cwd": mcp_cwd,
            "env": {
                "PYTHONPATH": mcp_cwd,
                "COACH_DB_PATH": coach_resolved,
            },
        },
        "journal-localdb": {
            "command": python_bin,
            "args": ["-m", "journal_mcp"],
            "cwd": mcp_cwd,
            "env": {
                "PYTHONPATH": mcp_cwd,
                "JOURNAL_DB_PATH": journal_resolved,
            },
        },
        "hr-localdb": {
            "command": python_bin,
            "args": ["-m", "hr_mcp"],
            "cwd": mcp_cwd,
            "env": {
                "PYTHONPATH": mcp_cwd,
                "HR_DB_PATH": hr_resolved,
            },
        },
    }
    if coach_read_only:
        registry["coach-localdb"]["env"][COACH_READ_ONLY_ENV_VAR] = "1"
    if external_mcp_servers:
        for name, spec in external_mcp_servers.items():
            if name in registry:
                continue
            entry: dict[str, Any] = {
                "command": str(spec["command"]),
                "args": list(spec.get("args", [])),
            }
            if spec.get("cwd"):
                entry["cwd"] = str(spec["cwd"])
            if spec.get("env"):
                entry["env"] = {str(k): str(v) for k, v in spec["env"].items()}
            registry[name] = entry
    return registry


def format_mcp_config_dict(vetted_mcp_servers: dict[str, dict[str, Any]]) -> dict[str, Any]:
    """Build standard `{"mcpServers": ...}` JSON payload for `agy` and `claude`."""
    servers: dict[str, Any] = {}
    for name, spec in vetted_mcp_servers.items():
        entry: dict[str, Any] = {
            "command": spec["command"],
            "args": list(spec.get("args", [])),
        }
        if spec.get("cwd"):
            entry["cwd"] = spec["cwd"]
        if spec.get("env"):
            entry["env"] = dict(spec["env"])
        servers[name] = entry
    return {"mcpServers": servers}


def _toml_quote(s: str) -> str:
    out = ['"']
    for ch in s:
        code = ord(ch)
        if ch == "\\":
            out.append("\\\\")
        elif ch == '"':
            out.append('\\"')
        elif ch == "\b":
            out.append("\\b")
        elif ch == "\t":
            out.append("\\t")
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\f":
            out.append("\\f")
        elif ch == "\r":
            out.append("\\r")
        elif code < 0x20 or code == 0x7F:
            out.append(f"\\u{code:04x}")
        else:
            out.append(ch)
    out.append('"')
    return "".join(out)


def format_codex_mcp_toml(vetted_mcp_servers: dict[str, dict[str, Any]]) -> str:
    """Format `VETTED_MCP_SERVERS` as a strict inline TOML table for `codex -c`."""
    entries: list[str] = []
    for name, spec in vetted_mcp_servers.items():
        fields: list[str] = [f"command = {_toml_quote(spec['command'])}"]
        args_toml = ", ".join(_toml_quote(a) for a in spec.get("args", []))
        fields.append(f"args = [{args_toml}]")
        if spec.get("cwd"):
            fields.append(f"cwd = {_toml_quote(spec['cwd'])}")
        env_map = spec.get("env") or {}
        if env_map:
            env_pairs = ", ".join(
                f"{_toml_quote(k)} = {_toml_quote(v)}" for k, v in env_map.items()
            )
            fields.append(f"env = {{ {env_pairs} }}")
        entries.append(f"{_toml_quote(name)} = {{ {', '.join(fields)} }}")
    return "{ " + ", ".join(entries) + " }"


# ==================== Low-Level `O_NOFOLLOW` / `dir_fd` Helpers ====================


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _atomic_write_nofollow(dst: Path, content: bytes, mode: int = 0o600) -> None:
    """Atomically write `dst` (refusing symlinks on parent directory and target)."""
    parent = dst.parent
    parent.mkdir(parents=True, exist_ok=True)
    if os.path.islink(parent):
        raise AgyPreflightError(f"Symlink parent directory forbidden: {parent}")
    if os.path.islink(dst):
        raise AgyPreflightError(f"Symlink target file forbidden: {dst}")

    fd, tmp_path = tempfile.mkstemp(prefix=f".{dst.name}.", suffix=".tmp", dir=str(parent))
    try:
        os.fchmod(fd, mode)
        view = memoryview(content)
        sent = 0
        while sent < len(view):
            sent += os.write(fd, view[sent:])
        os.fsync(fd)
    except BaseException:
        os.close(fd)
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        raise
    os.close(fd)
    try:
        os.replace(tmp_path, dst)
    except BaseException:
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        raise


def _read_regular_file_nofollow(path: Path, max_bytes: int = 16 * 1024 * 1024) -> bytes:
    """Read a regular file with `O_NOFOLLOW | O_NONBLOCK`, rejecting symlinks, FIFOs, or missing files."""
    try:
        fd = os.open(str(path), os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except OSError as exc:
        raise AgyPreflightError(f"Failed to open required file {path}: {exc}") from exc
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise AgyPreflightError(f"Not a regular file: {path}")
        if st.st_size > max_bytes:
            raise AgyPreflightError(f"File exceeds size limit ({max_bytes}B): {path}")
        chunks: list[bytes] = []
        total = 0
        while True:
            chunk = os.read(fd, 65536)
            if not chunk:
                break
            total += len(chunk)
            if total > max_bytes:
                raise AgyPreflightError(f"File exceeded size limit ({max_bytes}B): {path}")
            chunks.append(chunk)
        return b"".join(chunks)
    finally:
        os.close(fd)


def _open_or_create_dir_0700_nofollow(path: Path) -> int:
    """Create `path` if absent and return an open `O_DIRECTORY | O_NOFOLLOW` FD with `0700` mode."""
    if os.path.islink(path):
        raise AgyPreflightError(f"Symlink directory forbidden: {path}")
    path.parent.mkdir(parents=True, exist_ok=True)
    if os.path.islink(path.parent):
        raise AgyPreflightError(f"Symlink parent directory forbidden: {path.parent}")
    try:
        os.mkdir(path, 0o700)
    except FileExistsError:
        pass
    except OSError as exc:
        raise AgyPreflightError(f"Failed creating directory {path}: {exc}") from exc
    try:
        dir_fd = os.open(str(path), os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    except OSError as exc:
        raise AgyPreflightError(f"Expected real directory, found invalid path {path}: {exc}") from exc
    try:
        st = os.fstat(dir_fd)
        if not stat.S_ISDIR(st.st_mode):
            raise AgyPreflightError(f"Path is not a directory: {path}")
        os.fchmod(dir_fd, 0o700)
        return dir_fd
    except BaseException:
        os.close(dir_fd)
        raise


def _ensure_dir_0700_nofollow(path: Path) -> None:
    dir_fd = _open_or_create_dir_0700_nofollow(path)
    os.close(dir_fd)


def _scandir_sorted_names(dir_fd: int) -> list[str]:
    """List sorted entry names from `dir_fd` without leaking duplicated FDs."""
    dup_fd = os.dup(dir_fd)
    try:
        with os.scandir(dup_fd) as it:
            return sorted(e.name for e in it)
    finally:
        try:
            os.close(dup_fd)
        except OSError:
            pass


# ==================== `agy` Isolated Discovery & Two-Phase Sync-Back ====================


def _get_agy_source_cli_dir() -> Path:
    override = os.environ.get("ASSISTANT_AGY_SOURCE_HOME", "").strip()
    base = Path(override) if override else Path.home()
    return base / ".gemini" / "antigravity-cli"


def _is_allowed_mirror_relpath(parts: tuple[str, ...]) -> bool:
    """True iff `parts` is an allowed text/skill path in `agy_workspace`."""
    if not parts:
        return False
    leaf = parts[-1]
    if leaf in FORBIDDEN_WORKSPACE_CONFIG_FILES:
        return False

    # Top-level *.md (excluding dotfiles)
    if len(parts) == 1:
        return not leaf.startswith(".") and leaf.endswith(".md")

    top = parts[0]
    if top == "plans":
        return (
            all(not p.startswith(".") for p in parts[1:])
            and leaf.endswith(".md")
        )
    if top == "skills":
        return all(not p.startswith(".") for p in parts[1:])
    if top == ".agents" and len(parts) >= 3:
        sub = parts[1]
        if sub == "rules" and len(parts) == 3:
            return not leaf.startswith(".") and leaf.endswith(".md")
        if sub == "skills":
            return all(not p.startswith(".") for p in parts[2:])
    return False


def _is_syncback_plan_md_relpath(parts: tuple[str, ...]) -> bool:
    """True iff `parts` is within `agy` `Apply` sync-back scope (`*.md` or `plans/**/*.md`)."""
    if not parts:
        return False
    if any(p.startswith(".") for p in parts):
        return False
    leaf = parts[-1]
    if not leaf.endswith(".md") or leaf in FORBIDDEN_WORKSPACE_CONFIG_FILES:
        return False
    if len(parts) == 1:
        return True
    return parts[0] == "plans"


def _clear_dir_children_fd(dir_fd: int) -> None:
    """Recursively remove all entries inside `dir_fd` using only `dir_fd` + `O_NOFOLLOW`."""
    for name in _scandir_sorted_names(dir_fd):
        if name in (".", ".."):
            continue
        try:
            st = os.stat(name, dir_fd=dir_fd, follow_symlinks=False)
        except FileNotFoundError:
            continue
        if stat.S_ISDIR(st.st_mode) and not stat.S_ISLNK(st.st_mode):
            sub_fd = os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=dir_fd)
            try:
                _clear_dir_children_fd(sub_fd)
            finally:
                os.close(sub_fd)
            os.rmdir(name, dir_fd=dir_fd)
        else:
            os.unlink(name, dir_fd=dir_fd)


def _write_exclusive_leaf_fd(parent_fd: int, leaf: str, data: bytes, mode: int = 0o600) -> None:
    """Atomically write `leaf` inside `parent_fd` via `O_CREAT | O_EXCL | O_NOFOLLOW` + `os.replace`."""
    tmp_name = f".assistant_tmp_{uuid.uuid4().hex}.tmp"
    tmp_fd = os.open(
        tmp_name,
        os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
        0o600,
        dir_fd=parent_fd,
    )
    try:
        os.fchmod(tmp_fd, mode)
        view = memoryview(data)
        sent = 0
        while sent < len(view):
            sent += os.write(tmp_fd, view[sent:])
    except BaseException:
        os.close(tmp_fd)
        try:
            os.unlink(tmp_name, dir_fd=parent_fd)
        except OSError:
            pass
        raise
    os.close(tmp_fd)
    try:
        os.replace(tmp_name, leaf, src_dir_fd=parent_fd, dst_dir_fd=parent_fd)
    except BaseException:
        try:
            os.unlink(tmp_name, dir_fd=parent_fd)
        except OSError:
            pass
        raise


def _mirror_llm_dir_to_agy_workspace(
    llm_dir: Path,
    agy_workspace: Path,
    *,
    capture_baseline: bool,
    abort_event: threading.Event | None = None,
    root_identity_out: list[tuple[int, int] | None] | None = None,
) -> dict[str, str]:
    """Rebuild `<data_dir>/agy_workspace` contents in place using `dir_fd` + `O_NOFOLLOW`."""
    dst_root_fd = _open_or_create_dir_0700_nofollow(agy_workspace)
    src_root_fd = -1
    baseline_shas: dict[str, str] = {}
    try:
        _clear_dir_children_fd(dst_root_fd)
        os.fchmod(dst_root_fd, 0o700)

        # Empty .git/ ceiling stops agy's upward customization walk at agy_workspace.
        os.mkdir(".git", 0o700, dir_fd=dst_root_fd)
        git_fd = os.open(".git", os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=dst_root_fd)
        try:
            os.fchmod(git_fd, 0o700)
        finally:
            os.close(git_fd)

        try:
            src_root_fd = os.open(str(llm_dir), os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        except FileNotFoundError:
            if root_identity_out is not None:
                root_identity_out.append(None)
            return baseline_shas
        except OSError as exc:
            if exc.errno in (errno.ELOOP, errno.ENOTDIR):
                raise AgyPreflightError(
                    f"llm_dir root cannot be a symlink or non-directory: {llm_dir}"
                ) from exc
            if root_identity_out is not None:
                root_identity_out.append(None)
            return baseline_shas

        src_st = os.fstat(src_root_fd)
        if root_identity_out is not None:
            root_identity_out.append((src_st.st_dev, src_st.st_ino))

        def _ensure_dst_subdir(dir_parts: tuple[str, ...]) -> int:
            cur = os.dup(dst_root_fd)
            try:
                for part in dir_parts:
                    try:
                        os.mkdir(part, 0o700, dir_fd=cur)
                    except FileExistsError:
                        pass
                    nxt = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=cur)
                    os.close(cur)
                    cur = nxt
                return cur
            except BaseException:
                os.close(cur)
                raise

        max_mirror_file_bytes = 8 * 1024 * 1024

        def _walk_src_dir(src_fd: int, prefix: tuple[str, ...]) -> None:
            if abort_event is not None and abort_event.is_set():
                return
            for name in _scandir_sorted_names(src_fd):
                if name in (".", "..", ".git") or name in FORBIDDEN_WORKSPACE_CONFIG_FILES:
                    continue
                rel_parts = (*prefix, name)
                try:
                    st = os.stat(name, dir_fd=src_fd, follow_symlinks=False)
                except OSError:
                    continue
                if stat.S_ISLNK(st.st_mode):
                    # Never follow or copy symlinks from llm_dir into agy_workspace.
                    continue
                if stat.S_ISDIR(st.st_mode):
                    # Only descend into directories that can hold allowed mirror paths.
                    top = rel_parts[0]
                    if top not in ("plans", "skills", ".agents"):
                        continue
                    if top == ".agents" and len(rel_parts) == 2 and rel_parts[1] not in ("rules", "skills"):
                        continue
                    try:
                        child_fd = os.open(
                            name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=src_fd
                        )
                    except OSError:
                        continue
                    try:
                        _walk_src_dir(child_fd, rel_parts)
                    finally:
                        os.close(child_fd)
                elif stat.S_ISREG(st.st_mode) and _is_allowed_mirror_relpath(rel_parts):
                    if st.st_size > max_mirror_file_bytes:
                        continue
                    try:
                        f_fd = os.open(
                            name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=src_fd
                        )
                    except OSError:
                        continue
                    try:
                        f_st = os.fstat(f_fd)
                        if not stat.S_ISREG(f_st.st_mode):
                            continue
                        chunks: list[bytes] = []
                        total = 0
                        too_large = False
                        while True:
                            chunk = os.read(f_fd, 65536)
                            if not chunk:
                                break
                            total += len(chunk)
                            if total > max_mirror_file_bytes:
                                too_large = True
                                break
                            chunks.append(chunk)
                        if too_large:
                            continue
                        data = b"".join(chunks)
                    finally:
                        os.close(f_fd)

                    dst_parent_fd = _ensure_dst_subdir(rel_parts[:-1])
                    try:
                        _write_exclusive_leaf_fd(dst_parent_fd, name, data, mode=0o600)
                    finally:
                        os.close(dst_parent_fd)

                    if capture_baseline and _is_syncback_plan_md_relpath(rel_parts):
                        rel_posix = "/".join(rel_parts)
                        baseline_shas[rel_posix] = _sha256_bytes(data)

        _walk_src_dir(src_root_fd, ())
        return baseline_shas
    finally:
        if src_root_fd >= 0:
            os.close(src_root_fd)
        os.close(dst_root_fd)


def _verify_agy_environment(
    agy_home: Path,
    agy_workspace: Path,
    expected_mcp_cfg: dict[str, Any],
) -> None:
    """Verify `agy_home` and `agy_workspace` invariants immediately before `gate_w` release."""
    mcp_file = agy_home / ".gemini" / "config" / "mcp_config.json"
    hooks_file = agy_home / ".gemini" / "config" / "hooks.json"
    plugins_dir = agy_home / ".gemini" / "config" / "plugins"
    settings_file = agy_home / ".gemini" / "antigravity-cli" / "settings.json"

    if json.loads(_read_regular_file_nofollow(mcp_file).decode("utf-8")) != expected_mcp_cfg:
        raise AgyPreflightError("agy_home mcp_config.json failed preflight verification")
    if json.loads(_read_regular_file_nofollow(hooks_file).decode("utf-8")) != {}:
        raise AgyPreflightError("agy_home hooks.json failed preflight verification")
    if json.loads(_read_regular_file_nofollow(settings_file).decode("utf-8")) != {}:
        raise AgyPreflightError("agy_home settings.json failed preflight verification")
    if os.path.islink(plugins_dir) or not plugins_dir.is_dir() or any(plugins_dir.iterdir()):
        raise AgyPreflightError("agy_home plugins/ directory is non-empty or a symlink")

    git_dir = agy_workspace / ".git"
    if os.path.islink(git_dir) or not git_dir.is_dir() or any(git_dir.iterdir()):
        raise AgyPreflightError("agy_workspace .git ceiling directory is missing or non-empty")

    for root, dirnames, filenames in os.walk(agy_workspace, followlinks=False):
        root_p = Path(root)
        for d in dirnames:
            dp = root_p / d
            if os.path.islink(dp):
                raise AgyPreflightError(f"Symlink directory detected in agy_workspace: {dp}")
        for fn in filenames:
            if fn in FORBIDDEN_WORKSPACE_CONFIG_FILES:
                raise AgyPreflightError(f"Forbidden config file detected in agy_workspace: {fn}")
            fp = root_p / fn
            if os.path.islink(fp):
                raise AgyPreflightError(f"Symlink file detected in agy_workspace: {fp}")


def prepare_agy_environment(
    *,
    data_dir: Path,
    llm_dir: Path,
    vetted_mcp_servers: dict[str, dict[str, Any]],
    action: str,
    abort_event: threading.Event | None = None,
    root_identity_out: list[tuple[int, int] | None] | None = None,
) -> tuple[Path, Path, dict[str, str]]:
    """Prepare and verify `<data_dir>/agy_home` and `<data_dir>/agy_workspace`.

    Returns `(agy_home, agy_workspace, baseline_md_shas)`.
    """
    agy_home = data_dir / "agy_home"
    agy_workspace = data_dir / "agy_workspace"
    _ensure_dir_0700_nofollow(agy_home)
    _ensure_dir_0700_nofollow(agy_home / ".gemini")
    config_dir = agy_home / ".gemini" / "config"
    _ensure_dir_0700_nofollow(config_dir)
    plugins_dir = config_dir / "plugins"
    if plugins_dir.exists() or os.path.islink(plugins_dir):
        if os.path.islink(plugins_dir) or not plugins_dir.is_dir():
            plugins_dir.unlink()
        else:
            shutil.rmtree(plugins_dir)
    _ensure_dir_0700_nofollow(plugins_dir)

    cli_dir = agy_home / ".gemini" / "antigravity-cli"
    _ensure_dir_0700_nofollow(cli_dir)
    _ensure_dir_0700_nofollow(cli_dir / "conversations")
    _ensure_dir_0700_nofollow(cli_dir / "brain")

    mcp_payload = format_mcp_config_dict(vetted_mcp_servers)
    _atomic_write_nofollow(
        config_dir / "mcp_config.json",
        (json.dumps(mcp_payload, indent=2) + "\n").encode("utf-8"),
        mode=0o600,
    )
    _atomic_write_nofollow(config_dir / "hooks.json", b"{}\n", mode=0o600)
    _atomic_write_nofollow(cli_dir / "settings.json", b"{}\n", mode=0o600)

    src_cli_dir = _get_agy_source_cli_dir()
    for auth_name in ("antigravity-oauth-token", "installation_id"):
        src_auth = src_cli_dir / auth_name
        raw_bytes = _read_regular_file_nofollow(src_auth, max_bytes=256 * 1024)
        _atomic_write_nofollow(cli_dir / auth_name, raw_bytes, mode=0o600)

    src_builtin = src_cli_dir / "builtin"
    dst_builtin = cli_dir / "builtin"
    if os.path.lexists(dst_builtin):
        if os.path.islink(dst_builtin) or dst_builtin.is_file():
            dst_builtin.unlink()
        else:
            shutil.rmtree(dst_builtin)
    if src_builtin.exists() and src_builtin.is_dir():
        os.symlink(str(src_builtin.resolve()), str(dst_builtin))
    else:
        _ensure_dir_0700_nofollow(dst_builtin)

    if abort_event is not None and abort_event.is_set():
        return agy_home, agy_workspace, {}

    baseline_shas = _mirror_llm_dir_to_agy_workspace(
        llm_dir,
        agy_workspace,
        capture_baseline=(action == "apply"),
        abort_event=abort_event,
        root_identity_out=root_identity_out,
    )
    if abort_event is not None and abort_event.is_set():
        return agy_home, agy_workspace, baseline_shas

    _verify_agy_environment(agy_home, agy_workspace, mcp_payload)
    return agy_home, agy_workspace, baseline_shas


def _open_root_dir_nofollow(root: Path) -> int:
    try:
        return os.open(str(root), os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    except OSError as exc:
        raise AgySyncConflictError(f"Failed to open root directory {root}: {exc}") from exc


def _walk_ancestor_dir_fds(root_fd: int, dir_parts: tuple[str, ...], root_label: str) -> int | None:
    """Walk every ancestor component from `root_fd` with `O_DIRECTORY | O_NOFOLLOW`.

    Returns an opened `dir_fd` (always duplicated from `root_fd` when `dir_parts`
    is empty so callers unconditionally close it), returns `None` on `ENOENT`
    (intermediate directory absent), and raises `AgySyncConflictError` on `ELOOP`
    / `ENOTDIR` / any other `OSError`.
    """
    cur = os.dup(root_fd)
    try:
        for idx, part in enumerate(dir_parts):
            rel = "/".join(dir_parts[: idx + 1])
            try:
                nxt = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=cur)
            except FileNotFoundError:
                os.close(cur)
                return None
            except OSError as exc:
                raise AgySyncConflictError(
                    f"Invalid or symlink ancestor '{rel}' under {root_label}: {exc}"
                ) from exc
            os.close(cur)
            cur = nxt
        return cur
    except BaseException:
        try:
            os.close(cur)
        except OSError:
            pass
        raise


def _read_leaf_regular_nofollow_with_mode(
    parent_fd: int,
    leaf: str,
    rel_path: str,
    root_label: str,
    max_bytes: int = 16 * 1024 * 1024,
) -> tuple[bytes, int]:
    try:
        fd = os.open(leaf, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent_fd)
    except OSError as exc:
        raise AgySyncConflictError(
            f"Cannot open regular leaf '{rel_path}' under {root_label}: {exc}"
        ) from exc
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise AgySyncConflictError(
                f"Non-regular file at '{rel_path}' under {root_label}"
            )
        if st.st_size > max_bytes:
            raise AgySyncConflictError(
                f"File '{rel_path}' under {root_label} exceeds size limit"
            )
        chunks: list[bytes] = []
        total = 0
        while True:
            chunk = os.read(fd, 65536)
            if not chunk:
                break
            total += len(chunk)
            if total > max_bytes:
                raise AgySyncConflictError(
                    f"File '{rel_path}' under {root_label} exceeded size limit while reading"
                )
            chunks.append(chunk)
        return b"".join(chunks), stat.S_IMODE(st.st_mode)
    finally:
        os.close(fd)


def _read_leaf_regular_nofollow(
    parent_fd: int,
    leaf: str,
    rel_path: str,
    root_label: str,
    max_bytes: int = 16 * 1024 * 1024,
) -> bytes:
    data, _ = _read_leaf_regular_nofollow_with_mode(
        parent_fd, leaf, rel_path, root_label, max_bytes=max_bytes
    )
    return data


def _scan_workspace_plan_md_paths(ws_root_fd: int) -> set[str]:
    """Scan `agy_workspace` for top-level `*.md` and `plans/**/*.md` via `dir_fd` + `O_NOFOLLOW`."""
    found: set[str] = set()

    for name in _scandir_sorted_names(ws_root_fd):
        if name.startswith("."):
            continue
        if name.endswith(".md"):
            try:
                st = os.stat(name, dir_fd=ws_root_fd, follow_symlinks=False)
            except OSError as exc:
                raise AgySyncConflictError(f"Failed to stat '{name}' in agy_workspace: {exc}") from exc
            if not stat.S_ISREG(st.st_mode):
                raise AgySyncConflictError(f"Non-regular file or symlink '{name}' in agy_workspace")
            found.add(name)
        elif name == "plans":
            try:
                st = os.stat(name, dir_fd=ws_root_fd, follow_symlinks=False)
            except OSError as exc:
                raise AgySyncConflictError(f"Failed to stat 'plans' in agy_workspace: {exc}") from exc
            if not stat.S_ISDIR(st.st_mode):
                raise AgySyncConflictError("'plans' in agy_workspace is not a real directory")
            plans_fd = os.open("plans", os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=ws_root_fd)
            try:
                _scan_plans_subtree(plans_fd, ("plans",), found)
            finally:
                os.close(plans_fd)
    return found


def _scan_plans_subtree(dir_fd: int, prefix: tuple[str, ...], found: set[str]) -> None:
    for name in _scandir_sorted_names(dir_fd):
        if name.startswith("."):
            continue
        rel_parts = (*prefix, name)
        rel_str = "/".join(rel_parts)
        try:
            st = os.stat(name, dir_fd=dir_fd, follow_symlinks=False)
        except OSError as exc:
            raise AgySyncConflictError(f"Failed to stat '{rel_str}' in agy_workspace: {exc}") from exc
        if stat.S_ISLNK(st.st_mode):
            raise AgySyncConflictError(f"Symlink '{rel_str}' forbidden in agy_workspace")
        if stat.S_ISDIR(st.st_mode):
            sub_fd = os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=dir_fd)
            try:
                _scan_plans_subtree(sub_fd, rel_parts, found)
            finally:
                os.close(sub_fd)
        elif stat.S_ISREG(st.st_mode):
            if name.endswith(".md"):
                found.add(rel_str)


def sync_agy_workspace_markdown_to_llm_dir(
    agy_workspace: Path,
    llm_dir: Path,
    baseline_shas: dict[str, str],
    *,
    expected_dst_dev_ino: tuple[int, int] | None = None,
    dst_existed_at_start: bool | None = None,
) -> list[str]:
    """Directory-fd-confined two-phase `*.md` sync-back from `agy_workspace` to `llm_dir`.

    Phase 1 validates every modified, newly created, and deleted `*.md` path across
    both roots using `O_DIRECTORY | O_NOFOLLOW` ancestor walks before mutating any
    file in `llm_dir`. Phase 2 applies verified writes and unlinks via `dir_fd`,
    preserving existing file modes on edits and using `0o600` on newly created files.
    """
    ws_root_fd = _open_root_dir_nofollow(agy_workspace)
    try:
        if dst_existed_at_start is False:
            llm_dir.parent.mkdir(parents=True, exist_ok=True)
            parent_fd = _open_root_dir_nofollow(llm_dir.parent)
            try:
                try:
                    os.mkdir(llm_dir.name, 0o700, dir_fd=parent_fd)
                except FileExistsError as exc:
                    raise AgySyncConflictError(
                        f"llm_dir did not exist at turn start and appeared mid-turn: {llm_dir}"
                    ) from exc
                except OSError as exc:
                    raise AgySyncConflictError(
                        f"Failed creating initially-absent llm_dir {llm_dir}: {exc}"
                    ) from exc
                try:
                    dst_root_fd = os.open(
                        llm_dir.name,
                        os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                        dir_fd=parent_fd,
                    )
                except OSError as exc:
                    raise AgySyncConflictError(
                        f"Invalid newly-created llm_dir {llm_dir}: {exc}"
                    ) from exc
            finally:
                os.close(parent_fd)
        else:
            if expected_dst_dev_ino is None and not os.path.lexists(llm_dir):
                llm_dir.mkdir(parents=True, exist_ok=True)
            dst_root_fd = _open_root_dir_nofollow(llm_dir)
    except BaseException:
        os.close(ws_root_fd)
        raise

    try:
        if expected_dst_dev_ino is not None:
            dst_st = os.fstat(dst_root_fd)
            if (dst_st.st_dev, dst_st.st_ino) != expected_dst_dev_ino:
                raise AgySyncConflictError(
                    "llm_dir root directory changed mid-turn; refusing sync-back"
                )

        ws_paths = _scan_workspace_plan_md_paths(ws_root_fd)
        all_candidates = sorted(ws_paths | set(baseline_shas.keys()))

        # Phase 1: all-before-any conflict validation
        planned_ops: list[tuple[str, tuple[str, ...], bytes, int]] = []
        for rel_path in all_candidates:
            parts = tuple(rel_path.split("/"))
            if not _is_syncback_plan_md_relpath(parts):
                raise AgySyncConflictError(f"Path outside markdown sync-back scope: '{rel_path}'")
            dir_parts, leaf = parts[:-1], parts[-1]

            if rel_path in ws_paths:
                ws_parent_fd = _walk_ancestor_dir_fds(ws_root_fd, dir_parts, "agy_workspace")
                if ws_parent_fd is None:
                    raise AgySyncConflictError(f"Missing workspace parent for '{rel_path}'")
                try:
                    ws_bytes = _read_leaf_regular_nofollow(
                        ws_parent_fd, leaf, rel_path, "agy_workspace"
                    )
                finally:
                    os.close(ws_parent_fd)
                ws_sha = _sha256_bytes(ws_bytes)

                if rel_path in baseline_shas:
                    if ws_sha == baseline_shas[rel_path]:
                        continue  # Unchanged
                    # Modified existing path: destination must exist as regular file matching baseline.
                    dst_parent_fd = _walk_ancestor_dir_fds(dst_root_fd, dir_parts, "llm_dir")
                    if dst_parent_fd is None:
                        raise AgySyncConflictError(
                            f"Concurrent external deletion conflict on modified '{rel_path}'"
                        )
                    try:
                        dst_bytes, dst_mode = _read_leaf_regular_nofollow_with_mode(
                            dst_parent_fd, leaf, rel_path, "llm_dir"
                        )
                    finally:
                        os.close(dst_parent_fd)
                    if _sha256_bytes(dst_bytes) != baseline_shas[rel_path]:
                        raise AgySyncConflictError(
                            f"Concurrent external edit conflict on '{rel_path}'"
                        )
                    planned_ops.append(("write", parts, ws_bytes, dst_mode))
                else:
                    # Newly created path: intermediate ENOENT confirms absence; ELOOP/ENOTDIR conflicts.
                    dst_parent_fd = _walk_ancestor_dir_fds(dst_root_fd, dir_parts, "llm_dir")
                    if dst_parent_fd is not None:
                        try:
                            try:
                                os.stat(leaf, dir_fd=dst_parent_fd, follow_symlinks=False)
                                raise AgySyncConflictError(
                                    f"Destination '{rel_path}' already exists in llm_dir"
                                )
                            except FileNotFoundError:
                                pass
                        finally:
                            os.close(dst_parent_fd)
                    planned_ops.append(("write", parts, ws_bytes, 0o600))
            else:
                # Deleted mirrored path (rel_path in baseline_shas):
                # 1. Verify workspace-side absence with O_DIRECTORY | O_NOFOLLOW walk.
                ws_parent_fd = _walk_ancestor_dir_fds(ws_root_fd, dir_parts, "agy_workspace")
                if ws_parent_fd is not None:
                    try:
                        try:
                            os.stat(leaf, dir_fd=ws_parent_fd, follow_symlinks=False)
                            raise AgySyncConflictError(
                                f"Unexpected non-regular leaf remaining at '{rel_path}' in agy_workspace"
                            )
                        except FileNotFoundError:
                            pass
                    finally:
                        os.close(ws_parent_fd)

                # 2. Walk llm_dir with O_DIRECTORY | O_NOFOLLOW.
                dst_parent_fd = _walk_ancestor_dir_fds(dst_root_fd, dir_parts, "llm_dir")
                if dst_parent_fd is None:
                    continue  # Already deleted externally -> clean no-op
                try:
                    try:
                        st = os.stat(leaf, dir_fd=dst_parent_fd, follow_symlinks=False)
                    except FileNotFoundError:
                        continue  # Already deleted externally -> clean no-op
                    if not stat.S_ISREG(st.st_mode):
                        raise AgySyncConflictError(
                            f"Destination '{rel_path}' in llm_dir is not a regular file"
                        )
                    dst_bytes = _read_leaf_regular_nofollow(
                        dst_parent_fd, leaf, rel_path, "llm_dir"
                    )
                    if _sha256_bytes(dst_bytes) != baseline_shas[rel_path]:
                        raise AgySyncConflictError(
                            f"Concurrent external edit conflict on deleted '{rel_path}'"
                        )
                    planned_ops.append(("unlink", parts, b"", 0))
                finally:
                    os.close(dst_parent_fd)

        # Phase 2: apply verified writes and unlinks via dir_fd + O_NOFOLLOW
        changed_paths: list[str] = []
        for op, parts, content, target_mode in planned_ops:
            rel_path = "/".join(parts)
            dir_parts, leaf = parts[:-1], parts[-1]
            if op == "write":
                cur_fd = os.dup(dst_root_fd)
                try:
                    for part in dir_parts:
                        try:
                            os.mkdir(part, 0o700, dir_fd=cur_fd)
                        except FileExistsError:
                            pass
                        nxt_fd = os.open(
                            part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=cur_fd
                        )
                        os.close(cur_fd)
                        cur_fd = nxt_fd

                    tmp_name = f".assistant_sync_{uuid.uuid4().hex}.tmp"
                    tmp_fd = os.open(
                        tmp_name,
                        os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                        0o600,
                        dir_fd=cur_fd,
                    )
                    try:
                        os.fchmod(tmp_fd, target_mode)
                        view = memoryview(content)
                        sent = 0
                        while sent < len(view):
                            sent += os.write(tmp_fd, view[sent:])
                        os.fsync(tmp_fd)
                    except BaseException:
                        os.close(tmp_fd)
                        try:
                            os.unlink(tmp_name, dir_fd=cur_fd)
                        except OSError:
                            pass
                        raise
                    os.close(tmp_fd)
                    try:
                        os.replace(tmp_name, leaf, src_dir_fd=cur_fd, dst_dir_fd=cur_fd)
                    except BaseException:
                        try:
                            os.unlink(tmp_name, dir_fd=cur_fd)
                        except OSError:
                            pass
                        raise
                except OSError as exc:
                    raise AgySyncConflictError(
                        f"Failed applying markdown sync-back for '{rel_path}': {exc}"
                    ) from exc
                finally:
                    os.close(cur_fd)
                changed_paths.append(rel_path)
            elif op == "unlink":
                dst_parent_fd = _walk_ancestor_dir_fds(dst_root_fd, dir_parts, "llm_dir")
                if dst_parent_fd is not None:
                    try:
                        os.unlink(leaf, dir_fd=dst_parent_fd)
                        changed_paths.append(rel_path)
                    except FileNotFoundError:
                        pass
                    except OSError as exc:
                        raise AgySyncConflictError(
                            f"Failed unlinking '{rel_path}' during sync-back: {exc}"
                        ) from exc
                    finally:
                        os.close(dst_parent_fd)
        return changed_paths
    finally:
        os.close(ws_root_fd)
        os.close(dst_root_fd)


# ==================== CLI Invocation Builders ====================


@dataclass(frozen=True)
class PlannedCliLaunch:
    provider: str
    action: str
    cli_bin: str
    cli_argv: tuple[str, ...]
    cwd: Path
    env: dict[str, str]
    stdin_bytes: bytes | None
    agy_workspace: Path | None = None


def ensure_launch_cwd_sync(launch: PlannedCliLaunch, data_dir: Path) -> None:
    """Create and verify working directories inside the joined spawn executor worker."""
    if launch.provider == "agy":
        _ensure_dir_0700_nofollow(data_dir / "agy_home")
        _ensure_dir_0700_nofollow(launch.cwd)
    else:
        launch.cwd.mkdir(parents=True, exist_ok=True)


def plan_provider_launch(
    *,
    provider: str,
    binary_path: Path,
    model: str | None,
    action: str,
    provider_session_id: str | None,
    prompt: str,
    data_dir: Path,
    llm_dir: Path,
    vetted_mcp_servers: dict[str, dict[str, Any]],
) -> PlannedCliLaunch:
    """Pure computation of CLI argv/env/cwd/stdin (no filesystem writes)."""
    base_env = os.environ.copy()
    # Only the coach-localdb registry entry decides the Coach read-only flag.
    base_env.pop(COACH_READ_ONLY_ENV_VAR, None)
    cli_bin = str(binary_path)

    if provider == "agy":
        agy_home = data_dir / "agy_home"
        agy_workspace = data_dir / "agy_workspace"

        env = dict(base_env)
        env["HOME"] = str(agy_home)

        mcp_allows = [f"mcp({k}/*)" for k in vetted_mcp_servers]
        if action == "apply":
            settings = {
                "agentMode": "accept-edits",
                "allowNonWorkspaceAccess": False,
                "statusLine": {"enabled": False},
                "title": {"enabled": False},
                "permissions": {
                    "deny": [
                        "command(*)",
                        "unsandboxed(*)",
                        "execute_url(*)",
                        "read_url(*)",
                    ],
                    "allow": ["read_file(*)", "write_file(*)", *mcp_allows],
                },
            }
        else:
            settings = {
                "agentMode": "",
                "toolPermission": "request-review",
                "allowNonWorkspaceAccess": False,
                "statusLine": {"enabled": False},
                "title": {"enabled": False},
                "permissions": {
                    "deny": [
                        "write_file(*)",
                        "command(*)",
                        "unsandboxed(*)",
                        "execute_url(*)",
                        "read_url(*)",
                    ],
                    "allow": ["read_file(*)", *mcp_allows],
                },
            }

        settings_json = json.dumps(settings, separators=(",", ":"))
        argv: list[str] = []
        if provider_session_id:
            argv.append(f"--conversation={provider_session_id}")
        if action == "apply":
            argv.append("--mode=accept-edits")
        argv.append("--output-format=stream-json")
        argv.append(f"--settings={settings_json}")
        if model:
            argv.append(f"--model={model}")
        print_arg = f"--print={prompt}"
        if len(print_arg.encode("utf-8")) > MAX_PRINT_ARG_BYTES:
            raise PromptTooLargeError("Composed prompt exceeds 96 KiB --print ceiling")
        argv.append(print_arg)
        return PlannedCliLaunch(
            provider="agy",
            action=action,
            cli_bin=cli_bin,
            cli_argv=tuple(argv),
            cwd=agy_workspace,
            env=env,
            stdin_bytes=None,
            agy_workspace=agy_workspace,
        )

    if provider == "claude":
        mcp_cfg_path = data_dir / "assistant_mcp_config.json"
        env = dict(base_env)
        env["CLAUDECODE"] = ""

        mcp_wildcards = [f"mcp__{k}__*" for k in vetted_mcp_servers]
        if action == "apply":
            builtin_tools = "Read,Glob,Grep,Skill,Edit,Write"
            perm_mode = "acceptEdits"
        else:
            builtin_tools = "Read,Glob,Grep,Skill"
            perm_mode = "dontAsk"
        allowed_tools = ",".join([builtin_tools, *mcp_wildcards])

        argv = ["-p"]
        if provider_session_id:
            argv.extend(["--resume", provider_session_id])
        argv.extend(
            [
                "--verbose",
                "--output-format",
                "stream-json",
                "--strict-mcp-config",
                "--mcp-config",
                str(mcp_cfg_path),
                "--settings",
                '{"disableAllHooks":true,"allowManagedHooksOnly":false}',
                "--permission-mode",
                perm_mode,
                "--tools",
                builtin_tools,
                "--allowedTools",
                allowed_tools,
            ]
        )
        if model:
            argv.extend(["--model", model])
        return PlannedCliLaunch(
            provider="claude",
            action=action,
            cli_bin=cli_bin,
            cli_argv=tuple(argv),
            cwd=llm_dir,
            env=env,
            stdin_bytes=prompt.encode("utf-8"),
        )

    if provider == "codex":
        vetted_toml = format_codex_mcp_toml(vetted_mcp_servers)
        sandbox = "workspace-write" if action == "apply" else "read-only"
        common_flags = [
            "--json",
            "--skip-git-repo-check",
            "--ignore-user-config",
            "--ignore-rules",
            "-c",
            'web_search="disabled"',
            "-c",
            f"mcp_servers={vetted_toml}",
            "-c",
            f'sandbox_mode="{sandbox}"',
            "-c",
            'approval_policy="never"',
        ]
        if provider_session_id:
            argv = ["exec", "resume", *common_flags]
            if model:
                argv.extend(["-m", model])
            argv.extend([provider_session_id, "-"])
        else:
            argv = ["exec", *common_flags, "-C", str(llm_dir)]
            if model:
                argv.extend(["-m", model])
            argv.append("-")
        return PlannedCliLaunch(
            provider="codex",
            action=action,
            cli_bin=cli_bin,
            cli_argv=tuple(argv),
            cwd=llm_dir,
            env=dict(base_env),
            stdin_bytes=prompt.encode("utf-8"),
        )

    raise ValueError(f"Unsupported provider: {provider!r}")


def materialize_provider_preflight(
    launch: PlannedCliLaunch,
    *,
    data_dir: Path,
    llm_dir: Path,
    vetted_mcp_servers: dict[str, dict[str, Any]],
    abort_event: threading.Event | None = None,
    root_identity_out: list[tuple[int, int] | None] | None = None,
) -> dict[str, str]:
    """Materialize and verify provider isolation files while `assistant_gate` is paused.

    Returns `agy` baseline markdown SHA-256 map on `agy` `apply` turns (`{}` otherwise).
    """
    if abort_event is not None and abort_event.is_set():
        return {}
    if launch.provider == "agy":
        _, _, baseline_shas = prepare_agy_environment(
            data_dir=data_dir,
            llm_dir=llm_dir,
            vetted_mcp_servers=vetted_mcp_servers,
            action=launch.action,
            abort_event=abort_event,
            root_identity_out=root_identity_out,
        )
        return baseline_shas
    if launch.provider == "claude":
        mcp_cfg_path = data_dir / "assistant_mcp_config.json"
        _atomic_write_nofollow(
            mcp_cfg_path,
            (json.dumps(format_mcp_config_dict(vetted_mcp_servers), indent=2) + "\n").encode("utf-8"),
            mode=0o600,
        )
        return {}
    return {}


# ==================== NDJSON Stream Parsers ====================


@dataclass
class StreamFrameUpdate:
    session_id: str | None = None
    progress_step: str | None = None
    completed: bool = False
    response_markdown: str | None = None
    cli_metadata: dict[str, Any] | None = None


def _humanize_tool_step(tool_name: str, params: Any = None) -> str:
    clean = tool_name
    for prefix in ("mcp__", "mcp("):
        if clean.startswith(prefix):
            clean = clean[len(prefix) :]
    clean = clean.replace("__", " · ").replace("/", " · ").rstrip(")")
    if isinstance(params, dict):
        for hint_key in ("date", "from_date", "start_date", "path", "Path", "session_id"):
            val = params.get(hint_key)
            if isinstance(val, str) and val and len(val) <= 40:
                base = Path(val).name if ("/" in val) else val
                return f"Running {clean} ({base})"[:120]
    return f"Running {clean}"[:120]


class NdjsonStreamParser:
    """Provider-specific stateful NDJSON parser yielding `StreamFrameUpdate`s."""

    def __init__(self, provider: str):
        self.provider = provider
        self.session_id: str | None = None
        self.completed: bool = False
        self.response_markdown: str | None = None
        self.cli_metadata: dict[str, Any] | None = None
        self._codex_last_agent_message: str | None = None

    def feed_obj(self, obj: dict[str, Any]) -> StreamFrameUpdate:
        if self.provider == "agy":
            return self._feed_agy(obj)
        if self.provider == "claude":
            return self._feed_claude(obj)
        if self.provider == "codex":
            return self._feed_codex(obj)
        raise ValueError(f"Unsupported provider: {self.provider!r}")

    def _feed_agy(self, obj: dict[str, Any]) -> StreamFrameUpdate:
        ev = obj.get("event")
        upd = StreamFrameUpdate()
        if ev == "init":
            cid = obj.get("conversation_id")
            if isinstance(cid, str) and cid:
                self.session_id = cid
                upd.session_id = cid
        elif ev == "step_update":
            if obj.get("step_type") == "tool" and obj.get("state") == "ACTIVE":
                tinfo = obj.get("tool_info") if isinstance(obj.get("tool_info"), dict) else {}
                tname = obj.get("tool_name") or tinfo.get("name")
                if isinstance(tname, str) and tname:
                    upd.progress_step = _humanize_tool_step(tname, tinfo.get("parameters"))
        elif ev == "result":
            res = obj.get("result") if isinstance(obj.get("result"), dict) else obj
            cid = res.get("conversation_id") or obj.get("conversation_id")
            if isinstance(cid, str) and cid and not self.session_id:
                self.session_id = cid
                upd.session_id = cid
            status = res.get("status")
            if status != "SUCCESS":
                err = res.get("error") or obj.get("error") or f"agy exited with status {status!r}"
                raise CliTurnError(str(err))
            self.completed = True
            self.response_markdown = str(res.get("response") or "")
            self.cli_metadata = {
                k: res.get(k)
                for k in ("usage", "duration_seconds", "num_turns")
                if res.get(k) is not None
            }
            upd.completed = True
            upd.response_markdown = self.response_markdown
            upd.cli_metadata = self.cli_metadata
        return upd

    def _feed_claude(self, obj: dict[str, Any]) -> StreamFrameUpdate:
        etype = obj.get("type")
        upd = StreamFrameUpdate()
        sid = obj.get("session_id")
        if isinstance(sid, str) and sid and not self.session_id:
            self.session_id = sid
            upd.session_id = sid

        if etype == "system" and obj.get("subtype") == "init":
            if isinstance(sid, str) and sid:
                self.session_id = sid
                upd.session_id = sid
        elif etype == "assistant":
            msg = obj.get("message") if isinstance(obj.get("message"), dict) else {}
            content = msg.get("content") if isinstance(msg.get("content"), list) else []
            for block in content:
                if isinstance(block, dict) and block.get("type") == "tool_use":
                    tname = block.get("name")
                    if isinstance(tname, str) and tname:
                        upd.progress_step = _humanize_tool_step(tname, block.get("input"))
        elif etype == "result":
            if obj.get("is_error"):
                err = obj.get("result") or obj.get("error") or "Claude CLI reported an error"
                raise CliTurnError(str(err))
            self.completed = True
            self.response_markdown = str(obj.get("result") or "")
            self.cli_metadata = {
                k: obj.get(k)
                for k in ("duration_ms", "duration_api_ms", "num_turns", "total_cost_usd", "mcp_servers")
                if obj.get(k) is not None
            }
            upd.completed = True
            upd.response_markdown = self.response_markdown
            upd.cli_metadata = self.cli_metadata
        return upd

    def _feed_codex(self, obj: dict[str, Any]) -> StreamFrameUpdate:
        etype = obj.get("type")
        upd = StreamFrameUpdate()
        if etype == "thread.started":
            tid = obj.get("thread_id")
            if isinstance(tid, str) and tid:
                self.session_id = tid
                upd.session_id = tid
        elif etype == "item.started":
            item = obj.get("item") if isinstance(obj.get("item"), dict) else {}
            itype = item.get("type")
            if itype == "mcp_tool_call":
                srv = item.get("server") or ""
                tool = item.get("tool") or "tool"
                label = f"{srv} · {tool}" if srv else str(tool)
                upd.progress_step = _humanize_tool_step(label, item.get("arguments"))
            elif itype == "command_execution":
                cmd = str(item.get("command") or "").strip()
                upd.progress_step = (f"Running command ({cmd[:40]})" if cmd else "Running command")
        elif etype == "item.completed":
            item = obj.get("item") if isinstance(obj.get("item"), dict) else {}
            if item.get("type") == "agent_message" and isinstance(item.get("text"), str):
                self._codex_last_agent_message = item["text"]
        elif etype in ("turn.failed", "error"):
            err_obj = obj.get("error")
            if isinstance(err_obj, dict):
                msg = err_obj.get("message") or json.dumps(err_obj)
            else:
                msg = err_obj or obj.get("message") or f"Codex emitted {etype}"
            raise CliTurnError(str(msg))
        elif etype == "turn.completed":
            if self._codex_last_agent_message is None:
                raise CliTurnError("Codex completed without emitting an agent_message")
            self.completed = True
            self.response_markdown = self._codex_last_agent_message
            usage = obj.get("usage")
            self.cli_metadata = {"usage": usage} if usage is not None else {}
            upd.completed = True
            upd.response_markdown = self.response_markdown
            upd.cli_metadata = self.cli_metadata
        return upd


# ==================== CommonMark AST `[proposal]` Parser ====================


def parse_and_strip_proposal(markdown: str) -> tuple[str, bool]:
    """Detect and strip a trailing CommonMark top-level `[proposal]` paragraph.

    Accepts and strips `[proposal]` (along with one preceding blank line) iff:
    1. `lines[last_idx].rstrip(" \\t").lower() == "[proposal]"` (unindented column 0),
    2. `last_idx == 0 or lines[last_idx - 1].strip() == ""`, and
    3. `MarkdownIt("commonmark").parse(norm)` contains a top-level (`level == 0`)
       `paragraph_open` token whose `.map == [last_idx, last_idx + 1]` and is the
       final mapped block in the document.
    """
    norm = (markdown or "").replace("\r\n", "\n").replace("\r", "\n")
    lines = norm.split("\n")

    last_idx = -1
    for i in range(len(lines) - 1, -1, -1):
        if lines[i].strip() != "":
            last_idx = i
            break

    if last_idx < 0:
        return norm.strip(), False

    if lines[last_idx].rstrip(" \t").lower() != "[proposal]":
        return norm.rstrip(), False

    if last_idx > 0 and lines[last_idx - 1].strip() != "":
        return norm.rstrip(), False

    tokens = _MD_COMMONMARK.parse(norm)
    top_blocks = [t for t in tokens if t.level == 0 and t.map is not None]
    if not top_blocks:
        return norm.rstrip(), False

    matched_para = any(
        t.type == "paragraph_open" and list(t.map) == [last_idx, last_idx + 1]
        for t in top_blocks
    )
    max_end = max(t.map[1] for t in top_blocks)
    if not matched_para or max_end != last_idx + 1:
        return norm.rstrip(), False

    cut_idx = last_idx
    if cut_idx > 0 and lines[cut_idx - 1].strip() == "":
        cut_idx -= 1
    stripped = "\n".join(lines[:cut_idx]).rstrip()
    return stripped, True


# ==================== Prompt Contracts & `96 KiB` Ceiling ====================


STATE_INSPECTION_GUARD = (
    "<state_inspection_guard>\n"
    "IMPORTANT: A previous turn or retry may have already applied some or all "
    "changes. Before making any edits, inspect the current Coach workout plans "
    "(`get_workout_plan`) and `plans/*.md` files, compare them against the "
    "intended state, and apply only the remaining unapplied changes idempotently.\n"
    "</state_inspection_guard>"
)

APPLY_CONFIRMATION_TEXT = (
    "Confirmed: apply the proposed changes to the Coach workout plan and any "
    "relevant plan markdown files now, then summarize what was updated."
)


def format_client_clock(client_zone: tzinfo | None, now_utc: datetime | None = None) -> tuple[str, str]:
    """Return `(local_yyyy_mm_dd, formatted_local_clock_string)`."""
    base_utc = now_utc if now_utc is not None else datetime.now(timezone.utc)
    if client_zone is not None:
        local_dt = base_utc.astimezone(client_zone)
    else:
        local_dt = base_utc.astimezone()

    date_str = local_dt.strftime("%Y-%m-%d")
    weekday = local_dt.strftime("%A")
    hm = local_dt.strftime("%H:%M")
    tz_name = getattr(client_zone, "key", None) or local_dt.tzname() or "local"
    raw_off = local_dt.strftime("%z")
    off_fmt = f"UTC{raw_off[:3]}:{raw_off[3:]}" if len(raw_off) == 5 else "UTC"
    return date_str, f"{date_str} ({weekday}) {hm} {tz_name} ({off_fmt})"


def build_assistant_contract(local_date: str, clock_line: str, sync_note: str | None = None) -> str:
    sync_block = f"\nClient sync note: {sync_note.strip()}" if (sync_note and sync_note.strip()) else ""
    return (
        "<assistant_contract>\n"
        f"Current local time: {clock_line} (today = {local_date}).{sync_block}\n"
        "Always pass explicit `YYYY-MM-DD` date bounds to MCP tools (`get_workout_plan`, "
        "`get_workout_logs`, `get_entries`, `list_sessions`) rather than relying on "
        "server-clock defaults.\n\n"
        "Write & proposal policy:\n"
        "- Proposal-first: during `message` turns, NEVER call Coach MCP write tools or "
        "edit files. Inspect relevant Coach plans, workout logs, and `plans/*.md` files "
        "first, explain the exact proposed changes clearly using explicit `YYYY-MM-DD` "
        "calendar dates (never relative date words like `today` or `tomorrow` alone), "
        "and end any response that has concrete writes awaiting confirmation with a "
        "blank line followed by unindented `[proposal]` at column 0 on its own final "
        "line — including when answering a follow-up question or revising options while "
        "a proposal remains unapplied.\n"
        "- Coaching safety rules:\n"
        "  (a) Whole-plan `set_workout_plan` / `ingest_training_program` / "
        "`delete_workout_plan` refuse any date with a `workout_session_logs` row, while "
        "`move_workout_plan` refuses only plan-linked logs (off-plan `extra_zone2` logs "
        "do not block moves).\n"
        "  (b) On dates with logged sets, NEVER rename (`update_exercise(name=...)`), "
        "`remove_exercise`, or `remove_block` an exercise that already has logged sets: "
        "cap `target_sets` on the partially-completed exercise to completed sets and "
        "`add_exercise` a distinct key for remaining sets.\n"
        "  (c) Workout moves are strictly single-workout moves (`move_workout_plan("
        "from_date, to_date)`): verify `from_date` has an unworked scheduled plan and "
        "`to_date` is free (no scheduled workout plan), with NO multi-day cascades. If "
        "`to_date` already has a workout plan, report the conflict and ask how to "
        "proceed (`swap=true` only when the user explicitly asks to swap two days).\n"
        "  (d) When confirmed on an `apply` turn, keep `coach.db` and `plans/*.md` "
        "markdown plan files consistent.\n"
        "- Status markers: use `[ok]`, `[watch]`, and `[act]` instead of colored status "
        "emoji.\n"
        "\n"
        "Format (rendered as Markdown on a phone):\n"
        "- First line: the verdict in one sentence.\n"
        "- Then `##` sections with short titles; `###` only inside a long section.\n"
        "- Short bullets, one idea each; status markers start the line.\n"
        "- Tables only for numeric comparisons, at most 3 short columns.\n"
        "- No code blocks, no links, no closing summary.\n"
        "</assistant_contract>"
    )


def build_turn_context(clock_line: str, sync_note: str | None = None) -> str:
    lines = ["<turn_context>", f"Current local time: {clock_line}"]
    if sync_note and sync_note.strip():
        lines.append(f"Client sync note: {sync_note.strip()}")
    lines.append("</turn_context>")
    return "\n".join(lines)


_CLOCK_FROM_PROMPT_RE = re.compile(
    r"Current local time:\s*([^\n]+?)(?:\s*\(today\s*=\s*[0-9]{4}-[0-9]{2}-[0-9]{2}\)\.)?$"
    ,
    re.MULTILINE,
)
_STRIP_ENVELOPE_BLOCKS_RE = re.compile(
    r"^\s*(?:<(?:assistant_contract|turn_context|state_inspection_guard|prior_conversation|approved_proposal_snapshot)>.*?</(?:assistant_contract|turn_context|state_inspection_guard|prior_conversation|approved_proposal_snapshot)>\s*)+",
    re.DOTALL,
)
_PRIOR_CONVERSATION_RE = re.compile(
    r"<prior_conversation>\n(.*?)\n</prior_conversation>",
    re.DOTALL,
)
_PRIOR_PAIR_RE = re.compile(
    r"^User:\n(.*?)\n\nAssistant:\n(.*)$",
    re.DOTALL,
)


def extract_turn_clock_from_message(
    prompt_sent: str | None,
    cli_metadata_raw: str | None = None,
) -> str | None:
    """Extract the original local clock string recorded when a turn was created."""
    if cli_metadata_raw:
        try:
            parsed = json.loads(cli_metadata_raw)
            if isinstance(parsed, dict) and isinstance(parsed.get("turn_clock"), str):
                tc = parsed["turn_clock"].strip()
                if tc:
                    return tc
        except (ValueError, TypeError):
            pass
    if prompt_sent:
        m = _CLOCK_FROM_PROMPT_RE.search(prompt_sent)
        if m:
            return m.group(1).strip()
    return None


def extract_prior_conversation_pairs(prompt_sent: str | None) -> list[tuple[str, str]]:
    """Extract `(user_text, assistant_text)` pairs from a forked Turn-1 `<prior_conversation>`."""
    if not prompt_sent:
        return []
    m = _PRIOR_CONVERSATION_RE.search(prompt_sent)
    if not m:
        return []
    pairs: list[tuple[str, str]] = []
    for block in m.group(1).split("\n\n---\n\n"):
        pm = _PRIOR_PAIR_RE.match(block)
        if pm:
            pairs.append((pm.group(1), pm.group(2)))
    return pairs


def extract_user_intent_body(prompt_sent: str | None, fallback_display_text: str) -> str:
    """Legacy fallback extracting user/starter instructions when `intent_body` column is absent."""
    if prompt_sent:
        stripped = _STRIP_ENVELOPE_BLOCKS_RE.sub("", prompt_sent).strip()
        if stripped.startswith("Current request:\n"):
            stripped = stripped[len("Current request:\n") :].strip()
        if stripped:
            return stripped
    return fallback_display_text


def build_proposal_snapshot(
    proposal_markdown: str,
    proposal_created_at: str,
    proposal_clock_line: str | None = None,
) -> str:
    clock_ctx = (
        f"Proposal original local date/time context: {proposal_clock_line}\n"
        if proposal_clock_line
        else ""
    )
    return (
        "<approved_proposal_snapshot>\n"
        f"Proposal recorded at: {proposal_created_at}\n"
        f"{clock_ctx}"
        "Resolve any relative dates in the proposal below strictly against the "
        "proposal's original local date/time context above.\n\n"
        f"{proposal_markdown.strip()}\n"
        "</approved_proposal_snapshot>"
    )


def build_apply_texts(adjustment_message: str | None) -> tuple[str, str]:
    """Return `(display_text, apply_instruction)` for an `action == "apply"` turn."""
    note = (adjustment_message or "").strip()
    if not note:
        return ("Apply proposed changes", APPLY_CONFIRMATION_TEXT)
    return (
        f"Apply: {note}",
        f"{APPLY_CONFIRMATION_TEXT}\n\nApply with these adjustments:\n{note}",
    )


def check_print_arg_budget(prompt: str) -> None:
    """Validate `len(f'--print={prompt}'.encode('utf-8')) <= 98_304`."""
    total = len(f"--print={prompt}".encode("utf-8"))
    if total > MAX_PRINT_ARG_BYTES:
        raise PromptTooLargeError(
            f"Composed prompt ({total} UTF-8 bytes with --print=) exceeds {MAX_PRINT_ARG_BYTES} byte limit."
        )


def compose_turn1_prompt(
    *,
    local_date: str,
    clock_line: str,
    starter: dict[str, Any] | None,
    user_message: str | None,
    sync_note: str | None,
    intent_body_out: list[str] | None = None,
) -> tuple[str, str, str]:
    """Return `(thread_title, user_display_text, composed_prompt)` for `POST /threads`."""
    contract = build_assistant_contract(local_date, clock_line, sync_note)
    clean_msg = (user_message or "").strip()

    if starter is not None:
        label = starter["label"]
        tmpl = starter["prompt_template"].strip()
        if clean_msg:
            display_text = f"{label}: {clean_msg}"
            title = display_text[:80]
            body = f"{tmpl}\n\nUser input:\n{clean_msg}"
        else:
            display_text = label
            title = f"{label} ({local_date})"[:80]
            body = tmpl
    else:
        display_text = clean_msg
        first_line = clean_msg.splitlines()[0].strip() if clean_msg else "New session"
        title = (first_line[:77] + "..." if len(first_line) > 80 else first_line) or "New session"
        body = clean_msg

    composed = f"{contract}\n\n{body}"
    check_print_arg_budget(composed)
    if intent_body_out is not None:
        intent_body_out.append(body)
    return title, display_text, composed


def compose_followup_prompt(
    *,
    action: str,
    clock_line: str,
    user_message: str | None,
    sync_note: str | None,
    proposal_snapshot_text: str | None = None,
    intent_body_out: list[str] | None = None,
) -> tuple[str, str]:
    """Return `(user_display_text, composed_prompt)` for `POST /threads/{id}/messages`."""
    if action == "apply":
        display_text, instruction = build_apply_texts(user_message)
        parts: list[str] = []
        if sync_note and sync_note.strip():
            parts.append(f"<turn_context>\nClient sync note: {sync_note.strip()}\n</turn_context>")
        if proposal_snapshot_text:
            parts.append(proposal_snapshot_text)
        parts.append(instruction)
        composed = "\n\n".join(parts)
        check_print_arg_budget(composed)
        if intent_body_out is not None:
            intent_body_out.append(instruction)
        return display_text, composed

    clean_msg = (user_message or "").strip()
    ctx = build_turn_context(clock_line, sync_note)
    composed = f"{ctx}\n\n{clean_msg}"
    check_print_arg_budget(composed)
    if intent_body_out is not None:
        intent_body_out.append(clean_msg)
    return clean_msg, composed


def _pack_prior_pairs_to_budget(
    header: str,
    mandatory_tail: str,
    prior_pairs: list[tuple[str, str]],
) -> str:
    """Pack `prior_pairs` newest-first between `header` and `mandatory_tail` within 96 KiB."""
    minimal = f"{header}\n\n{mandatory_tail}"
    check_print_arg_budget(minimal)
    if not prior_pairs:
        return minimal

    kept_reversed: list[str] = []
    for u_text, a_text in reversed(prior_pairs):
        pair_block = f"User:\n{u_text}\n\nAssistant:\n{a_text}"
        candidate_pairs = list(reversed([*kept_reversed, pair_block]))
        history_section = (
            "<prior_conversation>\n"
            + "\n\n---\n\n".join(candidate_pairs)
            + "\n</prior_conversation>"
        )
        candidate_prompt = f"{header}\n\n{history_section}\n\n{mandatory_tail}"
        if len(f"--print={candidate_prompt}".encode("utf-8")) <= MAX_PRINT_ARG_BYTES:
            kept_reversed.append(pair_block)
        else:
            break

    if not kept_reversed:
        return minimal
    ordered_pairs = list(reversed(kept_reversed))
    history_section = (
        "<prior_conversation>\n"
        + "\n\n---\n\n".join(ordered_pairs)
        + "\n</prior_conversation>"
    )
    composed = f"{header}\n\n{history_section}\n\n{mandatory_tail}"
    check_print_arg_budget(composed)
    return composed


def encode_prior_pairs_json(pairs: list[tuple[str, str]]) -> str:
    """Serialize structured `(user_text, assistant_text)` pairs without delimiter ambiguity."""
    return json.dumps([[u, a] for u, a in pairs], separators=(",", ":"))


def decode_prior_pairs_json(raw: str | None) -> list[tuple[str, str]] | None:
    """Decode structured `prior_pairs_json` column (`None` if absent or invalid)."""
    if raw is None:
        return None
    try:
        parsed = json.loads(raw)
        if not isinstance(parsed, list):
            return None
        out: list[tuple[str, str]] = []
        for item in parsed:
            if (
                isinstance(item, list)
                and len(item) == 2
                and isinstance(item[0], str)
                and isinstance(item[1], str)
            ):
                out.append((item[0], item[1]))
            else:
                return None
        return out
    except (ValueError, TypeError):
        return None


def compose_retry_prompt(
    *,
    original_prompt_sent: str,
    user_display_text: str,
    action: str,
    ordinal: int,
    proposal_snapshot_text: str | None,
    local_date: str | None = None,
    clock_line: str,
    sync_note: str | None,
    canonical_intent_body: str | None = None,
    canonical_prior_pairs: list[tuple[str, str]] | None = None,
) -> str:
    """Compose retry prompt, injecting state-inspection guard and refreshing read-only clock."""
    body = (
        canonical_intent_body
        if canonical_intent_body is not None
        else extract_user_intent_body(original_prompt_sent, user_display_text)
    )
    if ordinal == 1 and canonical_prior_pairs is not None:
        fork_prior_pairs = canonical_prior_pairs
        is_fork_turn1 = True
    else:
        fork_prior_pairs = (
            extract_prior_conversation_pairs(original_prompt_sent) if ordinal == 1 else []
        )
        is_fork_turn1 = ordinal == 1 and (
            bool(fork_prior_pairs) or "<prior_conversation>\n" in original_prompt_sent
        )
    needs_guard = (action == "apply") or (ordinal >= 3) or (ordinal == 1 and canonical_prior_pairs is not None)

    if action == "apply":
        # Apply retries preserve frozen proposal_snapshot_text dates; Turn-1 forked apply
        # re-packs prior_conversation pairs newest-first so adding the guard cannot overflow.
        if is_fork_turn1 or ordinal == 1:
            eff_date = local_date or clock_line.split(" ", 1)[0]
            orig_clock = extract_turn_clock_from_message(original_prompt_sent) or clock_line
            orig_date = orig_clock.split(" ", 1)[0] if orig_clock else eff_date
            contract = build_assistant_contract(orig_date, orig_clock, sync_note)
            tail_parts: list[str] = []
            if needs_guard:
                tail_parts.append(STATE_INSPECTION_GUARD)
            if proposal_snapshot_text and proposal_snapshot_text not in body:
                tail_parts.append(proposal_snapshot_text)
            req_line = body if body.startswith("Current request:\n") else f"Current request:\n{body}"
            tail_parts.append(req_line)
            return _pack_prior_pairs_to_budget(contract, "\n\n".join(tail_parts), fork_prior_pairs)

        parts: list[str] = []
        if sync_note and sync_note.strip():
            parts.append(
                f"<turn_context>\nClient sync note: {sync_note.strip()}\n</turn_context>"
            )
        if needs_guard:
            parts.append(STATE_INSPECTION_GUARD)
        if proposal_snapshot_text and proposal_snapshot_text not in body:
            parts.append(proposal_snapshot_text)
        parts.append(body)
        composed = "\n\n".join(parts)
        check_print_arg_budget(composed)
        return composed

    # Read-only message retries always carry the fresh device-local clock.
    eff_date = local_date or clock_line.split(" ", 1)[0]
    if ordinal == 1:
        contract = build_assistant_contract(eff_date, clock_line, sync_note)
        tail_parts = []
        if needs_guard:
            tail_parts.append(STATE_INSPECTION_GUARD)
        if is_fork_turn1:
            req_line = body if body.startswith("Current request:\n") else f"Current request:\n{body}"
            tail_parts.append(req_line)
            return _pack_prior_pairs_to_budget(contract, "\n\n".join(tail_parts), fork_prior_pairs)
        tail_parts.append(body)
        composed = "\n\n".join([contract, *tail_parts])
        check_print_arg_budget(composed)
        return composed

    parts = [build_turn_context(clock_line, sync_note)]
    if needs_guard:
        parts.append(STATE_INSPECTION_GUARD)
    parts.append(body)
    composed = "\n\n".join(parts)
    check_print_arg_budget(composed)
    return composed


def compose_fork_prompt(
    *,
    source_title: str,
    completed_pairs: list[tuple[str, str]],
    action: str,
    local_date: str,
    clock_line: str,
    sync_note: str | None,
    user_message: str | None,
    proposal_snapshot_text: str | None,
    failed_user_display_text: str | None = None,
    failed_user_intent_body: str | None = None,
    failed_turn_action: str | None = None,
    intent_body_out: list[str] | None = None,
) -> tuple[str, str, str, str]:
    """Compose a cross-provider `/fork` Turn-1 prompt with newest-first history trimming.

    Returns `(new_title, effective_turn_action, user_display_text, composed_prompt)`.
    Mandatory sections (`<assistant_contract>`, `<state_inspection_guard>`,
    `proposal_snapshot_text`, and target user instruction) are never truncated;
    if mandatory content alone exceeds 96 KiB (`--print=`), raises `PromptTooLargeError`.
    """
    contract = build_assistant_contract(local_date, clock_line, sync_note)

    if action == "recover":
        effective_action = "apply" if failed_turn_action == "apply" else "message"
        display_text = failed_user_display_text or "Continue session"
        if effective_action == "apply":
            target_instruction = (
                failed_user_intent_body
                if (failed_user_intent_body and APPLY_CONFIRMATION_TEXT in failed_user_intent_body)
                else (
                    f"{APPLY_CONFIRMATION_TEXT}\n\nOriginal request: {display_text}"
                    if display_text != "Apply proposed changes"
                    else APPLY_CONFIRMATION_TEXT
                )
            )
        else:
            target_instruction = (
                failed_user_intent_body
                if failed_user_intent_body is not None
                else display_text
            )
    elif action == "apply":
        effective_action = "apply"
        display_text, target_instruction = build_apply_texts(user_message)
    elif action == "message":
        effective_action = "message"
        display_text = (user_message or "").strip()
        target_instruction = display_text
    else:
        raise ValueError(f"Unsupported fork action: {action!r}")

    mandatory_tail_parts: list[str] = [STATE_INSPECTION_GUARD]
    if effective_action == "apply" and proposal_snapshot_text:
        mandatory_tail_parts.append(proposal_snapshot_text)
    mandatory_tail_parts.append(f"Current request:\n{target_instruction}")
    mandatory_tail = "\n\n".join(mandatory_tail_parts)

    composed = _pack_prior_pairs_to_budget(contract, mandatory_tail, completed_pairs)
    if intent_body_out is not None:
        intent_body_out.append(target_instruction)
    new_title = source_title[:80] if source_title else "Continued session"
    return new_title, effective_action, display_text, composed
