"""Assistant API Router — multi-turn interactive coaching sessions (`agy`, `claude`, `codex`).

Implements the 13 `/api/assistant/*` endpoints, `AttemptCoordinator`
single-flight lifecycle, shielded `admit_task` admission, subreaper-gated
process groups (`assistant_gate.py`), mechanical read-only boundary
(`.assistant_ro_guard` + `VETTED_MCP_SERVERS`), `turn_timeout_sec` enforcement,
strict `3.5s` `/stop` budget, and `request_dedup`-first `201` receipts.
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import signal
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass, field
from datetime import tzinfo
from pathlib import Path
from typing import Any, Awaitable, Callable

from fastapi import APIRouter, Body, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, StrictInt

from config import PROJECT_ROOT, get_module_db_path

from .assistant_cli import (
    AgyPreflightError,
    AgySyncConflictError,
    CliTurnError,
    NdjsonStreamParser,
    PlannedCliLaunch,
    PromptTooLargeError,
    build_proposal_snapshot,
    build_vetted_mcp_servers,
    compose_followup_prompt,
    compose_fork_prompt,
    compose_retry_prompt,
    compose_turn1_prompt,
    decode_prior_pairs_json,
    encode_prior_pairs_json,
    ensure_launch_cwd_sync,
    extract_prior_conversation_pairs,
    extract_turn_clock_from_message,
    extract_user_intent_body,
    format_client_clock,
    materialize_provider_preflight,
    parse_and_strip_proposal,
    plan_provider_launch,
    resolve_llm_dir,
    sync_agy_workspace_markdown_to_llm_dir,
)
from .assistant_config import (
    SUPPORTED_PROVIDERS,
    AssistantConfigError,
    AssistantRuntimeConfig,
    load_assistant_config,
    serialize_config_for_wire,
    serialize_starters_for_wire,
)
from .assistant_db import (
    EMPTY_COACH_PLAN_DIGEST,
    AssistantDomainError,
    check_not_busy,
    compute_coach_plan_digest,
    delete_thread_tx,
    dismiss_proposal_tx,
    get_active_turn_envelope,
    get_active_turn_internal,
    get_attempt_receipt_or_live,
    get_thread_detail,
    init_assistant_db,
    is_started_at_overdue,
    list_threads,
    lookup_request_dedup,
    prune_expired_records,
    read_thread_internal_snapshot,
    record_runner_started,
    settle_attempt_tx,
    settle_orphan_in_db,
    stop_fast_read,
    store_request_dedup,
    update_message_progress,
)
from .assistant_gate import (
    CLEAN_PYTHONPATH_ENV,
    UNSET_PYTHONPATH_SENTINEL,
    GroupState,
    evaluate_group_state,
    get_boot_id,
    read_proc_stat,
    request_orphan_gate_shutdown,
    unlink_coach_ro_guard_if_owned,
    unlink_gate_drained_receipt,
    verify_gate_drained_receipt,
    write_coach_ro_guard,
)
from .background import spawn
from .db import DbAccessor, get_utc_now, immediate_transaction

logger = logging.getLogger(__name__)

STREAM_READER_LIMIT = 4 * 1024 * 1024
STDERR_TAIL_BYTES = 16 * 1024
STOP_TIMEOUT_SEC = 3.5
POST_RESULT_STATUS_WAIT_SEC = 2.0
EARLY_EXIT_STDOUT_DRAIN_SEC = 0.25
SIGTERM_WAIT_SEC = 1.8  # > assistant_gate's 1.0s pidfd SIGKILL escalation
PIPE_CLEANUP_TIMEOUT_SEC = 1.0
MAX_MESSAGE_CHARS = 16_000
MAX_SYNC_NOTE_CHARS = 1_000
SQLITE_MAX_INT64 = (1 << 63) - 1
GATE_SCRIPT_PATH = Path(__file__).resolve().with_name("assistant_gate.py")


class _AttemptCancelled(Exception):
    """Internal control-flow signal when `state.cancel_event` fires pre-latch."""


# ==================== Request Schemas ====================


class CreateThreadRequest(BaseModel):
    client_request_id: str | None = None
    provider: str | None = None
    model: str | None = None
    starter_id: str | None = None
    sync_note: str | None = None
    message: str | None = None


class PostMessageRequest(BaseModel):
    client_request_id: str | None = None
    action: str | None = None
    proposal_message_id: StrictInt | None = None
    sync_note: str | None = None
    message: str | None = None


class StopTurnRequest(BaseModel):
    attempt_id: str


class RetryTurnRequest(BaseModel):
    client_request_id: str | None = None
    expected_attempt_id: str
    sync_note: str | None = None


class ForkThreadRequest(BaseModel):
    client_request_id: str | None = None
    provider: str
    model: str | None = None
    action: str
    proposal_message_id: StrictInt | None = None
    expected_attempt_id: str | None = None
    sync_note: str | None = None
    message: str | None = None


class DismissProposalRequest(BaseModel):
    proposal_message_id: StrictInt | None = None


# ==================== Stateless Validation & Hashing ====================


def _reject_nul(val: str | None, field_name: str) -> None:
    if val is not None and "\x00" in val:
        raise AssistantDomainError(
            422, "validation_error", f"NUL byte is not permitted in {field_name}."
        )


def _check_sqlite_id_bounds(val: int, *, not_found_code: str = "thread_not_found") -> None:
    if val < 1 or val > SQLITE_MAX_INT64:
        raise AssistantDomainError(404, not_found_code, "Thread not found.")


def _check_proposal_id_bounds(proposal_message_id: int | None) -> None:
    if proposal_message_id is not None and (
        proposal_message_id < 1 or proposal_message_id > SQLITE_MAX_INT64
    ):
        raise AssistantDomainError(
            409, "stale_proposal", "Open proposal does not match proposal_message_id."
        )


def _validate_client_request_id(raw: str | None) -> str | None:
    if raw is None:
        return None
    _reject_nul(raw, "client_request_id")
    trimmed = raw.strip()
    if not trimmed:
        raise AssistantDomainError(
            422, "validation_error", "client_request_id must be a valid UUID."
        )
    try:
        parsed = uuid.UUID(trimmed)
    except ValueError as exc:
        raise AssistantDomainError(
            422, "validation_error", "client_request_id must be a valid UUID."
        ) from exc
    return str(parsed)


def _validate_message_and_sync_note(message: str | None, sync_note: str | None) -> None:
    _reject_nul(message, "message")
    _reject_nul(sync_note, "sync_note")
    if message is not None and len(message) > MAX_MESSAGE_CHARS:
        raise AssistantDomainError(
            422,
            "validation_error",
            f"message exceeds maximum length of {MAX_MESSAGE_CHARS} characters.",
        )
    if sync_note is not None and len(sync_note) > MAX_SYNC_NOTE_CHARS:
        raise AssistantDomainError(
            422,
            "validation_error",
            f"sync_note exceeds maximum length of {MAX_SYNC_NOTE_CHARS} characters.",
        )


def _compute_payload_hash(payload: dict[str, Any]) -> str:
    canonical = json.dumps(payload, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(canonical).hexdigest()


def _snapshot_fingerprint(
    t_row: dict[str, Any] | None,
    m_rows: list[dict[str, Any]],
) -> tuple[Any, ...] | None:
    if t_row is None:
        return None
    tail = m_rows[-1] if m_rows else None
    return (
        t_row["updated_at"],
        t_row["open_proposal_message_id"],
        t_row["provider_session_id"],
        t_row["coach_mutated"],
        len(m_rows),
        tail["id"] if tail is not None else None,
        tail["attempt_id"] if tail is not None else None,
        tail["status"] if tail is not None else None,
    )


def _resolve_provider_and_model(
    cfg: AssistantRuntimeConfig,
    provider_id: str | None,
    requested_model: str | None,
) -> tuple[str, Path, str | None]:
    pid = (provider_id or cfg.default_provider).strip()
    if pid not in SUPPORTED_PROVIDERS or pid not in cfg.providers:
        raise AssistantDomainError(422, "validation_error", f"Unsupported provider: {pid!r}")
    pcfg = cfg.providers[pid]
    if not pcfg.available or pcfg.binary_path is None:
        raise AssistantDomainError(
            422, "validation_error", f"Provider '{pid}' CLI binary is not available on server."
        )

    if requested_model is not None and requested_model.strip():
        model = requested_model.strip()
        if pcfg.models and model not in pcfg.models:
            raise AssistantDomainError(
                422,
                "validation_error",
                f"Model {model!r} is not configured for provider '{pid}'.",
            )
    else:
        model = pcfg.default_model
    return pid, pcfg.binary_path, model


# ==================== AttemptCoordinator & Runner ====================


@dataclass
class AttemptState:
    thread_id: int
    message_id: int
    ordinal: int
    attempt_id: str
    attempt_num: int
    provider: str
    binary_path: Path
    model: str | None
    action: str
    provider_session_id: str | None
    prompt: str
    turn_timeout_sec: int
    external_mcp_servers: dict[str, dict[str, Any]]
    turn_clock: str | None = None
    cancel_requested: bool = False
    cancel_event: asyncio.Event = field(default_factory=asyncio.Event)
    done_event: asyncio.Event = field(default_factory=asyncio.Event)
    settled_receipt_box: list[dict[str, Any] | None] = field(default_factory=lambda: [None])
    proc: subprocess.Popen | None = None
    pgid: int | None = None
    birth_id: str | None = None
    boot_id: str | None = None
    runner_task: asyncio.Task | None = None


@dataclass
class _OrphanTaskEntry:
    attempt_id: str
    done_event: asyncio.Event = field(default_factory=asyncio.Event)
    receipt_box: list[dict[str, Any] | None] = field(default_factory=lambda: [None])
    task: asyncio.Task | None = None


class AttemptCoordinator:
    """Serializes single-flight admission, runner lifecycle, `/stop`, and orphan recovery."""

    def __init__(
        self,
        *,
        acc: DbAccessor,
        data_dir: Path,
        coach_db_path: Path,
        journal_db_path: Path,
        hr_db_path: Path,
    ):
        self.acc = acc
        self.data_dir = Path(data_dir).resolve()
        self.coach_db_path = Path(coach_db_path).resolve()
        self.journal_db_path = Path(journal_db_path).resolve()
        self.hr_db_path = Path(hr_db_path).resolve()
        self.lock = asyncio.Lock()
        self.active_attempt: AttemptState | None = None
        self.orphan_tasks: dict[str, _OrphanTaskEntry] = {}
        self._retained_tasks: set[asyncio.Task] = set()
        self._shutting_down = False
        self._shutdown_event = asyncio.Event()
        self._server_pid = os.getpid()
        srv_stat = read_proc_stat(self._server_pid)
        self._server_birth_id = srv_stat.starttime if srv_stat is not None else "0"
        self._boot_id = get_boot_id()

    @property
    def llm_dir(self) -> Path:
        return resolve_llm_dir()

    def gate_sock_path(self, attempt_id: str) -> Path:
        return self.data_dir / "assistant_gates" / f"{attempt_id}.sock"

    def _poll_group_gone_sync(
        self,
        pgid: int | None,
        birth_id: str | None,
        boot_id: str | None,
        wait_sec: float = 0.0,
    ) -> GroupState:
        gstate = evaluate_group_state(pgid, birth_id, boot_id, self._boot_id)
        if gstate == GroupState.VERIFIED_GONE or wait_sec <= 0:
            return gstate
        deadline = time.monotonic() + wait_sec
        while time.monotonic() < deadline:
            time.sleep(0.005)
            gstate = evaluate_group_state(pgid, birth_id, boot_id, self._boot_id)
            if gstate == GroupState.VERIFIED_GONE:
                return gstate
        return gstate

    def _is_orphan_verified_drained_sync(
        self,
        attempt_id: str,
        pgid: int | None,
        birth_id: str | None,
        boot_id: str | None,
        wait_sec: float = 0.0,
    ) -> bool:
        """Require both `GroupState == VERIFIED_GONE` and positive subreaper drain proof
        (`<attempt_id>.drained`) for any same-boot turn that recorded `(pgid, birth_id)`."""
        gstate = self._poll_group_gone_sync(pgid, birth_id, boot_id, wait_sec=wait_sec)
        if gstate != GroupState.VERIFIED_GONE:
            return False
        if not pgid or not birth_id:
            return True
        norm_boot = str(boot_id).strip().lower() if boot_id else ""
        if not norm_boot or norm_boot != self._boot_id:
            return True
        return verify_gate_drained_receipt(
            self.gate_sock_path(attempt_id),
            pgid=int(pgid),
            birth_id=str(birth_id),
            boot_id=norm_boot,
        )

    def _retain_task(self, coro: Awaitable[Any]) -> asyncio.Task:
        task = asyncio.create_task(coro)
        self._retained_tasks.add(task)
        task.add_done_callback(self._retained_tasks.discard)
        return task

    # -------------------- Startup & Overdue Orphan Recovery --------------------

    def recover_orphans_on_startup_sync(self) -> None:
        """Synchronously clean up any crashed prior-instance turn on router startup."""
        row = get_active_turn_internal(self.acc)
        if row is None:
            try:
                unlink_coach_ro_guard_if_owned(
                    self.coach_db_path, "", allow_if_owner_gone=True
                )
            except OSError:
                logger.warning("Startup stale read-only guard unlink failed; remaining fail-closed")
            return

        attempt_id = str(row["attempt_id"])
        pgid = row["runner_pgid"]
        birth_id = row["runner_birth_id"]
        boot_id = row["runner_boot_id"]
        sock_path = self.gate_sock_path(attempt_id)

        got_gone = False
        if pgid and birth_id and boot_id == self._boot_id and sock_path.exists():
            got_gone = request_orphan_gate_shutdown(
                sock_path,
                runner_pgid=int(pgid),
                runner_birth_id=str(birth_id),
                timeout_sec=2.6,
            )

        if not self._is_orphan_verified_drained_sync(
            attempt_id, pgid, birth_id, boot_id, wait_sec=0.5 if got_gone else 0.0
        ):
            # Fail closed: keep .assistant_ro_guard and running status until drain is proven.
            return

        try:
            self._settle_orphan_critical_sync(
                message_id=int(row["id"]),
                expected_attempt_id=attempt_id,
                terminal_status="failed",
                error_message="Server restarted while turn was in progress.",
            )
        except OSError:
            logger.exception(
                "Startup orphan settlement aborted due to guard/socket cleanup error (%s)",
                attempt_id,
            )

    async def maybe_reap_ownerless_turn(self, *, force_if_ownerless: bool = False) -> None:
        """Check for an ownerless DB active row and settle iff verified drained."""
        row = await asyncio.to_thread(get_active_turn_internal, self.acc)
        if row is None:
            return

        attempt_id = str(row["attempt_id"])
        if self.active_attempt is not None and self.active_attempt.attempt_id == attempt_id:
            return

        try:
            cfg = await asyncio.to_thread(load_assistant_config)
            timeout_sec = cfg.turn_timeout_sec
        except AssistantConfigError:
            timeout_sec = 360

        overdue = is_started_at_overdue(str(row["started_at"]), timeout_sec)
        pgid = row["runner_pgid"]
        birth_id = row["runner_birth_id"]
        boot_id = row["runner_boot_id"]

        drained = await asyncio.to_thread(
            self._is_orphan_verified_drained_sync, attempt_id, pgid, birth_id, boot_id, 0.0
        )
        if not drained:
            if not (overdue or force_if_ownerless):
                return
            sock_path = self.gate_sock_path(attempt_id)
            got_gone = False
            if pgid and birth_id and boot_id == self._boot_id:
                got_gone = await asyncio.to_thread(
                    request_orphan_gate_shutdown,
                    sock_path,
                    runner_pgid=int(pgid),
                    runner_birth_id=str(birth_id),
                    timeout_sec=2.6,
                )
            drained = await asyncio.to_thread(
                self._is_orphan_verified_drained_sync,
                attempt_id,
                pgid,
                birth_id,
                boot_id,
                0.5 if got_gone else 0.0,
            )
            if not drained:
                return

        try:
            await self.settle_orphan_turn(
                message_id=int(row["id"]),
                expected_attempt_id=attempt_id,
                terminal_status="failed",
                error_message="Assistant turn exited unexpectedly without settling.",
            )
        except OSError:
            logger.exception(
                "Ownerless turn settlement deferred due to guard cleanup error (%s)",
                attempt_id,
            )

    async def settle_orphan_turn(
        self,
        *,
        message_id: int,
        expected_attempt_id: str,
        terminal_status: str,
        error_message: str | None = None,
        orphan_entry: _OrphanTaskEntry | None = None,
    ) -> dict[str, Any] | None:
        """Coordinator-locked, cancellation-shielded orphan settlement."""

        async def _do_settle() -> dict[str, Any] | None:
            async with self.lock:
                receipt: dict[str, Any] | None = None
                try:
                    if (
                        self.active_attempt is not None
                        and self.active_attempt.attempt_id == expected_attempt_id
                    ):
                        return None

                    committed, receipt = await asyncio.to_thread(
                        self._settle_orphan_critical_sync,
                        message_id=message_id,
                        expected_attempt_id=expected_attempt_id,
                        terminal_status=terminal_status,
                        error_message=error_message,
                    )
                    _ = committed
                    return receipt
                finally:
                    if orphan_entry is not None:
                        orphan_entry.receipt_box[0] = receipt
                        if self.orphan_tasks.get(expected_attempt_id) is orphan_entry:
                            self.orphan_tasks.pop(expected_attempt_id, None)
                        orphan_entry.done_event.set()

        task = self._retain_task(_do_settle())
        return await asyncio.shield(task)

    def _settle_orphan_critical_sync(
        self,
        *,
        message_id: int,
        expected_attempt_id: str,
        terminal_status: str,
        error_message: str | None,
    ) -> tuple[bool, dict[str, Any] | None]:
        sock_p = self.gate_sock_path(expected_attempt_id)

        def _cleanup_before_commit() -> None:
            sock_p.unlink(missing_ok=True)
            unlink_coach_ro_guard_if_owned(
                self.coach_db_path,
                expected_attempt_id,
                allow_if_owner_gone=True,
            )

        committed, receipt = settle_orphan_in_db(
            self.acc,
            message_id=message_id,
            expected_attempt_id=expected_attempt_id,
            terminal_status=terminal_status,
            error_message=error_message,
            pre_commit_cleanup=_cleanup_before_commit,
        )
        # Delete `<attempt_id>.drained` ONLY AFTER the SQLite terminal transaction has committed!
        try:
            unlink_gate_drained_receipt(sock_p)
        except OSError:
            pass
        return committed, receipt

    # -------------------- Shielded Launch Admission --------------------

    async def admit_turn(
        self,
        *,
        client_request_id: str | None,
        method_path: str,
        payload_hash: str,
        deferred_error: AssistantDomainError | None,
        build_and_commit_fn: Callable[[sqlite3.Cursor, tuple[int, str] | None], tuple[dict[str, Any], AttemptState]],
    ) -> dict[str, Any]:
        """Run coordinator-locked admission inside a shielded, retained task."""

        async def _run_admit() -> dict[str, Any]:
            await self.maybe_reap_ownerless_turn()
            async with self.lock:
                active_mem = (
                    (self.active_attempt.thread_id, self.active_attempt.attempt_id)
                    if self.active_attempt is not None
                    else None
                )

                def _tx() -> tuple[bool, dict[str, Any], AttemptState | None]:
                    with self.acc.get_db() as conn:
                        with immediate_transaction(conn) as cur:
                            replayed = lookup_request_dedup(
                                cur, client_request_id, method_path, payload_hash
                            )
                            if replayed is not None:
                                return True, replayed, None
                            if deferred_error is not None:
                                raise deferred_error
                            prune_expired_records(cur)
                            receipt, state = build_and_commit_fn(cur, active_mem)
                            return False, receipt, state

                is_replay, receipt, new_state = await asyncio.to_thread(_tx)
                if not is_replay and new_state is not None:
                    self.active_attempt = new_state
                    new_state.runner_task = spawn(self.run_attempt(new_state))
                return receipt

        admit_task = self._retain_task(_run_admit())
        return await asyncio.shield(admit_task)

    # -------------------- Subreaper Runner & Teardown --------------------

    def _run_preflight_sync(
        self,
        state: AttemptState,
        launch: PlannedCliLaunch,
        turn_llm_dir: Path,
        vetted_mcps: dict[str, dict[str, Any]],
        pgid: int,
        birth_id: str,
        boot_id: str,
        abort_preflight: threading.Event,
    ) -> tuple[str, dict[str, str], tuple[int, int] | None, bool]:
        """Off-loop preflight executed via un-cancelled `loop.run_in_executor` future."""
        record_runner_started(
            self.acc,
            message_id=state.message_id,
            attempt_id=state.attempt_id,
            runner_pgid=pgid,
            runner_birth_id=birth_id,
            runner_boot_id=boot_id,
        )
        if abort_preflight.is_set():
            return EMPTY_COACH_PLAN_DIGEST, {}, None, False

        baseline_digest, _ = compute_coach_plan_digest(self.coach_db_path)
        if abort_preflight.is_set():
            return baseline_digest, {}, None, False

        root_id_box: list[tuple[int, int] | None] = []
        agy_baseline = materialize_provider_preflight(
            launch,
            data_dir=self.data_dir,
            llm_dir=turn_llm_dir,
            vetted_mcp_servers=vetted_mcps,
            abort_event=abort_preflight,
            root_identity_out=root_id_box,
        )
        agy_root_id = root_id_box[0] if root_id_box else None
        agy_dst_existed = agy_root_id is not None
        if state.action == "message" and not abort_preflight.is_set():
            write_coach_ro_guard(
                self.coach_db_path,
                boot_id=boot_id,
                server_pid=self._server_pid,
                server_birth_id=self._server_birth_id,
                child_pgid=pgid,
                child_birth_id=birth_id,
                attempt_id=state.attempt_id,
                gate_sock_path=self.gate_sock_path(state.attempt_id),
            )
        return baseline_digest, agy_baseline, agy_root_id, agy_dst_existed

    @staticmethod
    def _wait_proc_sync(proc: subprocess.Popen) -> int:
        return proc.wait()

    @staticmethod
    def _unlink_missing_ok(path: Path) -> None:
        path.unlink(missing_ok=True)

    def _spawn_gate_popen(
        self,
        launch: PlannedCliLaunch,
        gate_r: int,
        status_w: int,
        sock_path: Path,
    ) -> subprocess.Popen:
        ensure_launch_cwd_sync(launch, self.data_dir)
        gate_env = dict(launch.env)
        # Strip PYTHON* import-path overrides from assistant_gate's own process while
        # preserving any intended CLI PYTHONPATH via CLEAN_PYTHONPATH_ENV.
        if "PYTHONPATH" in gate_env:
            gate_env[CLEAN_PYTHONPATH_ENV] = gate_env.pop("PYTHONPATH")
        else:
            gate_env[CLEAN_PYTHONPATH_ENV] = UNSET_PYTHONPATH_SENTINEL

        cmd = [
            sys.executable,
            "-I",
            str(GATE_SCRIPT_PATH),
            str(gate_r),
            str(status_w),
            str(sock_path),
            launch.cli_bin,
            *launch.cli_argv,
        ]
        stdin_spec = subprocess.PIPE if launch.stdin_bytes is not None else subprocess.DEVNULL
        return subprocess.Popen(
            cmd,
            stdin=stdin_spec,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            cwd=str(launch.cwd),
            env=gate_env,
            start_new_session=True,
            pass_fds=(gate_r, status_w),
            close_fds=True,
        )

    @staticmethod
    def _is_proc_zombie_or_gone_nonreaping(pid: int) -> bool:
        """Inspect `/proc/<pid>/stat` without calling `waitpid` (`proc.poll()`).

        Preserves `proc` unreaped in the kernel PID table so `pgid` remains
        pinned until `os.killpg(pgid, SIGKILL)` has been sent.
        """
        try:
            st = read_proc_stat(pid)
        except (PermissionError, OSError, ValueError):
            return False
        return st is None or st.state == "Z"

    async def _terminate_and_reap_released_group(
        self,
        proc: subprocess.Popen,
        pgid: int,
        birth_id: str | None,
        boot_id: str,
        sock_path: Path,
    ) -> bool:
        """Drive subreaper `assistant_gate` through confirmed descendant drain, then reap.

        Never sends `SIGKILL` to `assistant_gate` while it is alive so `PR_SET_CHILD_SUBREAPER`
        stays active through `assistant_gate`'s `pidfd` `SIGTERM -> SIGKILL` descendant sweep
        and `<attempt_id>.drained` publication. Delivers `os.killpg(pgid, SIGKILL)` only once
        `proc` has exited into zombie (`Z`) state (still unreaped so `pgid` remains pinned),
        then reaps `proc` and requires both `GroupState == VERIFIED_GONE` and `<attempt_id>.drained`.
        """
        last_term_at = 0.0
        while True:
            now_mono = time.monotonic()
            if now_mono - last_term_at >= 0.5:
                try:
                    os.killpg(pgid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
                last_term_at = now_mono

            exited = await asyncio.to_thread(
                self._is_proc_zombie_or_gone_nonreaping, proc.pid
            )
            if exited:
                break
            await asyncio.sleep(0.03)

        # `proc` (`assistant_gate`) has now exited into zombie state while still unreaped,
        # pinning `pgid`: sweep any remaining in-pgid survivors if gate exited abnormally.
        try:
            os.killpg(pgid, signal.SIGKILL)
        except ProcessLookupError:
            pass

        # Reap direct child only AFTER group signals have been delivered!
        await asyncio.to_thread(self._wait_proc_sync, proc)
        try:
            await asyncio.to_thread(self._unlink_missing_ok, sock_path)
        except OSError:
            pass

        gstate = await asyncio.to_thread(
            self._poll_group_gone_sync, pgid, birth_id, boot_id, 0.5
        )
        if gstate != GroupState.VERIFIED_GONE:
            return False
        if not birth_id:
            return False
        return await asyncio.to_thread(
            verify_gate_drained_receipt,
            sock_path,
            pgid=pgid,
            birth_id=birth_id,
            boot_id=boot_id,
        )

    async def _race_with_cancel(
        self,
        awaitable: Awaitable[Any],
        cancel_event: asyncio.Event,
    ) -> Any:
        if cancel_event.is_set():
            raise _AttemptCancelled()
        main_task = asyncio.ensure_future(awaitable)
        cancel_task = asyncio.create_task(cancel_event.wait())
        try:
            done, _ = await asyncio.wait(
                {main_task, cancel_task}, return_when=asyncio.FIRST_COMPLETED
            )
            if cancel_task in done or cancel_event.is_set():
                main_task.cancel()
                try:
                    await main_task
                except (asyncio.CancelledError, Exception):
                    pass
                raise _AttemptCancelled()
            return main_task.result()
        finally:
            if not cancel_task.done():
                cancel_task.cancel()
                try:
                    await cancel_task
                except asyncio.CancelledError:
                    pass
            if not main_task.done():
                main_task.cancel()
                try:
                    await main_task
                except (asyncio.CancelledError, Exception):
                    pass

    @staticmethod
    async def _write_raw_stdin_nonblocking(
        loop: asyncio.AbstractEventLoop,
        raw_fd: int,
        payload: bytes,
        cancel_event: asyncio.Event,
    ) -> int:
        """Write `payload` to `O_NONBLOCK` `raw_fd` via `loop.add_writer`, closing `raw_fd`
        on completion, broken pipe, or `cancel_event` with zero blocking `BufferedWriter.close()`.
        Returns `-1` once `raw_fd` has been closed."""
        view = memoryview(payload)
        total = len(view)
        sent = 0
        writable_ev = asyncio.Event()
        writer_registered = False

        def _on_writable() -> None:
            writable_ev.set()

        try:
            while sent < total and not cancel_event.is_set():
                try:
                    n = os.write(raw_fd, view[sent : min(total, sent + 65536)])
                    if n == 0:
                        break
                    sent += n
                except BlockingIOError:
                    writable_ev.clear()
                    if not writer_registered:
                        loop.add_writer(raw_fd, _on_writable)
                        writer_registered = True
                    cancel_w = asyncio.create_task(cancel_event.wait())
                    write_w = asyncio.create_task(writable_ev.wait())
                    try:
                        await asyncio.wait(
                            {cancel_w, write_w}, return_when=asyncio.FIRST_COMPLETED
                        )
                    finally:
                        for w in (cancel_w, write_w):
                            if not w.done():
                                w.cancel()
                                try:
                                    await w
                                except asyncio.CancelledError:
                                    pass
                except (BrokenPipeError, ConnectionResetError, OSError):
                    break
        finally:
            if writer_registered:
                try:
                    loop.remove_writer(raw_fd)
                except Exception:
                    pass
            try:
                os.close(raw_fd)
            except OSError:
                pass
        return -1

    async def _finalize_attempt_until_committed(
        self,
        *,
        state: AttemptState,
        sock_path: Path,
        outcome_status: str,
        outcome_markdown: str | None,
        has_proposal: bool,
        outcome_session_id: str | None,
        coach_mutated: bool,
        outcome_error: str | None,
        outcome_cli_meta: dict[str, Any] | None,
    ) -> None:
        """Supervised, fenced finalizer: keeps `active_attempt` occupied and `done_event`
        unset until `.assistant_ro_guard` is removed and the terminal receipt commits."""
        attempt_idx = 0
        cur_status = outcome_status
        cur_md = outcome_markdown
        cur_prop = has_proposal
        cur_err = outcome_error

        while True:
            retry_err: Exception | None = None
            async with self.lock:
                try:
                    await asyncio.to_thread(
                        unlink_coach_ro_guard_if_owned,
                        self.coach_db_path,
                        state.attempt_id,
                        unlink_corrupt=(state.action == "message"),
                    )
                    try:
                        receipt = await asyncio.to_thread(
                            settle_attempt_tx,
                            self.acc,
                            thread_id=state.thread_id,
                            message_id=state.message_id,
                            ordinal=state.ordinal,
                            action=state.action,
                            attempt_id=state.attempt_id,
                            status=cur_status,
                            response_markdown=cur_md,
                            has_proposal=cur_prop,
                            provider_session_id=outcome_session_id,
                            coach_mutated=coach_mutated,
                            error_message=cur_err,
                            cli_metadata=outcome_cli_meta,
                            turn_clock=state.turn_clock,
                        )
                    except sqlite3.OperationalError:
                        raise
                    except Exception as perm_db_exc:
                        logger.exception(
                            "Non-operational SQLite error settling attempt %s; falling back to failed receipt",
                            state.attempt_id,
                        )
                        cur_status = "failed"
                        cur_md = None
                        cur_prop = False
                        cur_err = f"Failed persisting turn result: {perm_db_exc}"
                        receipt = await asyncio.to_thread(
                            settle_attempt_tx,
                            self.acc,
                            thread_id=state.thread_id,
                            message_id=state.message_id,
                            ordinal=state.ordinal,
                            action=state.action,
                            attempt_id=state.attempt_id,
                            status=cur_status,
                            response_markdown=None,
                            has_proposal=False,
                            provider_session_id=outcome_session_id,
                            coach_mutated=coach_mutated,
                            error_message=cur_err,
                            cli_metadata=None,
                            turn_clock=state.turn_clock,
                        )

                    try:
                        await asyncio.to_thread(unlink_gate_drained_receipt, sock_path)
                    except OSError:
                        pass
                    state.settled_receipt_box[0] = receipt
                    if self.active_attempt is state:
                        self.active_attempt = None
                    state.done_event.set()
                    return
                except (OSError, sqlite3.OperationalError) as transient_exc:
                    retry_err = transient_exc

            # Release coordinator.lock while backing off so `/stop` can return 409
            # stop_in_progress cleanly within 3.5s instead of blocking on self.lock!
            attempt_idx += 1
            if attempt_idx == 1 or attempt_idx % 5 == 0:
                logger.warning(
                    "Retrying fenced finalization for %s (attempt %d): %s",
                    state.attempt_id,
                    attempt_idx,
                    retry_err,
                )
            if self._shutting_down and attempt_idx >= 6:
                logger.error(
                    "Shutdown abandoning uncommittable finalization (%s) fail-closed: %s",
                    state.attempt_id,
                    retry_err,
                )
                return
            delay = min(1.0, 0.05 * (2 ** min(attempt_idx - 1, 5)))
            try:
                await asyncio.wait_for(self._shutdown_event.wait(), timeout=delay)
            except TimeoutError:
                pass

    async def run_attempt(self, state: AttemptState) -> None:
        """Execute a single conversational attempt from subreaper spawn through receipt commit."""
        loop = asyncio.get_running_loop()
        released = False
        cli_succeeded = False
        abort_preflight = threading.Event()
        inflight_spawn_future: asyncio.Future | None = None
        spawn_adopted = False
        inflight_preflight_future: asyncio.Future | None = None

        proc: subprocess.Popen | None = None
        pgid: int | None = None
        runner_birth_id: str | None = None
        runner_boot_id = self._boot_id
        sock_path = self.gate_sock_path(state.attempt_id)
        turn_llm_dir: Path | None = None

        gate_r = gate_w = status_r = status_w = raw_stdin_fd = -1
        status_file = None
        stdout_transport = stderr_transport = status_transport = None
        stream_tasks: list[asyncio.Task] = []

        launch: PlannedCliLaunch | None = None
        baseline_coach_digest = EMPTY_COACH_PLAN_DIGEST
        agy_baseline_shas: dict[str, str] = {}
        agy_root_dev_ino: tuple[int, int] | None = None
        agy_dst_existed: bool | None = None
        stderr_tail = bytearray()

        outcome_status = "failed"
        outcome_error: str | None = None
        outcome_markdown: str | None = None
        outcome_session_id: str | None = None
        outcome_cli_meta: dict[str, Any] | None = None

        try:
            async with asyncio.timeout(state.turn_timeout_sec):
                turn_llm_dir = await asyncio.to_thread(resolve_llm_dir)
                vetted_mcps = build_vetted_mcp_servers(
                    coach_db_path=self.coach_db_path,
                    journal_db_path=self.journal_db_path,
                    hr_db_path=self.hr_db_path,
                    external_mcp_servers=state.external_mcp_servers,
                )
                launch = plan_provider_launch(
                    provider=state.provider,
                    binary_path=state.binary_path,
                    model=state.model,
                    action=state.action,
                    provider_session_id=state.provider_session_id,
                    prompt=state.prompt,
                    data_dir=self.data_dir,
                    llm_dir=turn_llm_dir,
                    vetted_mcp_servers=vetted_mcps,
                )

                gate_r, gate_w = os.pipe()
                status_r, status_w = os.pipe()
                os.set_inheritable(gate_w, False)
                os.set_inheritable(status_r, False)

                inflight_spawn_future = loop.run_in_executor(
                    None,
                    self._spawn_gate_popen,
                    launch,
                    gate_r,
                    status_w,
                    sock_path,
                )
                proc = await self._race_with_cancel(
                    asyncio.shield(inflight_spawn_future), state.cancel_event
                )
                spawn_adopted = True

                # Detach raw O_NONBLOCK stdin FD immediately while BufferedWriter has 0 bytes.
                if proc.stdin is not None:
                    raw_stdin_fd = os.dup(proc.stdin.fileno())
                    os.set_inheritable(raw_stdin_fd, False)
                    os.set_blocking(raw_stdin_fd, False)
                    proc.stdin.close()
                    proc.stdin = None

                # Parent closes child-owned fds immediately so status_r sees EOF on gate exit.
                os.close(gate_r)
                gate_r = -1
                os.close(status_w)
                status_w = -1

                stdout_reader = asyncio.StreamReader(limit=STREAM_READER_LIMIT)
                stdout_transport, _ = await loop.connect_read_pipe(
                    lambda: asyncio.StreamReaderProtocol(stdout_reader), proc.stdout
                )
                stderr_reader = asyncio.StreamReader(limit=STREAM_READER_LIMIT)
                stderr_transport, _ = await loop.connect_read_pipe(
                    lambda: asyncio.StreamReaderProtocol(stderr_reader), proc.stderr
                )
                status_file = os.fdopen(status_r, "rb")
                status_r = -1
                status_reader = asyncio.StreamReader(limit=65536)
                status_transport, _ = await loop.connect_read_pipe(
                    lambda: asyncio.StreamReaderProtocol(status_reader), status_file
                )

                # Step 1: Read gate_ready on status_r (raced with cancel_event).
                ready_raw = await self._race_with_cancel(
                    status_reader.readline(), state.cancel_event
                )
                if not ready_raw:
                    raise CliTurnError("Subreaper gate exited before emitting gate_ready.")
                ready_obj = json.loads(ready_raw.decode("utf-8"))
                if ready_obj.get("event") != "gate_ready":
                    raise CliTurnError(f"Unexpected initial gate event: {ready_obj!r}")
                pgid = int(ready_obj["pgid"])
                runner_birth_id = str(ready_obj["birth_id"])
                if pgid != proc.pid:
                    raise CliTurnError(
                        f"Subreaper gate reported mismatched pgid ({pgid} != {proc.pid})."
                    )
                verified_stat = await asyncio.to_thread(read_proc_stat, proc.pid)
                if (
                    verified_stat is None
                    or verified_stat.pgrp != proc.pid
                    or verified_stat.starttime != runner_birth_id
                ):
                    raise CliTurnError(
                        "Subreaper gate identity failed /proc starttime/pgrp verification."
                    )

                # Step 2: Off-loop preflight via un-cancelled executor future + shield proxy.
                inflight_preflight_future = loop.run_in_executor(
                    None,
                    self._run_preflight_sync,
                    state,
                    launch,
                    turn_llm_dir,
                    vetted_mcps,
                    pgid,
                    runner_birth_id,
                    runner_boot_id,
                    abort_preflight,
                )
                shield_waiter = asyncio.ensure_future(asyncio.shield(inflight_preflight_future))
                cancel_waiter = asyncio.create_task(state.cancel_event.wait())
                try:
                    done_pf, _ = await asyncio.wait(
                        {shield_waiter, cancel_waiter},
                        return_when=asyncio.FIRST_COMPLETED,
                    )
                    if cancel_waiter in done_pf or state.cancel_event.is_set():
                        abort_preflight.set()
                        shield_waiter.cancel()
                        try:
                            await shield_waiter
                        except (asyncio.CancelledError, Exception):
                            pass
                        raise _AttemptCancelled()
                    (
                        baseline_coach_digest,
                        agy_baseline_shas,
                        agy_root_dev_ino,
                        agy_dst_existed,
                    ) = shield_waiter.result()
                finally:
                    if not cancel_waiter.done():
                        cancel_waiter.cancel()
                        try:
                            await cancel_waiter
                        except asyncio.CancelledError:
                            pass
                    if not shield_waiter.done():
                        shield_waiter.cancel()
                        try:
                            await shield_waiter
                        except (asyncio.CancelledError, Exception):
                            pass

                # Step 3: Start status_r, stderr, and nonblocking stdin tasks before gate_w release.
                async def _read_cli_exit() -> int | None:
                    while True:
                        line = await status_reader.readline()
                        if not line:
                            return None
                        try:
                            ev = json.loads(line.decode("utf-8", errors="replace"))
                        except ValueError:
                            continue
                        if ev.get("event") == "cli_exit":
                            rc_val = ev.get("cli_returncode")
                            return int(rc_val) if rc_val is not None else 1

                async def _drain_stderr() -> None:
                    while True:
                        chunk = await stderr_reader.read(8192)
                        if not chunk:
                            return
                        stderr_tail.extend(chunk)
                        if len(stderr_tail) > STDERR_TAIL_BYTES:
                            del stderr_tail[: len(stderr_tail) - STDERR_TAIL_BYTES]

                status_task = asyncio.create_task(_read_cli_exit())
                stderr_task = asyncio.create_task(_drain_stderr())
                stream_tasks.extend([status_task, stderr_task])

                if launch.stdin_bytes is not None and raw_stdin_fd >= 0:
                    owned_stdin_fd = raw_stdin_fd
                    raw_stdin_fd = -1
                    stdin_task = asyncio.create_task(
                        self._write_raw_stdin_nonblocking(
                            loop, owned_stdin_fd, launch.stdin_bytes, state.cancel_event
                        )
                    )
                    stream_tasks.append(stdin_task)

                # Step 4: Publish (proc, pgid) under coordinator.lock and release gate_w.
                async with self.lock:
                    state.proc = proc
                    state.pgid = pgid
                    state.birth_id = runner_birth_id
                    state.boot_id = runner_boot_id
                    if state.cancel_requested or state.cancel_event.is_set():
                        raise _AttemptCancelled()
                    os.write(gate_w, b"1")
                    os.close(gate_w)
                    gate_w = -1
                    released = True

                # Step 5: Stream NDJSON frames, racing every wait against cancel_event.
                parser = NdjsonStreamParser(state.provider)

                async def _consume_stdout_line(raw_bytes: bytes) -> None:
                    nonlocal outcome_session_id
                    try:
                        text_line = raw_bytes.decode("utf-8").strip()
                    except UnicodeDecodeError as exc:
                        raise CliTurnError("CLI emitted an oversized or invalid stream frame") from exc
                    if not text_line:
                        return
                    try:
                        obj = json.loads(text_line)
                    except json.JSONDecodeError:
                        logger.warning(
                            "Skipping malformed CLI stream JSON line: %s", text_line[:160]
                        )
                        return
                    if not isinstance(obj, dict):
                        return
                    upd = parser.feed_obj(obj)
                    if parser.session_id:
                        outcome_session_id = parser.session_id
                    if upd.progress_step:
                        await asyncio.to_thread(
                            update_message_progress,
                            self.acc,
                            message_id=state.message_id,
                            attempt_id=state.attempt_id,
                            progress_step=upd.progress_step,
                        )

                async def _drain_early_exit_stdout(
                    pending_line_task: asyncio.Task | None,
                ) -> None:
                    cur_task = pending_line_task
                    try:
                        async with asyncio.timeout(EARLY_EXIT_STDOUT_DRAIN_SEC):
                            if cur_task is not None:
                                first_raw = await self._race_with_cancel(
                                    cur_task, state.cancel_event
                                )
                                cur_task = None
                                if not first_raw:
                                    return
                                await _consume_stdout_line(first_raw)
                            while not parser.completed:
                                cur_task = asyncio.create_task(stdout_reader.readline())
                                nxt_raw = await self._race_with_cancel(
                                    cur_task, state.cancel_event
                                )
                                cur_task = None
                                if not nxt_raw:
                                    return
                                await _consume_stdout_line(nxt_raw)
                    except (ValueError, asyncio.LimitOverrunError, UnicodeDecodeError) as exc:
                        raise CliTurnError(
                            "CLI emitted an oversized or invalid stream frame"
                        ) from exc
                    except TimeoutError:
                        pass
                    finally:
                        if cur_task is not None and not cur_task.done():
                            cur_task.cancel()
                            try:
                                await cur_task
                            except (asyncio.CancelledError, Exception):
                                pass

                while not parser.completed:
                    if state.cancel_event.is_set():
                        raise _AttemptCancelled()
                    if status_task.done():
                        await _drain_early_exit_stdout(None)
                        break

                    line_task: asyncio.Task | None = None
                    line_handed_to_drain = False
                    cancel_w: asyncio.Task | None = None
                    try:
                        line_task = asyncio.create_task(stdout_reader.readline())
                        cancel_w = asyncio.create_task(state.cancel_event.wait())
                        wait_set: set[asyncio.Future] = {line_task, cancel_w, status_task}
                        done_s, _ = await asyncio.wait(
                            wait_set, return_when=asyncio.FIRST_COMPLETED
                        )

                        if state.cancel_event.is_set():
                            raise _AttemptCancelled()

                        if line_task in done_s:
                            try:
                                raw_line = line_task.result()
                            except (ValueError, asyncio.LimitOverrunError, UnicodeDecodeError) as exc:
                                raise CliTurnError(
                                    "CLI emitted an oversized or invalid stream frame"
                                ) from exc
                            if not raw_line:
                                break
                            await _consume_stdout_line(raw_line)
                            if not parser.completed and status_task.done():
                                await _drain_early_exit_stdout(None)
                                break
                        else:
                            # status_task completed before line_task: bounded 250ms stdout drain.
                            line_handed_to_drain = True
                            await _drain_early_exit_stdout(line_task)
                            break
                    finally:
                        if cancel_w is not None and not cancel_w.done():
                            cancel_w.cancel()
                            try:
                                await cancel_w
                            except asyncio.CancelledError:
                                pass
                        if (
                            line_task is not None
                            and not line_handed_to_drain
                            and not line_task.done()
                        ):
                            line_task.cancel()
                            try:
                                await line_task
                            except (asyncio.CancelledError, Exception):
                                pass

                if state.cancel_event.is_set():
                    raise _AttemptCancelled()

                # Obtain CLI leader exit code (bounded 2s wait if terminal frame arrived first).
                cli_rc: int | None = None
                if status_task.done():
                    cli_rc = status_task.result()
                else:
                    try:
                        async with asyncio.timeout(POST_RESULT_STATUS_WAIT_SEC):
                            cli_rc = await self._race_with_cancel(
                                asyncio.shield(status_task), state.cancel_event
                            )
                    except TimeoutError:
                        cli_rc = None

                if state.cancel_event.is_set():
                    raise _AttemptCancelled()

                if parser.completed and cli_rc == 0 and not state.cancel_event.is_set():
                    cli_succeeded = True
                    outcome_status = "completed"
                    outcome_markdown = parser.response_markdown or ""
                    outcome_session_id = parser.session_id
                    outcome_cli_meta = parser.cli_metadata
                else:
                    err_tail = stderr_tail.decode("utf-8", errors="replace").strip()
                    if cli_rc is None:
                        raise CliTurnError(
                            "CLI process did not exit cleanly after emitting stream output."
                        )
                    if cli_rc != 0:
                        detail = f": {err_tail[:400]}" if err_tail else ""
                        raise CliTurnError(f"{state.provider} CLI failed (exit {cli_rc}){detail}")
                    detail = f": {err_tail[:400]}" if err_tail else ""
                    raise CliTurnError(
                        f"{state.provider} CLI exited without a valid terminal result{detail}"
                    )

        except _AttemptCancelled:
            abort_preflight.set()
            if not cli_succeeded:
                outcome_status = "cancelled"
                outcome_error = None
                outcome_markdown = None
        except TimeoutError:
            abort_preflight.set()
            if not cli_succeeded:
                if state.cancel_requested or state.cancel_event.is_set():
                    outcome_status = "cancelled"
                    outcome_error = None
                else:
                    outcome_status = "failed"
                    outcome_error = f"Assistant turn timed out after {state.turn_timeout_sec}s"
                outcome_markdown = None
        except (CliTurnError, AgyPreflightError, PromptTooLargeError) as exc:
            abort_preflight.set()
            if not cli_succeeded:
                outcome_status = "failed"
                outcome_error = str(exc)
                outcome_markdown = None
        except Exception as exc:
            abort_preflight.set()
            logger.exception("Unexpected error in run_attempt (%s)", state.attempt_id)
            if not cli_succeeded:
                outcome_status = "failed"
                outcome_error = f"Internal execution error: {exc}"
                outcome_markdown = None
        finally:
            # 0. Join any in-flight Popen spawn worker BEFORE closing raw pipe FDs.
            abort_preflight.set()
            if inflight_spawn_future is not None and not spawn_adopted:
                try:
                    proc = await asyncio.shield(inflight_spawn_future)
                    if proc is not None and proc.stdin is not None:
                        try:
                            proc.stdin.close()
                        except OSError:
                            pass
                        proc.stdin = None
                except Exception as sp_exc:
                    if outcome_status not in ("cancelled",) and not outcome_error:
                        outcome_status = "failed"
                        outcome_error = str(sp_exc)

            # 1. Join any in-flight preflight worker BEFORE touching gate_w, guard, or slot.
            if inflight_preflight_future is not None:
                try:
                    pf_digest, pf_agy_shas, pf_root_id, pf_dst_existed = await asyncio.shield(
                        inflight_preflight_future
                    )
                    if not baseline_coach_digest or baseline_coach_digest == EMPTY_COACH_PLAN_DIGEST:
                        baseline_coach_digest = pf_digest
                    if not agy_baseline_shas and pf_agy_shas:
                        agy_baseline_shas = pf_agy_shas
                    if agy_root_dev_ino is None and pf_root_id is not None:
                        agy_root_dev_ino = pf_root_id
                    if agy_dst_existed is None:
                        agy_dst_existed = pf_dst_existed
                except Exception as pf_exc:
                    if outcome_status not in ("cancelled",) and not outcome_error:
                        outcome_status = "failed"
                        outcome_error = str(pf_exc)

            # 2. Teardown process group (branched strictly on `released`).
            for fd in (gate_r, gate_w, status_w, raw_stdin_fd):
                if fd >= 0:
                    try:
                        os.close(fd)
                    except OSError:
                        pass
            gate_r = gate_w = status_w = raw_stdin_fd = -1

            drain_verified = False
            if not released:
                # Zero os.killpg calls (including zero signal-0 GroupState probes!).
                if proc is not None:
                    try:
                        await asyncio.to_thread(self._wait_proc_sync, proc)
                    except Exception:
                        pass
                try:
                    await asyncio.to_thread(self._unlink_missing_ok, sock_path)
                except OSError:
                    pass
                drain_verified = True
            else:
                if proc is not None and pgid is not None:
                    try:
                        drain_verified = await self._terminate_and_reap_released_group(
                            proc, pgid, runner_birth_id, runner_boot_id, sock_path
                        )
                    except Exception:
                        logger.exception(
                            "Error during released group teardown (%s)", state.attempt_id
                        )
                        drain_verified = False

            # 3. Bounded 1s stream task & pipe transport cleanup (never blocks event loop).
            for t in stream_tasks:
                if not t.done():
                    t.cancel()
            if stream_tasks:
                try:
                    await asyncio.wait_for(
                        asyncio.gather(*stream_tasks, return_exceptions=True),
                        timeout=PIPE_CLEANUP_TIMEOUT_SEC,
                    )
                except TimeoutError:
                    pass

            for tr in (stdout_transport, stderr_transport, status_transport):
                if tr is not None:
                    try:
                        tr.close()
                    except Exception:
                        pass
            if status_file is not None:
                try:
                    status_file.close()
                except OSError:
                    pass
            if status_r >= 0:
                try:
                    os.close(status_r)
                except OSError:
                    pass
            if proc is not None:
                pipes_to_close = [
                    p for p in (proc.stdin, proc.stdout, proc.stderr) if p is not None
                ]
                if pipes_to_close:

                    def _close_pipes_sync() -> None:
                        for p in pipes_to_close:
                            try:
                                p.close()
                            except OSError:
                                pass

                    try:
                        await asyncio.to_thread(_close_pipes_sync)
                    except Exception:
                        pass

            # 4. Two-phase agy *.md sync-back iff cli_succeeded == True and drain_verified.
            if (
                drain_verified
                and cli_succeeded
                and state.provider == "agy"
                and state.action == "apply"
                and launch is not None
                and launch.agy_workspace is not None
                and turn_llm_dir is not None
            ):
                try:
                    await asyncio.to_thread(
                        sync_agy_workspace_markdown_to_llm_dir,
                        launch.agy_workspace,
                        turn_llm_dir,
                        agy_baseline_shas,
                        expected_dst_dev_ino=agy_root_dev_ino,
                        dst_existed_at_start=agy_dst_existed,
                    )
                except Exception as sync_exc:
                    outcome_status = "failed"
                    outcome_error = str(sync_exc)
                    outcome_markdown = None

            # 5. Sample post-turn coach.db SHA-256 plan digest.
            if not released:
                coach_mutated = False
            else:
                try:
                    post_digest, post_ok = await asyncio.to_thread(
                        compute_coach_plan_digest, self.coach_db_path
                    )
                    coach_mutated = (not post_ok) or (post_digest != baseline_coach_digest)
                except Exception:
                    coach_mutated = True

            # 6. CommonMark AST [proposal] stripping on completed turns.
            has_proposal = False
            if outcome_status == "completed":
                outcome_markdown, has_proposal = parse_and_strip_proposal(
                    outcome_markdown or ""
                )

            # 7. Supervised, fenced guard unlink + receipt commit + slot release + done_event.
            # If subreaper descendant drain could NOT be verified on this boot (e.g. abnormal
            # SIGKILL of assistant_gate while an out-of-pgid grandchild may still run), fail
            # closed: retain .assistant_ro_guard and active_attempt without setting done_event.
            if drain_verified:
                await self._finalize_attempt_until_committed(
                    state=state,
                    sock_path=sock_path,
                    outcome_status=outcome_status,
                    outcome_markdown=outcome_markdown,
                    has_proposal=has_proposal,
                    outcome_session_id=outcome_session_id,
                    coach_mutated=coach_mutated,
                    outcome_error=outcome_error,
                    outcome_cli_meta=outcome_cli_meta,
                )
            else:
                logger.error(
                    "Subreaper descendant drain unverified for %s; remaining fail-closed",
                    state.attempt_id,
                )

    # -------------------- Strict `3.5s` `/stop` & Lifespan Shutdown --------------------

    def _start_or_reuse_orphan_cancel_locked(
        self,
        db_row: dict[str, Any],
    ) -> _OrphanTaskEntry:
        attempt_id = str(db_row["attempt_id"])
        existing = self.orphan_tasks.get(attempt_id)
        if existing is not None:
            return existing

        entry = _OrphanTaskEntry(attempt_id=attempt_id)
        self.orphan_tasks[attempt_id] = entry

        async def _worker() -> None:
            try:
                pgid = db_row["runner_pgid"]
                birth_id = db_row["runner_birth_id"]
                boot_id = db_row["runner_boot_id"]
                sock_path = self.gate_sock_path(attempt_id)

                drained = await asyncio.to_thread(
                    self._is_orphan_verified_drained_sync,
                    attempt_id,
                    pgid,
                    birth_id,
                    boot_id,
                    0.0,
                )
                if not drained:
                    got_gone = False
                    if pgid and birth_id and boot_id == self._boot_id:
                        got_gone = await asyncio.to_thread(
                            request_orphan_gate_shutdown,
                            sock_path,
                            runner_pgid=int(pgid),
                            runner_birth_id=str(birth_id),
                            timeout_sec=2.6,
                        )
                    drained = await asyncio.to_thread(
                        self._is_orphan_verified_drained_sync,
                        attempt_id,
                        pgid,
                        birth_id,
                        boot_id,
                        0.5 if got_gone else 0.0,
                    )

                if not drained:
                    async with self.lock:
                        entry.receipt_box[0] = None
                        if self.orphan_tasks.get(attempt_id) is entry:
                            self.orphan_tasks.pop(attempt_id, None)
                        entry.done_event.set()
                    return

                await self.settle_orphan_turn(
                    message_id=int(db_row["id"]),
                    expected_attempt_id=attempt_id,
                    terminal_status="cancelled",
                    orphan_entry=entry,
                )
            except Exception:
                logger.exception("Unexpected error in orphan shutdown worker (%s)", attempt_id)
            finally:
                if not entry.done_event.is_set():
                    async with self.lock:
                        if self.orphan_tasks.get(attempt_id) is entry:
                            self.orphan_tasks.pop(attempt_id, None)
                        entry.done_event.set()

        entry.task = spawn(_worker())
        return entry

    async def stop_turn(self, thread_id: int, req_attempt_id: str) -> dict[str, Any]:
        """Stop an attempt inside a strict `3.5s` monotonic budget (zero post-deadline I/O)."""
        _reject_nul(req_attempt_id, "attempt_id")
        _check_sqlite_id_bounds(thread_id)
        trimmed_id = req_attempt_id.strip()
        if not trimmed_id:
            raise AssistantDomainError(422, "validation_error", "attempt_id must be non-empty.")

        try:
            async with asyncio.timeout(STOP_TIMEOUT_SEC):
                # 1. Pre-lock WAL read_transaction fast path.
                kind, payload = await asyncio.to_thread(
                    stop_fast_read, self.acc, thread_id, trimmed_id
                )
                if kind == "settled":
                    return payload

                # 2. Brief coordinator.lock section — released BEFORE awaiting done_event!
                async with self.lock:
                    kind2, payload2 = await asyncio.to_thread(
                        stop_fast_read, self.acc, thread_id, trimmed_id
                    )
                    if kind2 == "settled":
                        return payload2

                    if (
                        self.active_attempt is not None
                        and self.active_attempt.attempt_id == trimmed_id
                    ):
                        if self.active_attempt.thread_id != thread_id:
                            raise AssistantDomainError(
                                409,
                                "attempt_mismatch",
                                "attempt_id belongs to a different thread.",
                            )
                        st = self.active_attempt
                        st.cancel_requested = True
                        st.cancel_event.set()
                        wait_event = st.done_event
                        receipt_box = st.settled_receipt_box
                    else:
                        orphan_entry = self._start_or_reuse_orphan_cancel_locked(payload2)
                        wait_event = orphan_entry.done_event
                        receipt_box = orphan_entry.receipt_box

                # 3. Wait outside coordinator.lock (still inside the same 3.5s budget).
                await wait_event.wait()
                settled = receipt_box[0]
                if settled is not None:
                    return settled
                raise AssistantDomainError(
                    409,
                    "stop_in_progress",
                    "Turn termination is still in progress.",
                )
        except TimeoutError as exc:
            raise AssistantDomainError(
                409,
                "stop_in_progress",
                "Turn termination is still in progress.",
            ) from exc

    async def shutdown(self) -> None:
        """Lifespan shutdown hook: cancel and await any active turn via `released`-aware path."""
        self._shutting_down = True
        self._shutdown_event.set()
        wait_event: asyncio.Event | None = None
        runner_task: asyncio.Task | None = None
        async with self.lock:
            if self.active_attempt is not None:
                self.active_attempt.cancel_requested = True
                self.active_attempt.cancel_event.set()
                wait_event = self.active_attempt.done_event
                runner_task = self.active_attempt.runner_task

        if wait_event is not None:
            try:
                await asyncio.wait_for(wait_event.wait(), timeout=5.0)
            except TimeoutError:
                logger.warning("Assistant shutdown timed out waiting for active attempt teardown")
        if runner_task is not None and not runner_task.done():
            try:
                await asyncio.wait_for(asyncio.shield(runner_task), timeout=1.0)
            except (TimeoutError, Exception):
                pass


# ==================== Router Factory & 13 Endpoints ====================


def _get_client_zone(request: Request) -> tzinfo | None:
    return getattr(request.state, "client_zone", None)


def _domain_response(err: AssistantDomainError) -> JSONResponse:
    return JSONResponse(status_code=err.status_code, content=err.to_payload())


def create_router(
    db_path: Path,
    *,
    coach_db_path: Path | None = None,
    journal_db_path: Path | None = None,
    hr_db_path: Path | None = None,
    register_shutdown: Callable[[Callable[[], Awaitable[None]]], None] | None = None,
) -> APIRouter:
    """Build an isolated Assistant router closing over its own `DbAccessor` and coordinator."""
    resolved_db = Path(db_path).resolve()
    acc = DbAccessor(resolved_db, foreign_keys=True)
    init_assistant_db(acc)

    coordinator = AttemptCoordinator(
        acc=acc,
        data_dir=resolved_db.parent,
        coach_db_path=Path(coach_db_path or get_module_db_path("coach")).resolve(),
        journal_db_path=Path(journal_db_path or get_module_db_path("journal")).resolve(),
        hr_db_path=Path(hr_db_path or get_module_db_path("hr")).resolve(),
    )
    coordinator.recover_orphans_on_startup_sync()

    if register_shutdown is not None:
        register_shutdown(coordinator.shutdown)

    router = APIRouter()
    router.state_coordinator = coordinator  # exposed for targeted lifecycle tests

    @router.get("/config")
    async def api_get_config():
        try:
            cfg = await asyncio.to_thread(load_assistant_config)
        except AssistantConfigError as exc:
            return _domain_response(
                AssistantDomainError(422, "validation_error", str(exc))
            )
        return JSONResponse(content=serialize_config_for_wire(cfg))

    @router.get("/starters")
    async def api_get_starters():
        try:
            cfg = await asyncio.to_thread(load_assistant_config)
        except AssistantConfigError as exc:
            return _domain_response(
                AssistantDomainError(422, "validation_error", str(exc))
            )
        return JSONResponse(content=serialize_starters_for_wire(cfg))

    @router.get("/active")
    async def api_get_active():
        await coordinator.maybe_reap_ownerless_turn()
        envelope = await asyncio.to_thread(get_active_turn_envelope, acc)
        return JSONResponse(content=envelope)

    @router.get("/attempts/{attempt_id}")
    async def api_get_attempt(attempt_id: str):
        try:
            _reject_nul(attempt_id, "attempt_id")
        except AssistantDomainError as err:
            return _domain_response(err)
        data = await asyncio.to_thread(get_attempt_receipt_or_live, acc, attempt_id)
        if data is None:
            return _domain_response(
                AssistantDomainError(404, "attempt_not_found", "Attempt not found.")
            )
        return JSONResponse(content=data)

    @router.get("/threads")
    async def api_list_threads():
        await coordinator.maybe_reap_ownerless_turn()
        items = await asyncio.to_thread(list_threads, acc, 50)
        return JSONResponse(content=items)

    @router.get("/threads/{thread_id}")
    async def api_get_thread(thread_id: int):
        try:
            _check_sqlite_id_bounds(thread_id)
        except AssistantDomainError as err:
            return _domain_response(err)
        await coordinator.maybe_reap_ownerless_turn()
        detail = await asyncio.to_thread(get_thread_detail, acc, thread_id)
        if detail is None:
            return _domain_response(
                AssistantDomainError(404, "thread_not_found", "Thread not found.")
            )
        return JSONResponse(content=detail)

    @router.post("/threads")
    async def api_create_thread(req: CreateThreadRequest, request: Request):
        try:
            cid = _validate_client_request_id(req.client_request_id)
            _reject_nul(req.provider, "provider")
            _reject_nul(req.model, "model")
            _reject_nul(req.starter_id, "starter_id")
            _validate_message_and_sync_note(req.message, req.sync_note)

            method_path = "POST /threads"
            payload_hash = _compute_payload_hash(
                {
                    "provider": req.provider,
                    "model": req.model,
                    "starter_id": req.starter_id,
                    "sync_note": req.sync_note,
                    "message": req.message,
                }
            )
            local_date, clock_line = format_client_clock(_get_client_zone(request))

            # Speculative config + prompt validation (deferred until request_dedup misses!).
            deferred_err: AssistantDomainError | None = None
            cfg: AssistantRuntimeConfig | None = None
            resolved_pid = ""
            binary_path: Path | None = None
            resolved_model: str | None = None
            starter: dict[str, Any] | None = None
            spec_title = spec_display = spec_intent = spec_prompt = ""

            try:
                try:
                    cfg = await asyncio.to_thread(load_assistant_config)
                except AssistantConfigError as exc:
                    raise AssistantDomainError(422, "validation_error", str(exc)) from exc

                resolved_pid, binary_path, resolved_model = _resolve_provider_and_model(
                    cfg, req.provider, req.model
                )
                if req.starter_id is not None and req.starter_id.strip():
                    starter = cfg.get_starter(req.starter_id.strip())
                    if starter is None:
                        raise AssistantDomainError(
                            404, "starter_not_found", f"Unknown starter_id: {req.starter_id!r}"
                        )
                    if starter["requires_input"] and not (req.message and req.message.strip()):
                        raise AssistantDomainError(
                            422,
                            "validation_error",
                            f"Starter '{starter['id']}' requires a non-empty message.",
                        )
                elif not (req.message and req.message.strip()):
                    raise AssistantDomainError(
                        422, "validation_error", "message must not be blank."
                    )

                try:
                    intent_box: list[str] = []
                    spec_title, spec_display, spec_prompt = compose_turn1_prompt(
                        local_date=local_date,
                        clock_line=clock_line,
                        starter=starter,
                        user_message=req.message,
                        sync_note=req.sync_note,
                        intent_body_out=intent_box,
                    )
                    spec_intent = intent_box[0] if intent_box else spec_display
                except PromptTooLargeError as exc:
                    raise AssistantDomainError(422, "validation_error", str(exc)) from exc
            except AssistantDomainError as captured:
                deferred_err = captured

            def _commit_create(cur, active_mem):
                assert cfg is not None and binary_path is not None
                check_not_busy(cur, active_mem)
                now = get_utc_now()
                attempt_id = str(uuid.uuid4())
                starter_id_val = starter["id"] if starter is not None else None

                cur.execute(
                    """
                    INSERT INTO threads
                        (title, provider, model, provider_session_id, starter_id,
                         forked_from_id, open_proposal_message_id, coach_mutated,
                         created_at, updated_at)
                    VALUES (?, ?, ?, NULL, ?, NULL, NULL, 0, ?, ?)
                    """,
                    (spec_title, resolved_pid, resolved_model, starter_id_val, now, now),
                )
                thread_id = int(cur.lastrowid)

                cur.execute(
                    """
                    INSERT INTO messages
                        (thread_id, ordinal, role, action, display_text, intent_body, prompt_sent,
                         attempt_id, attempt_num, status, coach_mutated,
                         created_at, started_at, completed_at)
                    VALUES (?, 0, 'user', 'message', ?, ?, ?, '', 1, 'completed', 0, ?, ?, ?)
                    """,
                    (thread_id, spec_display, spec_intent, spec_prompt, now, now, now),
                )
                cur.execute(
                    """
                    INSERT INTO messages
                        (thread_id, ordinal, role, action, display_text, intent_body, prompt_sent,
                         attempt_id, attempt_num, status, coach_mutated,
                         created_at, started_at)
                    VALUES (?, 1, 'assistant', 'message', '', ?, ?, ?, 1, 'pending', 0, ?, ?)
                    """,
                    (thread_id, spec_intent, spec_prompt, attempt_id, now, now),
                )
                message_id = int(cur.lastrowid)

                receipt = {
                    "thread_id": thread_id,
                    "message_id": message_id,
                    "attempt_id": attempt_id,
                    "attempt_num": 1,
                    "started_at": now,
                    "status": "pending",
                }
                store_request_dedup(cur, cid, method_path, payload_hash, receipt, now)
                state = AttemptState(
                    thread_id=thread_id,
                    message_id=message_id,
                    ordinal=1,
                    attempt_id=attempt_id,
                    attempt_num=1,
                    provider=resolved_pid,
                    binary_path=binary_path,
                    model=resolved_model,
                    action="message",
                    provider_session_id=None,
                    prompt=spec_prompt,
                    turn_timeout_sec=cfg.turn_timeout_sec,
                    external_mcp_servers=cfg.external_mcp_servers,
                    turn_clock=clock_line,
                )
                return receipt, state

            receipt = await coordinator.admit_turn(
                client_request_id=cid,
                method_path=method_path,
                payload_hash=payload_hash,
                deferred_error=deferred_err,
                build_and_commit_fn=_commit_create,
            )
            return JSONResponse(status_code=201, content=receipt)
        except AssistantDomainError as err:
            return _domain_response(err)

    @router.post("/threads/{thread_id}/messages")
    async def api_post_message(thread_id: int, req: PostMessageRequest, request: Request):
        try:
            cid = _validate_client_request_id(req.client_request_id)
            _reject_nul(req.action, "action")
            _validate_message_and_sync_note(req.message, req.sync_note)

            action = "message" if req.action is None else req.action.strip()
            method_path = f"POST /threads/{thread_id}/messages"
            payload_hash = _compute_payload_hash(
                {
                    "action": action,
                    "proposal_message_id": req.proposal_message_id,
                    "sync_note": req.sync_note,
                    "message": req.message,
                }
            )
            _, clock_line = format_client_clock(_get_client_zone(request))

            # Speculative read & composition (errors deferred until request_dedup misses).
            cfg: AssistantRuntimeConfig | None = None
            config_err: AssistantDomainError | None = None
            try:
                _check_sqlite_id_bounds(thread_id)
                if action not in ("message", "apply"):
                    raise AssistantDomainError(
                        422, "validation_error", "action must be 'message' or 'apply'."
                    )
                _check_proposal_id_bounds(req.proposal_message_id)
                try:
                    cfg = await asyncio.to_thread(load_assistant_config)
                except AssistantConfigError as exc:
                    raise AssistantDomainError(422, "validation_error", str(exc)) from exc
                if action == "message" and not (req.message and req.message.strip()):
                    raise AssistantDomainError(
                        422, "validation_error", "message must not be blank."
                    )
            except AssistantDomainError as captured:
                config_err = captured

            # Speculative DB read to pre-compose prompt outside the SQLite write lock.
            spec_fp: tuple[Any, ...] | None = None
            spec_prepared: tuple[Any, ...] | None = None
            spec_err: AssistantDomainError | None = None
            if config_err is None:
                t_snap, m_snap = await asyncio.to_thread(
                    read_thread_internal_snapshot, acc, thread_id
                )
                spec_fp = _snapshot_fingerprint(t_snap, m_snap)
                try:
                    spec_prepared = _prepare_followup_from_rows(
                        cfg=cfg,
                        t_row=t_snap,
                        m_rows=m_snap,
                        action=action,
                        proposal_message_id=req.proposal_message_id,
                        user_message=req.message,
                        sync_note=req.sync_note,
                        clock_line=clock_line,
                    )
                except AssistantDomainError as captured:
                    spec_err = captured

            def _commit_message(cur, active_mem):
                if config_err is not None:
                    raise config_err
                assert cfg is not None
                t_row_raw = cur.execute(
                    "SELECT * FROM threads WHERE id = ?", (thread_id,)
                ).fetchone()
                t_dict = dict(t_row_raw) if t_row_raw is not None else None
                m_dicts = (
                    [
                        dict(m)
                        for m in cur.execute(
                            "SELECT * FROM messages WHERE thread_id = ? ORDER BY ordinal ASC",
                            (thread_id,),
                        ).fetchall()
                    ]
                    if t_dict is not None
                    else []
                )
                if _snapshot_fingerprint(t_dict, m_dicts) == spec_fp and (
                    spec_prepared is not None or spec_err is not None
                ):
                    if spec_err is not None:
                        raise spec_err
                    prepared = spec_prepared
                else:
                    prepared = _prepare_followup_from_rows(
                        cfg=cfg,
                        t_row=t_dict,
                        m_rows=m_dicts,
                        action=action,
                        proposal_message_id=req.proposal_message_id,
                        user_message=req.message,
                        sync_note=req.sync_note,
                        clock_line=clock_line,
                    )
                assert prepared is not None
                (
                    resolved_pid,
                    binary_path,
                    resolved_model,
                    provider_sid,
                    next_user_ord,
                    display_text,
                    intent_body,
                    composed_prompt,
                    consumed_prop_id,
                    snapshot_text,
                    effective_turn_clock,
                ) = prepared
                check_not_busy(cur, active_mem)

                now = get_utc_now()
                attempt_id = str(uuid.uuid4())
                asst_ord = next_user_ord + 1

                if action == "apply":
                    cur.execute(
                        """
                        UPDATE threads
                           SET open_proposal_message_id = NULL,
                               updated_at = ?
                         WHERE id = ?
                        """,
                        (now, thread_id),
                    )
                else:
                    cur.execute(
                        "UPDATE threads SET updated_at = ? WHERE id = ?",
                        (now, thread_id),
                    )

                cur.execute(
                    """
                    INSERT INTO messages
                        (thread_id, ordinal, role, action, consumed_proposal_id,
                         proposal_snapshot_text, display_text, intent_body, prompt_sent,
                         attempt_id, attempt_num, status, coach_mutated,
                         created_at, started_at, completed_at)
                    VALUES (?, ?, 'user', ?, ?, ?, ?, ?, ?, '', 1, 'completed', 0, ?, ?, ?)
                    """,
                    (
                        thread_id,
                        next_user_ord,
                        action,
                        consumed_prop_id,
                        snapshot_text,
                        display_text,
                        intent_body,
                        composed_prompt,
                        now,
                        now,
                        now,
                    ),
                )
                cur.execute(
                    """
                    INSERT INTO messages
                        (thread_id, ordinal, role, action, consumed_proposal_id,
                         proposal_snapshot_text, display_text, intent_body, prompt_sent,
                         attempt_id, attempt_num, status, coach_mutated,
                         created_at, started_at)
                    VALUES (?, ?, 'assistant', ?, ?, ?, '', ?, ?, ?, 1, 'pending', 0, ?, ?)
                    """,
                    (
                        thread_id,
                        asst_ord,
                        action,
                        consumed_prop_id,
                        snapshot_text,
                        intent_body,
                        composed_prompt,
                        attempt_id,
                        now,
                        now,
                    ),
                )
                message_id = int(cur.lastrowid)

                receipt = {
                    "thread_id": thread_id,
                    "message_id": message_id,
                    "attempt_id": attempt_id,
                    "attempt_num": 1,
                    "started_at": now,
                    "status": "pending",
                }
                store_request_dedup(cur, cid, method_path, payload_hash, receipt, now)
                state = AttemptState(
                    thread_id=thread_id,
                    message_id=message_id,
                    ordinal=asst_ord,
                    attempt_id=attempt_id,
                    attempt_num=1,
                    provider=resolved_pid,
                    binary_path=binary_path,
                    model=resolved_model,
                    action=action,
                    provider_session_id=provider_sid,
                    prompt=composed_prompt,
                    turn_timeout_sec=cfg.turn_timeout_sec,
                    external_mcp_servers=cfg.external_mcp_servers,
                    turn_clock=effective_turn_clock,
                )
                return receipt, state

            # Note: deferred_error is only passed for stateless/config errors; mutable DB
            # errors re-verify inside `_commit_message` after `request_dedup` misses!
            receipt = await coordinator.admit_turn(
                client_request_id=cid,
                method_path=method_path,
                payload_hash=payload_hash,
                deferred_error=config_err,
                build_and_commit_fn=_commit_message,
            )
            return JSONResponse(status_code=201, content=receipt)
        except AssistantDomainError as err:
            return _domain_response(err)

    @router.post("/threads/{thread_id}/stop")
    async def api_stop_turn(thread_id: int, req: StopTurnRequest):
        try:
            res = await coordinator.stop_turn(thread_id, req.attempt_id)
            return JSONResponse(content=res)
        except AssistantDomainError as err:
            return _domain_response(err)

    @router.post("/threads/{thread_id}/retry")
    async def api_retry_turn(thread_id: int, req: RetryTurnRequest, request: Request):
        try:
            cid = _validate_client_request_id(req.client_request_id)
            _reject_nul(req.expected_attempt_id, "expected_attempt_id")
            _validate_message_and_sync_note(None, req.sync_note)
            expected_aid = req.expected_attempt_id.strip()

            method_path = f"POST /threads/{thread_id}/retry"
            payload_hash = _compute_payload_hash(
                {
                    "expected_attempt_id": expected_aid,
                    "sync_note": req.sync_note,
                }
            )
            local_date, clock_line = format_client_clock(_get_client_zone(request))

            cfg: AssistantRuntimeConfig | None = None
            config_err: AssistantDomainError | None = None
            try:
                _check_sqlite_id_bounds(thread_id)
                if not expected_aid:
                    raise AssistantDomainError(
                        422, "validation_error", "expected_attempt_id must be non-empty."
                    )
                try:
                    cfg = await asyncio.to_thread(load_assistant_config)
                except AssistantConfigError as exc:
                    raise AssistantDomainError(422, "validation_error", str(exc)) from exc
            except AssistantDomainError as captured:
                config_err = captured

            spec_fp: tuple[Any, ...] | None = None
            spec_prepared: tuple[Any, ...] | None = None
            spec_err: AssistantDomainError | None = None
            if config_err is None:
                t_snap, m_snap = await asyncio.to_thread(
                    read_thread_internal_snapshot, acc, thread_id
                )
                spec_fp = _snapshot_fingerprint(t_snap, m_snap)
                try:
                    spec_prepared = _prepare_retry_from_rows(
                        cfg=cfg,
                        t_row=t_snap,
                        m_rows=m_snap,
                        expected_attempt_id=expected_aid,
                        local_date=local_date,
                        clock_line=clock_line,
                        sync_note=req.sync_note,
                    )
                except AssistantDomainError as captured:
                    spec_err = captured

            def _commit_retry(cur, active_mem):
                if config_err is not None:
                    raise config_err
                assert cfg is not None
                t_row_raw = cur.execute(
                    "SELECT * FROM threads WHERE id = ?", (thread_id,)
                ).fetchone()
                t_dict = dict(t_row_raw) if t_row_raw is not None else None
                m_dicts = (
                    [
                        dict(m)
                        for m in cur.execute(
                            "SELECT * FROM messages WHERE thread_id = ? ORDER BY ordinal ASC",
                            (thread_id,),
                        ).fetchall()
                    ]
                    if t_dict is not None
                    else []
                )
                if _snapshot_fingerprint(t_dict, m_dicts) == spec_fp and (
                    spec_prepared is not None or spec_err is not None
                ):
                    if spec_err is not None:
                        raise spec_err
                    prepared = spec_prepared
                else:
                    prepared = _prepare_retry_from_rows(
                        cfg=cfg,
                        t_row=t_dict,
                        m_rows=m_dicts,
                        expected_attempt_id=expected_aid,
                        local_date=local_date,
                        clock_line=clock_line,
                        sync_note=req.sync_note,
                    )
                assert prepared is not None
                (
                    resolved_pid,
                    binary_path,
                    resolved_model,
                    provider_sid,
                    target_msg,
                    retry_prompt,
                    effective_turn_clock,
                ) = prepared
                check_not_busy(cur, active_mem)

                now = get_utc_now()
                new_attempt_id = str(uuid.uuid4())
                new_attempt_num = int(target_msg["attempt_num"]) + 1
                msg_id = int(target_msg["id"])
                msg_ord = int(target_msg["ordinal"])
                msg_action = str(target_msg["action"])

                cur.execute(
                    """
                    UPDATE messages
                       SET attempt_id = ?,
                           attempt_num = ?,
                           status = 'pending',
                           progress_step = NULL,
                           response_markdown = NULL,
                           runner_pgid = NULL,
                           runner_birth_id = NULL,
                           runner_boot_id = NULL,
                           coach_mutated = 0,
                           error_message = NULL,
                           cli_metadata = NULL,
                           started_at = ?,
                           completed_at = NULL
                     WHERE id = ?
                    """,
                    (new_attempt_id, new_attempt_num, now, msg_id),
                )
                cur.execute(
                    "UPDATE threads SET updated_at = ? WHERE id = ?",
                    (now, thread_id),
                )

                receipt = {
                    "thread_id": thread_id,
                    "message_id": msg_id,
                    "attempt_id": new_attempt_id,
                    "attempt_num": new_attempt_num,
                    "started_at": now,
                    "status": "pending",
                }
                store_request_dedup(cur, cid, method_path, payload_hash, receipt, now)
                state = AttemptState(
                    thread_id=thread_id,
                    message_id=msg_id,
                    ordinal=msg_ord,
                    attempt_id=new_attempt_id,
                    attempt_num=new_attempt_num,
                    provider=resolved_pid,
                    binary_path=binary_path,
                    model=resolved_model,
                    action=msg_action,
                    provider_session_id=provider_sid,
                    prompt=retry_prompt,
                    turn_timeout_sec=cfg.turn_timeout_sec,
                    external_mcp_servers=cfg.external_mcp_servers,
                    turn_clock=effective_turn_clock,
                )
                return receipt, state

            receipt = await coordinator.admit_turn(
                client_request_id=cid,
                method_path=method_path,
                payload_hash=payload_hash,
                deferred_error=config_err,
                build_and_commit_fn=_commit_retry,
            )
            return JSONResponse(status_code=201, content=receipt)
        except AssistantDomainError as err:
            return _domain_response(err)

    @router.post("/threads/{thread_id}/fork")
    async def api_fork_thread(thread_id: int, req: ForkThreadRequest, request: Request):
        try:
            cid = _validate_client_request_id(req.client_request_id)
            _reject_nul(req.provider, "provider")
            _reject_nul(req.model, "model")
            _reject_nul(req.action, "action")
            _reject_nul(req.expected_attempt_id, "expected_attempt_id")
            _validate_message_and_sync_note(req.message, req.sync_note)

            fork_action = req.action.strip()
            method_path = f"POST /threads/{thread_id}/fork"
            payload_hash = _compute_payload_hash(
                {
                    "provider": req.provider,
                    "model": req.model,
                    "action": fork_action,
                    "proposal_message_id": req.proposal_message_id,
                    "expected_attempt_id": req.expected_attempt_id,
                    "sync_note": req.sync_note,
                    "message": req.message,
                }
            )
            local_date, clock_line = format_client_clock(_get_client_zone(request))

            cfg: AssistantRuntimeConfig | None = None
            config_err: AssistantDomainError | None = None
            try:
                _check_sqlite_id_bounds(thread_id)
                if fork_action not in ("message", "apply", "recover"):
                    raise AssistantDomainError(
                        422,
                        "validation_error",
                        "action must be 'message', 'apply', or 'recover'.",
                    )
                _check_proposal_id_bounds(req.proposal_message_id)
                try:
                    cfg = await asyncio.to_thread(load_assistant_config)
                except AssistantConfigError as exc:
                    raise AssistantDomainError(422, "validation_error", str(exc)) from exc
                if fork_action == "message" and not (req.message and req.message.strip()):
                    raise AssistantDomainError(
                        422, "validation_error", "message must not be blank for fork(message)."
                    )
            except AssistantDomainError as captured:
                config_err = captured

            spec_fp: tuple[Any, ...] | None = None
            spec_prepared: tuple[Any, ...] | None = None
            spec_err: AssistantDomainError | None = None
            if config_err is None:
                t_snap, m_snap = await asyncio.to_thread(
                    read_thread_internal_snapshot, acc, thread_id
                )
                spec_fp = _snapshot_fingerprint(t_snap, m_snap)
                try:
                    spec_prepared = _prepare_fork_from_rows(
                        cfg=cfg,
                        source_thread=t_snap,
                        source_messages=m_snap,
                        provider=req.provider,
                        model=req.model,
                        fork_action=fork_action,
                        proposal_message_id=req.proposal_message_id,
                        expected_attempt_id=req.expected_attempt_id,
                        user_message=req.message,
                        sync_note=req.sync_note,
                        local_date=local_date,
                        clock_line=clock_line,
                    )
                except AssistantDomainError as captured:
                    spec_err = captured

            def _commit_fork(cur, active_mem):
                if config_err is not None:
                    raise config_err
                assert cfg is not None
                t_row_raw = cur.execute(
                    "SELECT * FROM threads WHERE id = ?", (thread_id,)
                ).fetchone()
                t_dict = dict(t_row_raw) if t_row_raw is not None else None
                m_dicts = (
                    [
                        dict(m)
                        for m in cur.execute(
                            "SELECT * FROM messages WHERE thread_id = ? ORDER BY ordinal ASC",
                            (thread_id,),
                        ).fetchall()
                    ]
                    if t_dict is not None
                    else []
                )
                if _snapshot_fingerprint(t_dict, m_dicts) == spec_fp and (
                    spec_prepared is not None or spec_err is not None
                ):
                    if spec_err is not None:
                        raise spec_err
                    prepared = spec_prepared
                else:
                    prepared = _prepare_fork_from_rows(
                        cfg=cfg,
                        source_thread=t_dict,
                        source_messages=m_dicts,
                        provider=req.provider,
                        model=req.model,
                        fork_action=fork_action,
                        proposal_message_id=req.proposal_message_id,
                        expected_attempt_id=req.expected_attempt_id,
                        user_message=req.message,
                        sync_note=req.sync_note,
                        local_date=local_date,
                        clock_line=clock_line,
                    )
                assert prepared is not None
                (
                    resolved_pid,
                    binary_path,
                    resolved_model,
                    new_title,
                    effective_action,
                    display_text,
                    intent_body,
                    prior_pairs_json,
                    composed_prompt,
                    consumed_prop_id,
                    snapshot_text,
                    clear_source_proposal,
                    effective_turn_clock,
                ) = prepared
                check_not_busy(cur, active_mem)

                now = get_utc_now()
                attempt_id = str(uuid.uuid4())

                if clear_source_proposal:
                    cur.execute(
                        """
                        UPDATE threads
                           SET open_proposal_message_id = NULL,
                               updated_at = ?
                         WHERE id = ?
                        """,
                        (now, thread_id),
                    )

                cur.execute(
                    """
                    INSERT INTO threads
                        (title, provider, model, provider_session_id, starter_id,
                         forked_from_id, open_proposal_message_id, coach_mutated,
                         created_at, updated_at)
                    VALUES (?, ?, ?, NULL, NULL, ?, NULL, 0, ?, ?)
                    """,
                    (new_title, resolved_pid, resolved_model, thread_id, now, now),
                )
                new_thread_id = int(cur.lastrowid)

                cur.execute(
                    """
                    INSERT INTO messages
                        (thread_id, ordinal, role, action, consumed_proposal_id,
                         proposal_snapshot_text, display_text, intent_body,
                         prior_pairs_json, prompt_sent,
                         attempt_id, attempt_num, status, coach_mutated,
                         created_at, started_at, completed_at)
                    VALUES (?, 0, 'user', ?, ?, ?, ?, ?, ?, ?, '', 1, 'completed', 0, ?, ?, ?)
                    """,
                    (
                        new_thread_id,
                        effective_action,
                        consumed_prop_id,
                        snapshot_text,
                        display_text,
                        intent_body,
                        prior_pairs_json,
                        composed_prompt,
                        now,
                        now,
                        now,
                    ),
                )
                cur.execute(
                    """
                    INSERT INTO messages
                        (thread_id, ordinal, role, action, consumed_proposal_id,
                         proposal_snapshot_text, display_text, intent_body,
                         prior_pairs_json, prompt_sent,
                         attempt_id, attempt_num, status, coach_mutated,
                         created_at, started_at)
                    VALUES (?, 1, 'assistant', ?, ?, ?, '', ?, ?, ?, ?, 1, 'pending', 0, ?, ?)
                    """,
                    (
                        new_thread_id,
                        effective_action,
                        consumed_prop_id,
                        snapshot_text,
                        intent_body,
                        prior_pairs_json,
                        composed_prompt,
                        attempt_id,
                        now,
                        now,
                    ),
                )
                message_id = int(cur.lastrowid)

                receipt = {
                    "thread_id": new_thread_id,
                    "message_id": message_id,
                    "attempt_id": attempt_id,
                    "attempt_num": 1,
                    "started_at": now,
                    "status": "pending",
                }
                store_request_dedup(cur, cid, method_path, payload_hash, receipt, now)
                state = AttemptState(
                    thread_id=new_thread_id,
                    message_id=message_id,
                    ordinal=1,
                    attempt_id=attempt_id,
                    attempt_num=1,
                    provider=resolved_pid,
                    binary_path=binary_path,
                    model=resolved_model,
                    action=effective_action,
                    provider_session_id=None,
                    prompt=composed_prompt,
                    turn_timeout_sec=cfg.turn_timeout_sec,
                    external_mcp_servers=cfg.external_mcp_servers,
                    turn_clock=effective_turn_clock,
                )
                return receipt, state

            receipt = await coordinator.admit_turn(
                client_request_id=cid,
                method_path=method_path,
                payload_hash=payload_hash,
                deferred_error=config_err,
                build_and_commit_fn=_commit_fork,
            )
            return JSONResponse(status_code=201, content=receipt)
        except AssistantDomainError as err:
            return _domain_response(err)

    @router.post("/threads/{thread_id}/dismiss-proposal")
    async def api_dismiss_proposal(
        thread_id: int,
        req: DismissProposalRequest | None = Body(default=None),
    ):
        try:
            _check_sqlite_id_bounds(thread_id)
            prop_id = req.proposal_message_id if req is not None else None
            if prop_id is not None and (prop_id < 1 or prop_id > SQLITE_MAX_INT64):
                prop_id = -1  # guaranteed mismatch after verifying thread exists
            res = await asyncio.to_thread(dismiss_proposal_tx, acc, thread_id, prop_id)
            return JSONResponse(content=res)
        except AssistantDomainError as err:
            return _domain_response(err)

    @router.delete("/threads/{thread_id}")
    async def api_delete_thread(thread_id: int):
        try:
            _check_sqlite_id_bounds(thread_id)
            await coordinator.maybe_reap_ownerless_turn()
            async with coordinator.lock:
                active_tid = (
                    coordinator.active_attempt.thread_id
                    if coordinator.active_attempt is not None
                    else None
                )
                res = await asyncio.to_thread(delete_thread_tx, acc, thread_id, active_tid)
            return JSONResponse(content=res)
        except AssistantDomainError as err:
            return _domain_response(err)

    return router


# ==================== Domain Preparation Helpers ====================


def _prepare_followup_from_rows(
    *,
    cfg: AssistantRuntimeConfig,
    t_row: dict[str, Any] | None,
    m_rows: list[dict[str, Any]],
    action: str,
    proposal_message_id: int | None,
    user_message: str | None,
    sync_note: str | None,
    clock_line: str,
) -> tuple[str, Path, str | None, str, int, str, str, str, int | None, str | None, str]:
    if t_row is None:
        raise AssistantDomainError(404, "thread_not_found", "Thread not found.")

    resolved_pid, binary_path, resolved_model = _resolve_provider_and_model(
        cfg, str(t_row["provider"]), t_row["model"]
    )
    provider_sid = t_row["provider_session_id"]
    if not provider_sid:
        raise AssistantDomainError(
            409,
            "unresumable_thread",
            "Thread does not have a resumable provider session.",
        )

    consumed_prop_id: int | None = None
    snapshot_text: str | None = None
    effective_turn_clock = clock_line
    if action == "apply":
        open_id = t_row["open_proposal_message_id"]
        if proposal_message_id is None or open_id is None or int(open_id) != proposal_message_id:
            raise AssistantDomainError(
                409,
                "stale_proposal",
                "Open proposal does not match proposal_message_id.",
            )
        prop_msg = next((m for m in m_rows if int(m["id"]) == proposal_message_id), None)
        if prop_msg is None:
            raise AssistantDomainError(
                409, "stale_proposal", "Referenced proposal message was not found."
            )
        consumed_prop_id = proposal_message_id
        prop_clock = extract_turn_clock_from_message(
            prop_msg.get("prompt_sent"),
            prop_msg.get("cli_metadata"),
        )
        effective_turn_clock = prop_clock or clock_line
        snapshot_text = build_proposal_snapshot(
            str(prop_msg["response_markdown"] or ""),
            str(prop_msg["completed_at"] or prop_msg["created_at"]),
            prop_clock,
        )

    next_user_ord = (int(m_rows[-1]["ordinal"]) + 1) if m_rows else 0
    try:
        intent_box: list[str] = []
        display_text, composed_prompt = compose_followup_prompt(
            action=action,
            clock_line=clock_line,
            user_message=user_message,
            sync_note=sync_note,
            proposal_snapshot_text=snapshot_text,
            intent_body_out=intent_box,
        )
        intent_body = intent_box[0] if intent_box else display_text
    except PromptTooLargeError as exc:
        raise AssistantDomainError(422, "validation_error", str(exc)) from exc

    return (
        resolved_pid,
        binary_path,
        resolved_model,
        str(provider_sid),
        next_user_ord,
        display_text,
        intent_body,
        composed_prompt,
        consumed_prop_id,
        snapshot_text,
        effective_turn_clock,
    )


def _extract_snapshot_clock(snapshot_text: str | None) -> str | None:
    if not snapshot_text:
        return None
    prefix = "Proposal original local date/time context:"
    for line in snapshot_text.splitlines():
        if line.startswith(prefix):
            val = line[len(prefix) :].strip()
            if val:
                return val
    return None


def _prepare_retry_from_rows(
    *,
    cfg: AssistantRuntimeConfig,
    t_row: dict[str, Any] | None,
    m_rows: list[dict[str, Any]],
    expected_attempt_id: str,
    local_date: str | None = None,
    clock_line: str,
    sync_note: str | None,
) -> tuple[str, Path, str | None, str | None, dict[str, Any], str, str]:
    if t_row is None:
        raise AssistantDomainError(404, "thread_not_found", "Thread not found.")

    resolved_pid, binary_path, resolved_model = _resolve_provider_and_model(
        cfg, str(t_row["provider"]), t_row["model"]
    )
    latest_asst = next((m for m in reversed(m_rows) if m["role"] == "assistant"), None)
    if latest_asst is None:
        raise AssistantDomainError(
            409, "invalid_retry_state", "Thread has no assistant turn to retry."
        )
    if str(latest_asst["attempt_id"]) != expected_attempt_id:
        raise AssistantDomainError(
            409,
            "attempt_mismatch",
            "expected_attempt_id does not match the thread's latest attempt.",
        )
    if latest_asst["status"] not in ("failed", "cancelled"):
        raise AssistantDomainError(
            409,
            "invalid_retry_state",
            "Only failed or cancelled turns can be retried.",
        )

    ordinal = int(latest_asst["ordinal"])
    provider_sid: str | None = None
    if ordinal >= 3:
        provider_sid = t_row["provider_session_id"]
        if not provider_sid:
            raise AssistantDomainError(
                409,
                "unresumable_thread",
                "Cannot retry Turn 2+ without a resumable provider session.",
            )

    paired_user = next(
        (m for m in m_rows if m["role"] == "user" and int(m["ordinal"]) == ordinal - 1),
        None,
    )
    user_display = str(paired_user["display_text"]) if paired_user else ""
    canonical_intent = latest_asst.get("intent_body")
    if canonical_intent is None and paired_user is not None:
        canonical_intent = paired_user.get("intent_body")
    canonical_prior = decode_prior_pairs_json(latest_asst.get("prior_pairs_json"))
    if canonical_prior is None and paired_user is not None:
        canonical_prior = decode_prior_pairs_json(paired_user.get("prior_pairs_json"))

    msg_action = str(latest_asst["action"])
    if msg_action == "apply":
        effective_turn_clock = (
            _extract_snapshot_clock(latest_asst.get("proposal_snapshot_text"))
            or extract_turn_clock_from_message(
                latest_asst.get("prompt_sent"), latest_asst.get("cli_metadata")
            )
            or clock_line
        )
    else:
        effective_turn_clock = clock_line

    try:
        retry_prompt = compose_retry_prompt(
            original_prompt_sent=str(latest_asst["prompt_sent"] or ""),
            user_display_text=user_display,
            action=msg_action,
            ordinal=ordinal,
            thread_coach_mutated=bool(t_row["coach_mutated"]),
            proposal_snapshot_text=latest_asst["proposal_snapshot_text"],
            local_date=local_date,
            clock_line=clock_line,
            sync_note=sync_note,
            canonical_intent_body=canonical_intent,
            canonical_prior_pairs=canonical_prior,
        )
    except PromptTooLargeError as exc:
        raise AssistantDomainError(422, "validation_error", str(exc)) from exc

    return (
        resolved_pid,
        binary_path,
        resolved_model,
        str(provider_sid) if provider_sid else None,
        latest_asst,
        retry_prompt,
        effective_turn_clock,
    )


def _extract_completed_turn_pairs(
    m_rows: list[dict[str, Any]],
    *,
    exclude_tail_assistant_id: int | None = None,
) -> list[tuple[str, str]]:
    by_ord = {int(m["ordinal"]): m for m in m_rows}
    pairs: list[tuple[str, str]] = []
    for m in m_rows:
        if m["role"] != "assistant":
            continue
        if exclude_tail_assistant_id is not None and int(m["id"]) == exclude_tail_assistant_id:
            continue
        if m["status"] != "completed":
            continue
        u = by_ord.get(int(m["ordinal"]) - 1)
        u_text = str(u["display_text"]) if u else ""
        a_text = str(m["response_markdown"] or "")
        pairs.append((u_text, a_text))
    return pairs


def _prepare_fork_from_rows(
    *,
    cfg: AssistantRuntimeConfig,
    source_thread: dict[str, Any] | None,
    source_messages: list[dict[str, Any]],
    provider: str,
    model: str | None,
    fork_action: str,
    proposal_message_id: int | None,
    expected_attempt_id: str | None,
    user_message: str | None,
    sync_note: str | None,
    local_date: str,
    clock_line: str,
) -> tuple[str, Path, str | None, str, str, str, str, str, int | None, str | None, bool, str]:
    if source_thread is None:
        raise AssistantDomainError(404, "thread_not_found", "Thread not found.")

    resolved_pid, binary_path, resolved_model = _resolve_provider_and_model(
        cfg, provider, model
    )

    consumed_prop_id: int | None = None
    snapshot_text: str | None = None
    failed_user_display: str | None = None
    failed_user_intent: str | None = None
    failed_turn_action: str | None = None
    exclude_asst_id: int | None = None
    clear_source_proposal = False
    inherited_prior_pairs: list[tuple[str, str]] = []

    if fork_action == "recover":
        if not expected_attempt_id or not expected_attempt_id.strip():
            raise AssistantDomainError(
                422,
                "validation_error",
                "expected_attempt_id is required when fork action is 'recover'.",
            )
        latest_asst = next(
            (m for m in reversed(source_messages) if m["role"] == "assistant"),
            None,
        )
        if latest_asst is None:
            raise AssistantDomainError(
                409, "invalid_retry_state", "Source thread has no assistant turn to recover."
            )
        if str(latest_asst["attempt_id"]) != expected_attempt_id.strip():
            raise AssistantDomainError(
                409,
                "attempt_mismatch",
                "expected_attempt_id does not match the source thread's latest attempt.",
            )
        if latest_asst["status"] not in ("failed", "cancelled"):
            raise AssistantDomainError(
                409,
                "invalid_retry_state",
                "Only failed or cancelled turns can be recovered via fork(recover).",
            )
        exclude_asst_id = int(latest_asst["id"])
        failed_turn_action = str(latest_asst["action"])
        snapshot_text = latest_asst["proposal_snapshot_text"]
        consumed_prop_id = latest_asst["consumed_proposal_id"]
        paired_u = next(
            (
                m
                for m in source_messages
                if m["role"] == "user" and int(m["ordinal"]) == int(latest_asst["ordinal"]) - 1
            ),
            None,
        )
        failed_user_display = str(paired_u["display_text"]) if paired_u else "Continue session"
        canonical_intent = latest_asst.get("intent_body")
        if canonical_intent is None and paired_u is not None:
            canonical_intent = paired_u.get("intent_body")
        if canonical_intent is not None:
            failed_user_intent = str(canonical_intent)
        else:
            failed_user_intent = extract_user_intent_body(
                latest_asst.get("prompt_sent")
                or (paired_u.get("prompt_sent") if paired_u else None),
                failed_user_display,
            )
        if int(latest_asst["ordinal"]) == 1:
            decoded_prior = decode_prior_pairs_json(latest_asst.get("prior_pairs_json"))
            if decoded_prior is None and paired_u is not None:
                decoded_prior = decode_prior_pairs_json(paired_u.get("prior_pairs_json"))
            inherited_prior_pairs = (
                decoded_prior
                if decoded_prior is not None
                else extract_prior_conversation_pairs(latest_asst.get("prompt_sent"))
            )

    elif fork_action == "apply":
        open_id = source_thread["open_proposal_message_id"]
        if proposal_message_id is None or open_id is None or int(open_id) != proposal_message_id:
            raise AssistantDomainError(
                409,
                "stale_proposal",
                "Open proposal does not match proposal_message_id.",
            )
        prop_msg = next(
            (m for m in source_messages if int(m["id"]) == proposal_message_id),
            None,
        )
        if prop_msg is None:
            raise AssistantDomainError(
                409, "stale_proposal", "Referenced proposal message was not found."
            )
        consumed_prop_id = proposal_message_id
        prop_clock = extract_turn_clock_from_message(
            prop_msg.get("prompt_sent"),
            prop_msg.get("cli_metadata"),
        )
        snapshot_text = build_proposal_snapshot(
            str(prop_msg["response_markdown"] or ""),
            str(prop_msg["completed_at"] or prop_msg["created_at"]),
            prop_clock,
        )
        clear_source_proposal = True

    completed_pairs = _extract_completed_turn_pairs(
        source_messages, exclude_tail_assistant_id=exclude_asst_id
    )
    if not completed_pairs and inherited_prior_pairs:
        completed_pairs = inherited_prior_pairs

    try:
        intent_box: list[str] = []
        new_title, effective_action, display_text, composed_prompt = compose_fork_prompt(
            source_title=str(source_thread["title"]),
            completed_pairs=completed_pairs,
            action=fork_action,
            local_date=local_date,
            clock_line=clock_line,
            sync_note=sync_note,
            user_message=user_message,
            proposal_snapshot_text=snapshot_text,
            failed_user_display_text=failed_user_display,
            failed_user_intent_body=failed_user_intent,
            failed_turn_action=failed_turn_action,
            source_coach_mutated=bool(source_thread["coach_mutated"]),
            intent_body_out=intent_box,
        )
        intent_body = intent_box[0] if intent_box else display_text
    except PromptTooLargeError as exc:
        raise AssistantDomainError(422, "validation_error", str(exc)) from exc

    prior_pairs_json = encode_prior_pairs_json(completed_pairs)

    return (
        resolved_pid,
        binary_path,
        resolved_model,
        new_title,
        effective_action,
        display_text,
        intent_body,
        prior_pairs_json,
        composed_prompt,
        consumed_prop_id,
        snapshot_text,
        clear_source_proposal,
        clock_line,
    )
