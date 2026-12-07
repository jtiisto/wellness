"""SQLite schema, migrations, wire serializers, and Coach plan digest for Assistant.

All timestamps are formatted through `modules.db.get_utc_now()` /
`modules.db.utc_days_ago()`, and all wire payloads
are assembled explicitly so absent optional fields are omitted rather than null.
"""
from __future__ import annotations

import hashlib
import json
import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable

from .db import (
    DbAccessor,
    _iso_z,
    enable_wal,
    get_utc_now,
    immediate_transaction,
    read_transaction,
    run_migrations,
    utc_days_ago,
)
from .status_markers import normalize_status_markers

DEDUP_RETENTION_DAYS = 1
RECEIPT_RETENTION_DAYS = 7

COACH_PLAN_TABLES: tuple[tuple[str, str], ...] = (
    ("workout_sessions", "id"),
    ("session_blocks", "id"),
    ("planned_exercises", "id"),
    ("checklist_items", "id"),
    ("deleted_plans", "date"),
)
EMPTY_COACH_PLAN_DIGEST = "EMPTY_NO_PLAN_ROWS"


def _sanitize_sqlite_text(value: str | None) -> str | None:
    """Replace unpaired UTF-16 surrogates so SQLite UTF-8 binding can never raise."""
    if value is None:
        return None
    return value.encode("utf-8", "replace").decode("utf-8")


class AssistantDomainError(Exception):
    """Structured domain error (`404` / `409` / `422`) carrying `error_code`."""

    def __init__(
        self,
        status_code: int,
        error_code: str,
        detail: str,
        extra: dict[str, Any] | None = None,
    ):
        super().__init__(detail)
        self.status_code = status_code
        self.error_code = error_code
        self.detail = detail
        self.extra = extra or {}

    def to_payload(self) -> dict[str, Any]:
        return {
            "detail": self.detail,
            "error_code": self.error_code,
            **self.extra,
        }


# ==================== Schema & Migrations ====================


def _migration_1_initial(cursor: sqlite3.Cursor) -> None:
    cursor.execute(
        """
        CREATE TABLE IF NOT EXISTS threads (
            id                       INTEGER PRIMARY KEY AUTOINCREMENT,
            title                    TEXT NOT NULL,
            provider                 TEXT NOT NULL,
            model                    TEXT,
            provider_session_id      TEXT,
            starter_id               TEXT,
            forked_from_id           INTEGER,
            open_proposal_message_id INTEGER,
            coach_mutated            INTEGER NOT NULL,
            created_at               TEXT NOT NULL,
            updated_at               TEXT NOT NULL
        )
        """
    )
    cursor.execute(
        "CREATE INDEX IF NOT EXISTS idx_threads_updated ON threads(updated_at DESC, id DESC)"
    )

    cursor.execute(
        """
        CREATE TABLE IF NOT EXISTS messages (
            id                     INTEGER PRIMARY KEY AUTOINCREMENT,
            thread_id              INTEGER NOT NULL,
            ordinal                INTEGER NOT NULL,
            role                   TEXT NOT NULL,
            action                 TEXT NOT NULL,
            consumed_proposal_id   INTEGER,
            proposal_snapshot_text TEXT,
            display_text           TEXT NOT NULL,
            intent_body            TEXT,
            prior_pairs_json       TEXT,
            prompt_sent            TEXT,
            response_markdown      TEXT,
            attempt_id             TEXT NOT NULL,
            attempt_num            INTEGER NOT NULL,
            status                 TEXT NOT NULL,
            progress_step          TEXT,
            runner_pgid            INTEGER,
            runner_birth_id        TEXT,
            runner_boot_id         TEXT,
            coach_mutated          INTEGER NOT NULL,
            error_message          TEXT,
            cli_metadata           TEXT,
            created_at             TEXT NOT NULL,
            started_at             TEXT NOT NULL,
            completed_at           TEXT,
            UNIQUE(thread_id, ordinal),
            FOREIGN KEY(thread_id) REFERENCES threads(id) ON DELETE CASCADE
        )
        """
    )
    cursor.execute(
        "CREATE INDEX IF NOT EXISTS idx_messages_thread_ord ON messages(thread_id, ordinal)"
    )
    cursor.execute(
        "CREATE INDEX IF NOT EXISTS idx_messages_role_status ON messages(role, status)"
    )
    cursor.execute(
        "CREATE INDEX IF NOT EXISTS idx_messages_attempt_id ON messages(attempt_id)"
    )

    cursor.execute(
        """
        CREATE TABLE IF NOT EXISTS attempt_receipts (
            attempt_id    TEXT PRIMARY KEY,
            thread_id     INTEGER NOT NULL,
            message_id    INTEGER NOT NULL,
            status        TEXT NOT NULL,
            coach_mutated INTEGER NOT NULL,
            completed_at  TEXT NOT NULL
        )
        """
    )
    cursor.execute(
        "CREATE INDEX IF NOT EXISTS idx_attempt_receipts_completed ON attempt_receipts(completed_at)"
    )

    cursor.execute(
        """
        CREATE TABLE IF NOT EXISTS request_dedup (
            client_request_id TEXT PRIMARY KEY,
            method_path       TEXT NOT NULL,
            payload_hash      TEXT NOT NULL,
            receipt_json      TEXT NOT NULL,
            created_at        TEXT NOT NULL
        )
        """
    )
    cursor.execute(
        "CREATE INDEX IF NOT EXISTS idx_request_dedup_created ON request_dedup(created_at)"
    )


MIGRATIONS = [
    (1, _migration_1_initial),
]


def init_assistant_db(acc: DbAccessor) -> None:
    """Initialize `assistant.db` with WAL journal mode and versioned migrations."""
    Path(acc.path).parent.mkdir(parents=True, exist_ok=True)
    with acc.get_db() as conn:
        enable_wal(conn)
        run_migrations(conn, MIGRATIONS, label="assistant")


# ==================== Wire Serializers ====================


def serialize_thread_summary(row: sqlite3.Row | dict[str, Any], latest_status: str) -> dict[str, Any]:
    proposal_id = row["open_proposal_message_id"]
    out: dict[str, Any] = {
        "id": int(row["id"]),
        "title": str(row["title"]),
        "provider": str(row["provider"]),
        "status": str(latest_status),
        "resumable": row["provider_session_id"] is not None,
        "proposal_open": proposal_id is not None,
        "coach_mutated": bool(row["coach_mutated"]),
        "created_at": str(row["created_at"]),
        "updated_at": str(row["updated_at"]),
    }
    if row["model"]:
        out["model"] = str(row["model"])
    if row["forked_from_id"] is not None:
        out["forked_from_id"] = int(row["forked_from_id"])
    if proposal_id is not None:
        out["proposal_message_id"] = int(proposal_id)
    return out


def serialize_message(row: sqlite3.Row | dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {
        "id": int(row["id"]),
        "ordinal": int(row["ordinal"]),
        "role": str(row["role"]),
        "action": str(row["action"]),
        "display_text": str(row["display_text"]),
        "attempt_id": str(row["attempt_id"]),
        "attempt_num": int(row["attempt_num"]),
        "status": str(row["status"]),
        "coach_mutated": bool(row["coach_mutated"]),
        "created_at": str(row["created_at"]),
        "started_at": str(row["started_at"]),
    }
    if row["response_markdown"] is not None:
        out["response_markdown"] = normalize_status_markers(str(row["response_markdown"]))
    if row["progress_step"]:
        out["progress_step"] = str(row["progress_step"])
    if row["error_message"]:
        out["error_message"] = str(row["error_message"])
    if row["completed_at"]:
        out["completed_at"] = str(row["completed_at"])
    return out


# ==================== Read Queries (Off-Loop Helpers) ====================


def list_threads(acc: DbAccessor, limit: int = 50) -> list[dict[str, Any]]:
    with acc.get_db() as conn:
        with read_transaction(conn) as cur:
            rows = cur.execute(
                """
                SELECT t.*,
                       COALESCE(
                           (SELECT m.status
                              FROM messages m
                             WHERE m.thread_id = t.id AND m.role = 'assistant'
                             ORDER BY m.ordinal DESC
                             LIMIT 1),
                           'completed'
                       ) AS latest_status
                  FROM threads t
                 ORDER BY t.updated_at DESC, t.id DESC
                 LIMIT ?
                """,
                (limit,),
            ).fetchall()
            return [serialize_thread_summary(r, r["latest_status"]) for r in rows]


def get_thread_detail(acc: DbAccessor, thread_id: int) -> dict[str, Any] | None:
    with acc.get_db() as conn:
        with read_transaction(conn) as cur:
            t_row = cur.execute("SELECT * FROM threads WHERE id = ?", (thread_id,)).fetchone()
            if t_row is None:
                return None
            m_rows = cur.execute(
                "SELECT * FROM messages WHERE thread_id = ? ORDER BY ordinal ASC",
                (thread_id,),
            ).fetchall()
            latest_assistant = next(
                (m for m in reversed(m_rows) if m["role"] == "assistant"),
                None,
            )
            latest_status = latest_assistant["status"] if latest_assistant else "completed"
            summary = serialize_thread_summary(t_row, latest_status)
            summary["messages"] = [serialize_message(m) for m in m_rows]
            return summary


def read_thread_internal_snapshot(
    acc: DbAccessor, thread_id: int
) -> tuple[dict[str, Any] | None, list[dict[str, Any]]]:
    """Read raw internal `threads` row and ordered `messages` rows in one snapshot."""
    with acc.get_db() as conn:
        with read_transaction(conn) as cur:
            t_row = cur.execute("SELECT * FROM threads WHERE id = ?", (thread_id,)).fetchone()
            if t_row is None:
                return None, []
            m_rows = cur.execute(
                "SELECT * FROM messages WHERE thread_id = ? ORDER BY ordinal ASC",
                (thread_id,),
            ).fetchall()
            return dict(t_row), [dict(m) for m in m_rows]


def get_active_turn_internal(acc: DbAccessor) -> dict[str, Any] | None:
    """Return raw internal non-terminal assistant `messages` row if one exists."""
    with acc.get_db() as conn:
        with read_transaction(conn) as cur:
            row = cur.execute(
                """
                SELECT *
                  FROM messages
                 WHERE role = 'assistant' AND status IN ('pending', 'running')
                 ORDER BY id DESC
                 LIMIT 1
                """
            ).fetchone()
            return dict(row) if row is not None else None


def get_active_turn_envelope(acc: DbAccessor) -> dict[str, Any]:
    row = get_active_turn_internal(acc)
    if row is None:
        return {}
    return {
        "active": {
            "thread_id": int(row["thread_id"]),
            "message_id": int(row["id"]),
            "attempt_id": str(row["attempt_id"]),
            "attempt_num": int(row["attempt_num"]),
            "status": str(row["status"]),
            "action": str(row["action"]),
            "started_at": str(row["started_at"]),
        }
    }


def get_attempt_receipt_or_live(acc: DbAccessor, attempt_id: str) -> dict[str, Any] | None:
    """Read non-expired `attempt_receipts` and live `messages` in one `read_transaction` snapshot."""
    cutoff = utc_days_ago(RECEIPT_RETENTION_DAYS)
    with acc.get_db() as conn:
        with read_transaction(conn) as cur:
            rec = cur.execute(
                "SELECT * FROM attempt_receipts WHERE attempt_id = ? AND completed_at >= ?",
                (attempt_id, cutoff),
            ).fetchone()
            if rec is not None:
                return {
                    "attempt_id": str(rec["attempt_id"]),
                    "thread_id": int(rec["thread_id"]),
                    "message_id": int(rec["message_id"]),
                    "status": str(rec["status"]),
                    "coach_mutated": bool(rec["coach_mutated"]),
                }

            live = cur.execute(
                """
                SELECT id, thread_id, attempt_id, status, coach_mutated
                  FROM messages
                 WHERE role = 'assistant' AND attempt_id = ?
                 ORDER BY id DESC
                 LIMIT 1
                """,
                (attempt_id,),
            ).fetchone()
            if live is not None:
                return {
                    "attempt_id": str(live["attempt_id"]),
                    "thread_id": int(live["thread_id"]),
                    "message_id": int(live["id"]),
                    "status": str(live["status"]),
                    "coach_mutated": bool(live["coach_mutated"]),
                }
            return None


def is_started_at_overdue(started_at: str, turn_timeout_sec: int, grace_sec: int = 15) -> bool:
    """Compare opaque Z-suffixed `started_at` lexically against `now - (timeout + grace)`."""
    cutoff_z = _iso_z(datetime.now(timezone.utc) - timedelta(seconds=turn_timeout_sec + grace_sec))
    return started_at < cutoff_z


# ==================== Mutations & Settlement Transactions ====================


def prune_expired_records(cur: sqlite3.Cursor) -> None:
    cur.execute(
        "DELETE FROM request_dedup WHERE created_at < ?",
        (utc_days_ago(DEDUP_RETENTION_DAYS),),
    )
    cur.execute(
        "DELETE FROM attempt_receipts WHERE completed_at < ?",
        (utc_days_ago(RECEIPT_RETENTION_DAYS),),
    )


def lookup_request_dedup(
    cur: sqlite3.Cursor,
    client_request_id: str | None,
    method_path: str,
    payload_hash: str,
) -> dict[str, Any] | None:
    """Statement 1 inside `BEGIN IMMEDIATE`: check non-expired `request_dedup`."""
    if not client_request_id:
        return None
    cutoff = utc_days_ago(DEDUP_RETENTION_DAYS)
    row = cur.execute(
        """
        SELECT method_path, payload_hash, receipt_json
          FROM request_dedup
         WHERE client_request_id = ? AND created_at >= ?
        """,
        (client_request_id, cutoff),
    ).fetchone()
    if row is None:
        return None
    if row["method_path"] != method_path or row["payload_hash"] != payload_hash:
        raise AssistantDomainError(
            409,
            "request_id_conflict",
            "client_request_id was already used with different request parameters.",
        )
    return json.loads(row["receipt_json"])


def store_request_dedup(
    cur: sqlite3.Cursor,
    client_request_id: str | None,
    method_path: str,
    payload_hash: str,
    receipt: dict[str, Any],
    now: str,
) -> None:
    if not client_request_id:
        return
    cur.execute(
        """
        INSERT OR REPLACE INTO request_dedup
            (client_request_id, method_path, payload_hash, receipt_json, created_at)
        VALUES (?, ?, ?, ?, ?)
        """,
        (
            client_request_id,
            method_path,
            payload_hash,
            json.dumps(receipt, separators=(",", ":")),
            now,
        ),
    )


def check_not_busy(
    cur: sqlite3.Cursor,
    active_mem: tuple[int, str] | None,
) -> None:
    if active_mem is not None:
        raise AssistantDomainError(
            409,
            "busy",
            "A turn is already in progress.",
            extra={
                "active_thread_id": active_mem[0],
                "active_attempt_id": active_mem[1],
            },
        )
    row = cur.execute(
        """
        SELECT thread_id, attempt_id
          FROM messages
         WHERE role = 'assistant' AND status IN ('pending', 'running')
         ORDER BY id DESC
         LIMIT 1
        """
    ).fetchone()
    if row is not None:
        raise AssistantDomainError(
            409,
            "busy",
            "A turn is already in progress.",
            extra={
                "active_thread_id": int(row["thread_id"]),
                "active_attempt_id": str(row["attempt_id"]),
            },
        )


def record_runner_started(
    acc: DbAccessor,
    *,
    message_id: int,
    attempt_id: str,
    runner_pgid: int,
    runner_birth_id: str,
    runner_boot_id: str,
) -> None:
    with acc.get_db() as conn:
        with immediate_transaction(conn) as cur:
            cur.execute(
                """
                UPDATE messages
                   SET status = 'running',
                       runner_pgid = ?,
                       runner_birth_id = ?,
                       runner_boot_id = ?
                 WHERE id = ? AND attempt_id = ? AND status IN ('pending', 'running')
                """,
                (runner_pgid, runner_birth_id, runner_boot_id, message_id, attempt_id),
            )


def update_message_progress(
    acc: DbAccessor,
    *,
    message_id: int,
    attempt_id: str,
    progress_step: str,
) -> None:
    safe_step = _sanitize_sqlite_text(progress_step) or ""
    with acc.get_db() as conn:
        with immediate_transaction(conn) as cur:
            cur.execute(
                """
                UPDATE messages
                   SET progress_step = ?
                 WHERE id = ? AND attempt_id = ? AND status = 'running'
                """,
                (safe_step, message_id, attempt_id),
            )


def settle_attempt_tx(
    acc: DbAccessor,
    *,
    thread_id: int,
    message_id: int,
    ordinal: int,
    action: str,
    attempt_id: str,
    status: str,
    response_markdown: str | None,
    has_proposal: bool,
    provider_session_id: str | None,
    coach_mutated: bool,
    error_message: str | None,
    cli_metadata: dict[str, Any] | None,
    turn_clock: str | None = None,
) -> dict[str, Any]:
    """Atomically commit terminal `messages`, `attempt_receipts`, and `threads` updates."""
    now = get_utc_now()
    coach_int = 1 if coach_mutated else 0
    safe_md = _sanitize_sqlite_text(response_markdown)
    safe_err = _sanitize_sqlite_text(error_message)
    safe_sid = _sanitize_sqlite_text(provider_session_id)

    merged_meta: dict[str, Any] = dict(cli_metadata) if cli_metadata else {}
    if turn_clock:
        merged_meta["turn_clock"] = turn_clock
    meta_json = (
        _sanitize_sqlite_text(json.dumps(merged_meta, separators=(",", ":")))
        if merged_meta
        else None
    )

    with acc.get_db() as conn:
        with immediate_transaction(conn) as cur:
            prune_expired_records(cur)

            cur.execute(
                """
                INSERT OR REPLACE INTO attempt_receipts
                    (attempt_id, thread_id, message_id, status, coach_mutated, completed_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                (attempt_id, thread_id, message_id, status, coach_int, now),
            )

            cur.execute(
                """
                UPDATE messages
                   SET status = ?,
                       response_markdown = ?,
                       progress_step = NULL,
                       coach_mutated = ?,
                       error_message = ?,
                       cli_metadata = ?,
                       completed_at = ?
                 WHERE id = ? AND attempt_id = ?
                """,
                (
                    status,
                    safe_md,
                    coach_int,
                    safe_err,
                    meta_json,
                    now,
                    message_id,
                    attempt_id,
                ),
            )

            t_row = cur.execute("SELECT * FROM threads WHERE id = ?", (thread_id,)).fetchone()
            if t_row is not None:
                sticky_mutated = 1 if (t_row["coach_mutated"] or coach_mutated) else 0
                new_sid = t_row["provider_session_id"]
                if (
                    status == "completed"
                    and ordinal == 1
                    and new_sid is None
                    and safe_sid
                ):
                    new_sid = safe_sid

                if status == "completed":
                    new_proposal_id = message_id if has_proposal else None
                elif action == "apply":
                    new_proposal_id = None
                else:
                    new_proposal_id = t_row["open_proposal_message_id"]

                cur.execute(
                    """
                    UPDATE threads
                       SET provider_session_id = ?,
                           open_proposal_message_id = ?,
                           coach_mutated = ?,
                           updated_at = ?
                     WHERE id = ?
                    """,
                    (new_sid, new_proposal_id, sticky_mutated, now, thread_id),
                )

    return {
        "status": status,
        "attempt_id": attempt_id,
        "coach_mutated": bool(coach_mutated),
    }


def settle_orphan_in_db(
    acc: DbAccessor,
    *,
    message_id: int,
    expected_attempt_id: str,
    terminal_status: str,
    error_message: str | None,
    pre_commit_cleanup: Callable[[], None] | None = None,
) -> tuple[bool, dict[str, Any] | None]:
    """Re-verify `messages.attempt_id == expected_attempt_id` in `BEGIN IMMEDIATE` and settle.

    Executes `pre_commit_cleanup` (socket and `.assistant_ro_guard` unlink) after
    confirming ownership inside `BEGIN IMMEDIATE` and *before* `COMMIT`, so no
    observer can see the committed terminal receipt while the guard/socket still
    exists. If already settled by another handler, returns `(False, existing_receipt)`.
    """
    now = get_utc_now()
    cutoff = utc_days_ago(RECEIPT_RETENTION_DAYS)
    with acc.get_db() as conn:
        with immediate_transaction(conn) as cur:
            m_row = cur.execute(
                "SELECT * FROM messages WHERE id = ?",
                (message_id,),
            ).fetchone()
            if (
                m_row is None
                or m_row["attempt_id"] != expected_attempt_id
                or m_row["status"] not in ("pending", "running")
            ):
                rec = cur.execute(
                    "SELECT * FROM attempt_receipts WHERE attempt_id = ? AND completed_at >= ?",
                    (expected_attempt_id, cutoff),
                ).fetchone()
                if rec is not None:
                    return False, {
                        "status": str(rec["status"]),
                        "attempt_id": str(rec["attempt_id"]),
                        "coach_mutated": bool(rec["coach_mutated"]),
                    }
                return False, None

            if pre_commit_cleanup is not None:
                pre_commit_cleanup()

            thread_id = int(m_row["thread_id"])
            action = str(m_row["action"])
            coach_int = 1 if action == "apply" else 0
            err = _sanitize_sqlite_text(error_message) if terminal_status == "failed" else None

            cur.execute(
                """
                UPDATE messages
                   SET status = ?,
                       progress_step = NULL,
                       coach_mutated = ?,
                       error_message = ?,
                       completed_at = ?
                 WHERE id = ? AND attempt_id = ?
                """,
                (terminal_status, coach_int, err, now, message_id, expected_attempt_id),
            )
            cur.execute(
                """
                INSERT OR REPLACE INTO attempt_receipts
                    (attempt_id, thread_id, message_id, status, coach_mutated, completed_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                (expected_attempt_id, thread_id, message_id, terminal_status, coach_int, now),
            )
            t_row = cur.execute("SELECT * FROM threads WHERE id = ?", (thread_id,)).fetchone()
            if t_row is not None:
                sticky = 1 if (t_row["coach_mutated"] or coach_int) else 0
                open_prop = t_row["open_proposal_message_id"] if action == "message" else None
                cur.execute(
                    """
                    UPDATE threads
                       SET coach_mutated = ?,
                           open_proposal_message_id = ?,
                           updated_at = ?
                     WHERE id = ?
                    """,
                    (sticky, open_prop, now, thread_id),
                )
            return True, {
                "status": terminal_status,
                "attempt_id": expected_attempt_id,
                "coach_mutated": bool(coach_int),
            }


def stop_fast_read(
    acc: DbAccessor,
    thread_id: int,
    req_attempt_id: str,
) -> tuple[str, dict[str, Any]]:
    """Pre-lock WAL `read_transaction` lookup implementing `/stop` precedence."""
    cutoff = utc_days_ago(RECEIPT_RETENTION_DAYS)
    with acc.get_db() as conn:
        with read_transaction(conn) as cur:
            rec = cur.execute(
                "SELECT * FROM attempt_receipts WHERE attempt_id = ? AND completed_at >= ?",
                (req_attempt_id, cutoff),
            ).fetchone()
            if rec is not None:
                if int(rec["thread_id"]) != thread_id:
                    raise AssistantDomainError(
                        409,
                        "attempt_mismatch",
                        "attempt_id belongs to a different thread.",
                    )
                return "settled", {
                    "status": str(rec["status"]),
                    "attempt_id": str(rec["attempt_id"]),
                    "coach_mutated": bool(rec["coach_mutated"]),
                }

            t_row = cur.execute("SELECT id FROM threads WHERE id = ?", (thread_id,)).fetchone()
            if t_row is None:
                raise AssistantDomainError(404, "thread_not_found", "Thread not found.")

            latest = cur.execute(
                """
                SELECT *
                  FROM messages
                 WHERE thread_id = ? AND role = 'assistant'
                 ORDER BY ordinal DESC
                 LIMIT 1
                """,
                (thread_id,),
            ).fetchone()
            if latest is None or str(latest["attempt_id"]) != req_attempt_id:
                raise AssistantDomainError(
                    409,
                    "attempt_mismatch",
                    "attempt_id does not match the thread's current or retained attempt.",
                )
            if latest["status"] not in ("pending", "running"):
                return "settled", {
                    "status": str(latest["status"]),
                    "attempt_id": str(latest["attempt_id"]),
                    "coach_mutated": bool(latest["coach_mutated"]),
                }
            return "active_in_db", dict(latest)


def dismiss_proposal_tx(
    acc: DbAccessor,
    thread_id: int,
    proposal_message_id: int | None,
) -> dict[str, Any]:
    now = get_utc_now()
    with acc.get_db() as conn:
        with immediate_transaction(conn) as cur:
            t_row = cur.execute("SELECT * FROM threads WHERE id = ?", (thread_id,)).fetchone()
            if t_row is None:
                raise AssistantDomainError(404, "thread_not_found", "Thread not found.")
            open_id = t_row["open_proposal_message_id"]
            if proposal_message_id is None or open_id is None or int(open_id) != proposal_message_id:
                raise AssistantDomainError(
                    409,
                    "stale_proposal",
                    "Open proposal does not match proposal_message_id.",
                )
            cur.execute(
                """
                UPDATE threads
                   SET open_proposal_message_id = NULL,
                       updated_at = ?
                 WHERE id = ?
                """,
                (now, thread_id),
            )
    return {"proposal_open": False}


def delete_thread_tx(
    acc: DbAccessor,
    thread_id: int,
    active_thread_id: int | None,
) -> dict[str, Any]:
    with acc.get_db() as conn:
        with immediate_transaction(conn) as cur:
            t_row = cur.execute("SELECT id FROM threads WHERE id = ?", (thread_id,)).fetchone()
            if t_row is None:
                raise AssistantDomainError(404, "thread_not_found", "Thread not found.")
            if active_thread_id == thread_id:
                raise AssistantDomainError(
                    409,
                    "thread_active",
                    "Cannot delete a thread while a turn is running.",
                )
            active_msg = cur.execute(
                """
                SELECT 1
                  FROM messages
                 WHERE thread_id = ? AND status IN ('pending', 'running')
                 LIMIT 1
                """,
                (thread_id,),
            ).fetchone()
            if active_msg is not None:
                raise AssistantDomainError(
                    409,
                    "thread_active",
                    "Cannot delete a thread while a turn is running.",
                )
            cur.execute("DELETE FROM threads WHERE id = ?", (thread_id,))
    return {"deleted": True}


# ==================== 5-Table SHA-256 Coach Plan Digest ====================


def _encode_cell_for_hash(value: Any) -> bytes:
    if value is None:
        return b"N;"
    if isinstance(value, bool):
        return b"B:1;" if value else b"B:0;"
    if isinstance(value, int):
        return f"I:{value};".encode("ascii")
    if isinstance(value, float):
        return f"F:{value!r};".encode("ascii")
    if isinstance(value, bytes):
        return f"Y:{len(value)}:".encode("ascii") + value + b";"
    s = str(value).encode("utf-8")
    return f"S:{len(s)}:".encode("ascii") + s + b";"


def compute_coach_plan_digest(coach_db_path: Path) -> tuple[str, bool]:
    """Compute read-only SHA-256 digest over the 5 Coach plan/tombstone tables.

    Returns `(digest, ok)`.
    - Missing `coach.db` or present DB with zero rows across all 5 plan tables
      returns `(EMPTY_COACH_PLAN_DIGEST, True)` so `absent -> absent` and
      `absent -> empty` compare unmutated while `absent -> present with rows`
      compares mutated.
    - Any SQLite/OS read error returns `("READ_ERROR", False)` so post-turn
      comparisons bias conservatively to `coach_mutated = True`.
    """
    resolved = Path(coach_db_path)
    if not resolved.exists():
        return EMPTY_COACH_PLAN_DIGEST, True

    ro_acc = DbAccessor(resolved, read_only=True)
    hasher = hashlib.sha256()
    total_rows = 0
    try:
        with ro_acc.get_db() as conn:
            with read_transaction(conn) as cur:
                existing = {
                    r[0]
                    for r in cur.execute(
                        "SELECT name FROM sqlite_master WHERE type = 'table'"
                    ).fetchall()
                }
                for table_name, order_col in COACH_PLAN_TABLES:
                    hasher.update(f"TABLE:{table_name}\n".encode("ascii"))
                    if table_name not in existing:
                        hasher.update(b"MISSING\n")
                        continue
                    cur.execute(f"SELECT * FROM {table_name} ORDER BY {order_col} ASC")
                    cols = [d[0] for d in (cur.description or ())]
                    hasher.update(("COLS:" + ",".join(cols) + "\n").encode("utf-8"))
                    for row in cur.fetchall():
                        total_rows += 1
                        hasher.update(b"ROW:")
                        for idx in range(len(cols)):
                            hasher.update(_encode_cell_for_hash(row[idx]))
                        hasher.update(b"\n")
    except (sqlite3.Error, OSError):
        return "READ_ERROR", False

    if total_rows == 0:
        return EMPTY_COACH_PLAN_DIGEST, True
    return hasher.hexdigest(), True
