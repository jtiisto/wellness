"""Unit tests for `assistant.db` migrations (migration 2 drops `coach_mutated`)."""
from __future__ import annotations

import sqlite3
from pathlib import Path

import pytest

from modules.assistant_db import MIGRATIONS, init_assistant_db
from modules.db import DbAccessor, run_migrations

DROPPED_TABLES = ("threads", "messages", "attempt_receipts")


def _columns(conn: sqlite3.Connection, table: str) -> list[str]:
    return [str(r[1]) for r in conn.execute(f"PRAGMA table_info({table})").fetchall()]


def _user_version(conn: sqlite3.Connection) -> int:
    return int(conn.execute("PRAGMA user_version").fetchone()[0])


def _build_version_1_db(path: Path) -> None:
    """Run only migration 1 and seed one row per table with `coach_mutated` set."""
    conn = sqlite3.connect(path)
    try:
        run_migrations(conn, [m for m in MIGRATIONS if m[0] == 1], label="assistant-v1")
        assert _user_version(conn) == 1
        for table in DROPPED_TABLES:
            assert "coach_mutated" in _columns(conn, table)
        conn.execute(
            """
            INSERT INTO threads
                (id, title, provider, model, provider_session_id, starter_id,
                 forked_from_id, open_proposal_message_id, coach_mutated,
                 created_at, updated_at)
            VALUES (5, 'Synthetic thread 2030-01-12', 'claude', 'sonnet', 'sid-5', NULL,
                    NULL, 7, 1,
                    '2030-01-12T08:00:00.000000Z', '2030-01-12T08:05:00.000000Z')
            """
        )
        conn.execute(
            """
            INSERT INTO messages
                (id, thread_id, ordinal, role, action, display_text, prompt_sent,
                 response_markdown, attempt_id, attempt_num, status, coach_mutated,
                 error_message, created_at, started_at, completed_at)
            VALUES (7, 5, 1, 'assistant', 'apply', '', 'synthetic prompt',
                    'Moved 2030-01-14 to 2030-01-15.', 'att-2030-01-12', 2, 'completed', 1,
                    NULL, '2030-01-12T08:00:00.000000Z', '2030-01-12T08:01:00.000000Z',
                    '2030-01-12T08:05:00.000000Z')
            """
        )
        conn.execute(
            """
            INSERT INTO attempt_receipts
                (attempt_id, thread_id, message_id, status, coach_mutated, completed_at)
            VALUES ('att-2030-01-12', 5, 7, 'completed', 1, '2030-01-12T08:05:00.000000Z')
            """
        )
        conn.commit()
    finally:
        conn.close()


@pytest.mark.unit
class TestAssistantDbMigrations:
    def test_migration_2_drops_coach_mutated_and_keeps_rows(self, tmp_path: Path):
        db_path = tmp_path / "assistant.db"
        _build_version_1_db(db_path)

        init_assistant_db(DbAccessor(db_path))

        conn = sqlite3.connect(db_path)
        conn.row_factory = sqlite3.Row
        try:
            assert _user_version(conn) == 2
            for table in DROPPED_TABLES:
                assert "coach_mutated" not in _columns(conn, table)

            thread = dict(conn.execute("SELECT * FROM threads").fetchone())
            assert thread == {
                "id": 5,
                "title": "Synthetic thread 2030-01-12",
                "provider": "claude",
                "model": "sonnet",
                "provider_session_id": "sid-5",
                "starter_id": None,
                "forked_from_id": None,
                "open_proposal_message_id": 7,
                "created_at": "2030-01-12T08:00:00.000000Z",
                "updated_at": "2030-01-12T08:05:00.000000Z",
            }

            message = dict(conn.execute("SELECT * FROM messages").fetchone())
            assert message["id"] == 7
            assert message["thread_id"] == 5
            assert message["ordinal"] == 1
            assert message["role"] == "assistant"
            assert message["action"] == "apply"
            assert message["prompt_sent"] == "synthetic prompt"
            assert message["response_markdown"] == "Moved 2030-01-14 to 2030-01-15."
            assert message["attempt_id"] == "att-2030-01-12"
            assert message["attempt_num"] == 2
            assert message["status"] == "completed"
            assert message["error_message"] is None
            assert message["created_at"] == "2030-01-12T08:00:00.000000Z"
            assert message["started_at"] == "2030-01-12T08:01:00.000000Z"
            assert message["completed_at"] == "2030-01-12T08:05:00.000000Z"

            receipt = dict(conn.execute("SELECT * FROM attempt_receipts").fetchone())
            assert receipt == {
                "attempt_id": "att-2030-01-12",
                "thread_id": 5,
                "message_id": 7,
                "status": "completed",
                "completed_at": "2030-01-12T08:05:00.000000Z",
            }

            # Indexes created by migration 1 survive the column drop.
            index_names = {
                str(r[0])
                for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'idx_%'"
                ).fetchall()
            }
            assert {
                "idx_threads_updated",
                "idx_messages_thread_ord",
                "idx_messages_role_status",
                "idx_messages_attempt_id",
                "idx_attempt_receipts_completed",
            } <= index_names
        finally:
            conn.close()

        # Re-running the migrations on a version-2 database is a no-op.
        init_assistant_db(DbAccessor(db_path))
        conn = sqlite3.connect(db_path)
        try:
            assert _user_version(conn) == 2
            assert conn.execute("SELECT COUNT(*) FROM messages").fetchone()[0] == 1
        finally:
            conn.close()

    def test_fresh_database_ends_at_version_2_without_coach_mutated(self, tmp_path: Path):
        db_path = tmp_path / "fresh" / "assistant.db"
        init_assistant_db(DbAccessor(db_path))

        conn = sqlite3.connect(db_path)
        try:
            assert _user_version(conn) == 2
            for table in DROPPED_TABLES:
                cols = _columns(conn, table)
                assert cols, table
                assert "coach_mutated" not in cols
        finally:
            conn.close()
