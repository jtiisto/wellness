"""Tests for shared database utilities (db.py)."""
from datetime import datetime, timezone
from pathlib import Path

import sqlite3

import pytest
from src.modules.db import (
    SYNC_WATERMARK_OVERLAP_SECONDS,
    DbAccessor,
    apply_watermark_overlap,
    get_db,
    get_utc_now,
    immediate_transaction,
    run_migrations,
    sync_watermark,
    utc_days_ago,
)

_SRC_MODULES = Path(__file__).parent.parent / "src" / "modules"


def _parse_z(s: str) -> datetime:
    """Parse a Z-suffixed instant string back to an aware datetime."""
    return datetime.fromisoformat(s.replace("Z", "+00:00"))


class _FrozenDateTime(datetime):
    """datetime subclass whose now() is pinned, for byte-exact format checks."""
    _FIXED = datetime(2026, 5, 30, 12, 34, 56, 123456, tzinfo=timezone.utc)

    @classmethod
    def now(cls, tz=None):
        return cls._FIXED


class TestGetDbAutoRollback:
    """get_db should auto-rollback uncommitted changes on exception."""

    def test_rollback_on_exception(self, tmp_path):
        db_path = tmp_path / "test.db"
        # Create a table
        with get_db(db_path) as conn:
            conn.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT)")
            conn.commit()

        # Insert a row then raise — should be rolled back
        with pytest.raises(RuntimeError):
            with get_db(db_path) as conn:
                conn.execute("INSERT INTO items (name) VALUES ('should_not_persist')")
                raise RuntimeError("simulated failure")

        # Verify the row was not persisted
        with get_db(db_path) as conn:
            count = conn.execute("SELECT COUNT(*) FROM items").fetchone()[0]
            assert count == 0

    def test_commit_persists_on_success(self, tmp_path):
        db_path = tmp_path / "test.db"
        with get_db(db_path) as conn:
            conn.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT)")
            conn.commit()

        with get_db(db_path) as conn:
            conn.execute("INSERT INTO items (name) VALUES ('persisted')")
            conn.commit()

        with get_db(db_path) as conn:
            count = conn.execute("SELECT COUNT(*) FROM items").fetchone()[0]
            assert count == 1


class TestBusyTimeout:
    def test_busy_timeout_configured(self, tmp_path):
        """get_db connections should have busy_timeout set to 5000ms."""
        db_path = tmp_path / "test.db"
        with get_db(db_path) as conn:
            timeout = conn.execute("PRAGMA busy_timeout").fetchone()[0]
            assert timeout == 5000


class TestDbAccessor:
    """R2: the injected DB handle replacing the per-module _db_path global."""

    def test_exposes_path_and_opens_connection(self, tmp_path):
        db_path = tmp_path / "a.db"
        acc = DbAccessor(db_path)
        assert acc.path == db_path
        with acc.get_db() as conn:
            assert conn.row_factory == sqlite3.Row
            assert conn.execute("PRAGMA busy_timeout").fetchone()[0] == 5000

    def test_foreign_keys_flag(self, tmp_path):
        on = DbAccessor(tmp_path / "fk_on.db", foreign_keys=True)
        off = DbAccessor(tmp_path / "fk_off.db")
        with on.get_db() as conn:
            assert conn.execute("PRAGMA foreign_keys").fetchone()[0] == 1
        with off.get_db() as conn:
            assert conn.execute("PRAGMA foreign_keys").fetchone()[0] == 0

    def test_two_accessors_are_isolated(self, tmp_path):
        """Two accessors with different paths don't cross-contaminate — the R2
        property that the module-global made impossible."""
        a = DbAccessor(tmp_path / "one.db")
        b = DbAccessor(tmp_path / "two.db")
        for acc in (a, b):
            with acc.get_db() as conn:
                conn.execute("CREATE TABLE t (v TEXT)")
                conn.commit()
        with a.get_db() as conn:
            conn.execute("INSERT INTO t (v) VALUES ('a-only')")
            conn.commit()
        with b.get_db() as conn:
            assert conn.execute("SELECT COUNT(*) FROM t").fetchone()[0] == 0


class TestReadOnlyAccess:
    """mode=ro support for cross-module readers (trends)."""

    def _seed(self, path):
        conn = sqlite3.connect(path)
        conn.execute("CREATE TABLE t (v TEXT)")
        conn.execute("INSERT INTO t (v) VALUES ('x')")
        conn.commit()
        conn.close()

    def test_read_only_reads(self, tmp_path):
        db_path = tmp_path / "ro.db"
        self._seed(db_path)
        acc = DbAccessor(db_path, read_only=True)
        with acc.get_db() as conn:
            assert conn.execute("SELECT v FROM t").fetchone()["v"] == "x"

    def test_read_only_refuses_writes(self, tmp_path):
        db_path = tmp_path / "ro.db"
        self._seed(db_path)
        acc = DbAccessor(db_path, read_only=True)
        with acc.get_db() as conn:
            with pytest.raises(sqlite3.OperationalError, match="readonly"):
                conn.execute("INSERT INTO t (v) VALUES ('nope')")

    def test_read_only_refuses_to_create_missing_file(self, tmp_path):
        """mode=ro must NOT create the file (plain connect would) — the
        signal a cross-module reader needs to degrade gracefully."""
        missing = tmp_path / "does_not_exist.db"
        acc = DbAccessor(missing, read_only=True)
        with pytest.raises(sqlite3.OperationalError):
            with acc.get_db() as conn:
                conn.execute("SELECT 1")
        assert not missing.exists()

    def test_read_only_of_wal_database(self, tmp_path):
        """A WAL-mode DB (all module DBs are WAL) reads fine via mode=ro
        same-user (documented -shm caveat in get_db)."""
        db_path = tmp_path / "wal.db"
        conn = sqlite3.connect(db_path)
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("CREATE TABLE t (v TEXT)")
        conn.execute("INSERT INTO t (v) VALUES ('wal-x')")
        conn.commit()
        conn.close()
        acc = DbAccessor(db_path, read_only=True)
        with acc.get_db() as conn:
            assert conn.execute("SELECT v FROM t").fetchone()["v"] == "wal-x"


class TestUtcDaysAgo:
    """R5: utc_days_ago is the helper for *instant* cutoffs (Z-suffixed)."""

    def test_returns_z_suffixed_instant(self):
        s = utc_days_ago(14)
        assert s.endswith("Z")
        assert "+00:00" not in s
        assert _parse_z(s).tzinfo is not None  # parseable as an aware instant

    def test_is_n_days_in_the_past(self):
        delta = _parse_z(get_utc_now()) - _parse_z(utc_days_ago(14))
        # ~14 days; allow a few seconds of wall-clock skew between the two calls
        assert abs(delta.total_seconds() - 14 * 86400) < 5

    def test_zero_days_is_now(self):
        delta = _parse_z(get_utc_now()) - _parse_z(utc_days_ago(0))
        assert abs(delta.total_seconds()) < 5


class TestWatermarkOverlap:
    """sync_watermark() and apply_watermark_overlap() are one subtraction with
    one constant: pull endpoints back-date `now`, and an endpoint that already
    holds its own write stamp (the journal upload) back-dates that same instant
    so the envelope watermark is exactly one overlap behind its record stamps."""

    def test_applies_the_overlap_exactly(self):
        assert apply_watermark_overlap("2026-05-30T12:34:56.123456Z") == (
            "2026-05-30T12:34:54.123456Z"
        )

    def test_output_is_the_shared_z_suffixed_format(self):
        s = apply_watermark_overlap(get_utc_now())
        assert s.endswith("Z")
        assert "+00:00" not in s

    def test_sync_watermark_is_the_helper_applied_to_now(self):
        delta = _parse_z(get_utc_now()) - _parse_z(sync_watermark())
        assert abs(delta.total_seconds() - SYNC_WATERMARK_OVERLAP_SECONDS) < 5

    def test_watermark_is_strictly_behind_the_stamp_it_came_from(self):
        now = get_utc_now()
        assert apply_watermark_overlap(now) < now


class TestInstantFormatContract:
    """R5: every producer of a stored/compared instant must emit the identical
    Z-suffixed, microsecond-precision format. The MCP servers keep their own
    get_utc_now copies (separate processes) — this pins them byte-identical to
    db.get_utc_now() so they can never drift (decision 2 in plans/ phase 2)."""

    def test_all_producers_byte_identical(self, monkeypatch):
        from src.modules import db as db_mod
        from coach_mcp import server as coach_server
        from coach_mcp import exercise_registry as coach_reg

        monkeypatch.setattr(db_mod, "datetime", _FrozenDateTime)
        monkeypatch.setattr(coach_server, "datetime", _FrozenDateTime)
        monkeypatch.setattr(coach_reg, "datetime", _FrozenDateTime)

        expected = "2026-05-30T12:34:56.123456Z"
        assert db_mod.get_utc_now() == expected
        assert coach_server.get_utc_now() == expected
        assert coach_reg._get_utc_now() == expected


class TestInstantFormattingRoutedThroughHelpers:
    """R5 lint guard: the modules that store/compare instants must route through
    db.get_utc_now / db.utc_days_ago, never inline `.isoformat()`. Date-only
    window cutoffs use strftime('%Y-%m-%d') (local calendar dates) and so never
    trip this — the absence of `.isoformat()` is the durable signal that no new
    instant-format drift (the +00:00 vs Z bug) has crept back in."""

    @pytest.mark.parametrize(
        "module_file",
        ["coach.py", "journal.py", "hr.py", "assistant.py", "assistant_db.py"],
    )
    def test_no_inline_isoformat(self, module_file):
        source = (_SRC_MODULES / module_file).read_text()
        assert ".isoformat()" not in source, (
            f"{module_file} formats an instant inline; route it through "
            "db.get_utc_now()/db.utc_days_ago() instead (R5)."
        )


def _table_names(conn) -> set:
    return {r[0] for r in conn.execute(
        "SELECT name FROM sqlite_master WHERE type='table'")}


class TestRunMigrations:
    """R7: the shared transactional migration runner extracted from journal."""

    def test_applies_in_order_and_stamps_version(self, tmp_path):
        db_path = tmp_path / "m.db"
        order = []

        def m1(cur):
            order.append(1)
            cur.execute("CREATE TABLE a (id INTEGER)")

        def m2(cur):
            order.append(2)
            cur.execute("CREATE TABLE b (id INTEGER)")

        with get_db(db_path) as conn:
            run_migrations(conn, [(1, m1), (2, m2)], label="test")

        assert order == [1, 2]
        with get_db(db_path) as conn:
            assert conn.execute("PRAGMA user_version").fetchone()[0] == 2
            assert {"a", "b"} <= _table_names(conn)
            # isolation_level restored to the sqlite3 default after the runner
            assert conn.isolation_level == ""

    def test_is_idempotent(self, tmp_path):
        db_path = tmp_path / "m.db"
        runs = []

        def m1(cur):
            runs.append("ran")
            cur.execute("CREATE TABLE a (id INTEGER)")

        migrations = [(1, m1)]
        with get_db(db_path) as conn:
            run_migrations(conn, migrations, label="test")
        with get_db(db_path) as conn:
            run_migrations(conn, migrations, label="test")  # second run: no-op

        assert runs == ["ran"]  # migration body executed exactly once

    def test_rolls_back_failed_migration_atomically(self, tmp_path):
        db_path = tmp_path / "m.db"

        def good(cur):
            cur.execute("CREATE TABLE a (id INTEGER)")

        def boom(cur):
            cur.execute("CREATE TABLE b (id INTEGER)")  # partial DDL...
            raise RuntimeError("fail mid-migration")     # ...must be rolled back

        with get_db(db_path) as conn:
            with pytest.raises(RuntimeError):
                run_migrations(conn, [(1, good), (2, boom)], label="test")

        with get_db(db_path) as conn:
            # migration 1 committed (version 1); migration 2 rolled back whole
            assert conn.execute("PRAGMA user_version").fetchone()[0] == 1
            names = _table_names(conn)
            assert "a" in names
            assert "b" not in names


class TestImmediateTransaction:
    """R7 §3.13: immediate_transaction takes the write lock up front."""

    def _make_table(self, db_path):
        with get_db(db_path) as conn:
            conn.execute("CREATE TABLE t (id INTEGER)")
            conn.commit()

    def test_commits_on_success(self, tmp_path):
        db_path = tmp_path / "t.db"
        self._make_table(db_path)
        with get_db(db_path) as conn:
            with immediate_transaction(conn) as cur:
                cur.execute("INSERT INTO t (id) VALUES (1)")
        with get_db(db_path) as conn:
            assert conn.execute("SELECT COUNT(*) FROM t").fetchone()[0] == 1

    def test_rolls_back_on_exception(self, tmp_path):
        db_path = tmp_path / "t.db"
        self._make_table(db_path)
        with get_db(db_path) as conn:
            with pytest.raises(RuntimeError):
                with immediate_transaction(conn) as cur:
                    cur.execute("INSERT INTO t (id) VALUES (1)")
                    raise RuntimeError("boom")
        with get_db(db_path) as conn:
            assert conn.execute("SELECT COUNT(*) FROM t").fetchone()[0] == 0

    def test_acquires_write_lock_eagerly(self, tmp_path):
        """A second connection cannot take the write lock while the IMMEDIATE
        transaction is open — proving the lock is held from BEGIN, not lazily on
        first write (busy_timeout=0 makes the contender fail fast)."""
        db_path = tmp_path / "t.db"
        self._make_table(db_path)
        with get_db(db_path) as conn_a:
            with immediate_transaction(conn_a) as cur_a:
                cur_a.execute("INSERT INTO t (id) VALUES (1)")
                conn_b = sqlite3.connect(db_path)
                conn_b.execute("PRAGMA busy_timeout = 0")
                with pytest.raises(sqlite3.OperationalError):
                    conn_b.execute("BEGIN IMMEDIATE")
                conn_b.close()
        # lock released after commit → writes succeed again
        with get_db(db_path) as conn:
            assert conn.execute("SELECT COUNT(*) FROM t").fetchone()[0] == 1


class TestSharedArbitrationPredicate:
    """should_accept_log_write has exactly one implementation, shared by both
    modules. It is the most safety-critical predicate in the system — journal
    used to inline it twice, and copies of arbitration logic have a record of
    drifting (the force-sync divergence)."""

    def test_both_modules_share_the_canonical_function(self):
        from modules.sync_arbitration import should_accept_log_write as canonical
        from modules.coach_logs import should_accept_log_write as coach_alias
        import modules.journal as journal
        assert coach_alias is canonical
        assert journal.should_accept_log_write is canonical

    def test_predicate_semantics(self):
        from modules.sync_arbitration import should_accept_log_write as accept
        assert accept(None, None) is True            # no row → insert
        assert accept(None, "t1") is True            # no row, token sent → insert
        assert accept("t1", "t1") is True            # equal → idempotent retry
        assert accept("t1", "t2") is True            # stored older → accept
        assert accept("t2", "t1") is False           # stored newer → stale
        assert accept("t1", None) is False           # existing row, no token → hard cutover
