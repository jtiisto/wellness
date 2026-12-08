"""
Shared fixtures for all Wellness unified app tests.

Provides:
- test_app: a FastAPI app with isolated temp databases for all modules
- client: a FastAPI TestClient pointed at test_app
- Module-specific fixtures for journal, coach, and analysis
"""
import os
import sys
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient

# Add wellness/src and wellness/mcp_servers to path for imports
_SRC_DIR = Path(__file__).parent.parent / "src"
_MCP_DIR = Path(__file__).parent.parent / "mcp_servers"
sys.path.insert(0, str(_SRC_DIR))
sys.path.insert(0, str(_MCP_DIR))

# Shared test-data seeds (one implementation for this conftest + e2e's)
sys.path.insert(0, str(Path(__file__).parent))
from seeds import seed_coach_plan  # noqa: E402

_REAL_DATA_DIR = Path(__file__).parent.parent / "data"


@pytest.fixture(scope="session", autouse=True)
def real_data_dir_gains_no_databases():
    """No test run may create a database in the real data/ directory.

    Every app-construction path in the tests must point every module's DB at a
    temp path. The hr module's build broke this twice in one day — the e2e
    conftest and test_app_lifecycle's subprocess env each hand-list module DB
    paths, and neither knew about HR_DB_PATH, so create_app() silently resolved
    the module's real data/ default. This guard turns that silent leak into a
    session-level failure for the next new module.

    Only new *.db files are checked: existing databases legitimately gain WAL
    sidecars if a dev server (bin/server.sh --test) runs alongside a test
    session, so watching for those would flake.
    """
    def db_files():
        return {p.name for p in _REAL_DATA_DIR.glob("*.db")} \
            if _REAL_DATA_DIR.exists() else set()

    before = db_files()
    yield
    leaked = db_files() - before
    assert not leaked, (
        f"Test session created database(s) in the real data/ dir: {sorted(leaked)}. "
        "Some app-construction path is missing a module's *_DB_PATH env var or "
        "db_path_overrides entry (check test/conftest.py, test/e2e_browser/"
        "conftest.py, and test_app_lifecycle's subprocess env)."
    )


@pytest.fixture(scope="function")
def tmp_journal_db(tmp_path):
    """Temporary database file for the journal module."""
    return tmp_path / "journal_test.db"


@pytest.fixture(scope="function")
def tmp_coach_db(tmp_path):
    """Temporary database file for the coach module."""
    return tmp_path / "coach_test.db"


@pytest.fixture(scope="function")
def tmp_analysis_db(tmp_path):
    """Temporary database file for the analysis module."""
    return tmp_path / "analysis_test.db"


@pytest.fixture(scope="function")
def tmp_hr_db(tmp_path):
    """Temporary database file for the hr module."""
    return tmp_path / "hr_test.db"


@pytest.fixture(scope="function")
def tmp_garmin_module_db(tmp_path):
    """Temporary database file for the garmin module's OWN storage (the
    device-clock `client_zones` table). Not garmy's health DB — that one is
    GARMIN_DB_PATH, pinned separately at a nonexistent path below."""
    return tmp_path / "garmin_module_test.db"


@pytest.fixture(scope="function")
def tmp_assistant_db(tmp_path):
    """Temporary database file for the assistant module."""
    return tmp_path / "assistant_test.db"


@pytest.fixture(scope="function", autouse=True)
def isolate_assistant_env(request, tmp_path_factory, monkeypatch):
    """Pin Assistant DB, config, workspace, auth source, and CLI binaries to
    synthetic temp paths so no test can ever touch real `data/assistant.db`,
    `~/.config/wellness/assistant.json`, `~/.gemini/antigravity-cli/`, or spawn
    a real paid CLI binary. Uses its own `tmp_path_factory` dir so tests that
    assert on an empty `tmp_path` remain unaffected. Skipped for session-scoped
    `app_server` E2E runs, which pin their own session temp directory."""
    if "app_server" in request.fixturenames:
        return

    iso_dir = tmp_path_factory.mktemp("assistant_iso")
    agy_src_cli = iso_dir / "agy_source_home" / ".gemini" / "antigravity-cli"
    agy_src_cli.mkdir(parents=True, exist_ok=True)
    (agy_src_cli / "antigravity-oauth-token").write_text("synthetic-test-oauth-token\n")
    (agy_src_cli / "installation_id").write_text("synthetic-test-installation-id\n")
    (agy_src_cli / "builtin").mkdir(exist_ok=True)

    llm_dir = iso_dir / "assistant_llm_dir"
    llm_dir.mkdir(exist_ok=True)

    monkeypatch.setenv("ASSISTANT_DB_PATH", str(iso_dir / "assistant_autouse.db"))
    monkeypatch.setenv("ASSISTANT_CONFIG_PATH", str(iso_dir / "no-such-assistant.json"))
    monkeypatch.setenv("ASSISTANT_LLM_DIR", str(llm_dir))
    monkeypatch.setenv("ASSISTANT_AGY_SOURCE_HOME", str(iso_dir / "agy_source_home"))
    monkeypatch.setenv("ASSISTANT_AGY_BIN", str(iso_dir / "no-such-agy"))
    monkeypatch.setenv("ASSISTANT_CLAUDE_BIN", str(iso_dir / "no-such-claude"))
    monkeypatch.setenv("ASSISTANT_CODEX_BIN", str(iso_dir / "no-such-codex"))

    # No test may start a real CLI model listing: the runner reports failure
    # unless a test restores it deliberately (against a fake script).
    from modules import assistant_models

    async def _no_listing(binary, args, env):
        return None

    assistant_models.reset_cache()
    monkeypatch.setattr(assistant_models, "run_listing", _no_listing)


@pytest.fixture(scope="function")
def test_app(tmp_path, tmp_journal_db, tmp_coach_db, tmp_analysis_db, tmp_hr_db,
             tmp_garmin_module_db, tmp_assistant_db, monkeypatch):
    """
    Create a test FastAPI app with isolated databases for all modules.

    This re-imports config/server to wire up temp DB paths and a temp public dir.
    """
    # Create minimal public directory structure for static file tests
    public_dir = tmp_path / "public"
    public_dir.mkdir()
    (public_dir / "index.html").write_text(
        '<html><head>'
        '<link rel="stylesheet" href="/wellness/styles.css">'
        '<script src="/wellness/js/app.js"></script>'
        '</head><body><title>Health</title>Test</body></html>'
    )
    (public_dir / "styles.css").write_text("body { margin: 0; } :root { --bg-primary: #111; }")
    js_dir = public_dir / "js"
    js_dir.mkdir()
    (js_dir / "app.js").write_text("console.log('test');")

    manifest = public_dir / "manifest.json"
    manifest.write_text('{"name":"Wellness","start_url":"/","display":"standalone"}')

    sw = public_dir / "sw.js"
    sw.write_text("// service worker stub $BASE_PATH$\nself.addEventListener('fetch', () => {});")

    icons_dir = public_dir / "icons"
    icons_dir.mkdir()
    # Create a minimal PNG (1x1 pixel)
    import struct, zlib
    def _make_png():
        sig = b'\x89PNG\r\n\x1a\n'
        ihdr_data = struct.pack('>IIBBBBB', 1, 1, 8, 2, 0, 0, 0)
        ihdr_crc = zlib.crc32(b'IHDR' + ihdr_data) & 0xffffffff
        ihdr = struct.pack('>I', 13) + b'IHDR' + ihdr_data + struct.pack('>I', ihdr_crc)
        raw = b'\x00\x00\x00\x00'
        idat_data = zlib.compress(raw)
        idat_crc = zlib.crc32(b'IDAT' + idat_data) & 0xffffffff
        idat = struct.pack('>I', len(idat_data)) + b'IDAT' + idat_data + struct.pack('>I', idat_crc)
        iend_crc = zlib.crc32(b'IEND') & 0xffffffff
        iend = struct.pack('>I', 0) + b'IEND' + struct.pack('>I', iend_crc)
        return sig + ihdr + idat + iend
    (icons_dir / "icon-192.png").write_bytes(_make_png())

    # Point the module DB-path env vars at this test's temp DBs as a safety net.
    # The per-test app below is built explicitly with temp-path overrides (R2), so
    # it doesn't depend on these; they only matter for any code that reads a DB
    # path from the environment. Importing `server` no longer builds an app
    # (create_app() runs only from the __main__ entrypoint), so there is no
    # import-time production-app build to guard against.
    monkeypatch.setenv("JOURNAL_DB_PATH", str(tmp_journal_db))
    monkeypatch.setenv("COACH_DB_PATH", str(tmp_coach_db))
    monkeypatch.setenv("ANALYSIS_DB_PATH", str(tmp_analysis_db))
    monkeypatch.setenv("HR_DB_PATH", str(tmp_hr_db))
    monkeypatch.setenv("GARMIN_MODULE_DB_PATH", str(tmp_garmin_module_db))
    monkeypatch.setenv("ASSISTANT_DB_PATH", str(tmp_assistant_db))
    # Point trends' external sources at NONEXISTENT tmp paths so no test can
    # ever read the developer's real ~/.garmy/health.db or
    # ~/.bodyspecy/bodyspec.db; the endpoints' available:false paths are the
    # default under test. Tests that want data override with fixture DBs.
    monkeypatch.setenv("GARMIN_DB_PATH", str(tmp_path / "garmin_health.db"))
    monkeypatch.setenv("BODYSPEC_DB_PATH", str(tmp_path / "bodyspec.db"))
    monkeypatch.setenv("QUESTY_DB_PATH", str(tmp_path / "questy.db"))
    # Same reasoning, one step further: bin/garmin-sync.sh is TRACKED, so the
    # garmin module's default seam resolves in every clone — a test that POSTed
    # /api/garmin/sync without this pin would run a REAL garmy sync (network
    # calls, writes to the developer's real health.db). Pointing the variable at
    # a nonexistent path makes "unconfigured" the default state under test;
    # test/garmin/ opts in to a fake script per test.
    monkeypatch.setenv("GARMIN_SYNC_CMD", str(tmp_path / "no-such-garmin-sync.sh"))

    # Patch PUBLIC_DIR before building the app (the static handlers read the
    # server module-global, which we patch below).
    import config
    monkeypatch.setattr(config, "PUBLIC_DIR", public_dir)

    import server
    monkeypatch.setattr(server, "PUBLIC_DIR", public_dir)

    # Build a fresh, fully-wired app pointed at this test's isolated temp DBs
    # via create_app's per-module overrides (R2) — no module-global poking. Each
    # module's create_router initializes its own temp DB.
    app = server.create_app(db_path_overrides={
        "journal": tmp_journal_db,
        "coach": tmp_coach_db,
        "analysis": tmp_analysis_db,
        "hr": tmp_hr_db,
        "garmin": tmp_garmin_module_db,
        "assistant": tmp_assistant_db,
    })

    yield app


@pytest.fixture(scope="function")
def client(test_app):
    """Create a test client for the unified FastAPI app."""
    with TestClient(test_app) as c:
        yield c


# ==================== Journal-Specific Fixtures ====================

@pytest.fixture
def sample_tracker():
    """Sample tracker configuration for journal tests.

    No `_baseLastModifiedAt` — the journal sync protocol treats absence of the
    token as "INSERT only if no row exists with this key", which matches what
    tests want when seeding a fresh tracker.
    """
    return {
        "id": "tracker-001",
        "name": "Water Intake",
        "category": "health",
        "type": "quantifiable",
        "unit": "glasses",
        "goal": 8,
    }


@pytest.fixture
def sample_simple_tracker():
    """Sample simple (boolean) tracker for journal tests."""
    return {
        "id": "tracker-simple",
        "name": "Exercise",
        "category": "health",
        "type": "simple",
    }


@pytest.fixture
def sample_entry(sample_tracker):
    """Sample entry data for journal tests."""
    today = datetime.now().strftime("%Y-%m-%d")
    return {
        "date": today,
        "tracker_id": sample_tracker["id"],
        "value": 5,
        "completed": False,
    }


@pytest.fixture
def journal_registered_client(client):
    """A client that has been registered with the journal module."""
    client_id = "test-client-001"
    response = client.post(f"/api/journal/sync/register?client_id={client_id}&client_name=TestClient")
    assert response.status_code == 200
    return client_id


@pytest.fixture
def journal_seeded_database(client, journal_registered_client, sample_tracker):
    """Journal database seeded with sample data for testing."""
    payload = {
        "clientId": journal_registered_client,
        "config": [sample_tracker],
        "days": {}
    }
    response = client.post("/api/journal/sync/update", json=payload)
    assert response.status_code == 200

    today = datetime.now(timezone.utc)
    days = {}
    for i in range(3):
        date_str = (today - timedelta(days=i)).strftime("%Y-%m-%d")
        days[date_str] = {
            sample_tracker["id"]: {
                "value": 5 + i,
                "completed": i == 0,
            }
        }

    payload2 = {
        "clientId": journal_registered_client,
        "config": [],
        "days": days
    }
    response = client.post("/api/journal/sync/update", json=payload2)
    assert response.status_code == 200

    return {
        "client_id": journal_registered_client,
        "tracker": sample_tracker,
        "dates": list(days.keys())
    }


# ==================== Coach-Specific Fixtures ====================

@pytest.fixture
def sample_plan():
    """Sample workout plan for coach tests (block-based format)."""
    return {
        "day_name": "Test Workout",
        "location": "Home",
        "phase": "Foundation",
        "blocks": [
            {
                "block_type": "warmup",
                "title": "Warmup",
                "exercises": [
                    {
                        "id": "warmup_0",
                        "name": "Stability Start",
                        "type": "checklist",
                        "items": ["Cat-Cow x10", "Bird-Dog x5/side"]
                    }
                ]
            },
            {
                "block_type": "strength",
                "title": "Strength",
                "rest_guidance": "Rest 2 min",
                "exercises": [
                    {
                        "id": "ex_1",
                        "name": "KB Goblet Squat",
                        "type": "strength",
                        "target_sets": 3,
                        "target_reps": "10",
                        "guidance_note": "Tempo 3-1-1"
                    }
                ]
            },
            {
                "block_type": "cardio",
                "title": "Conditioning",
                "exercises": [
                    {
                        "id": "cardio_1",
                        "name": "Zone 2 Bike",
                        "type": "duration",
                        "target_duration_min": 15,
                        "guidance_note": "HR 135-148"
                    }
                ]
            }
        ]
    }


@pytest.fixture
def sample_log():
    """Sample workout log for coach tests."""
    return {
        "session_feedback": {
            "pain_discomfort": "None",
            "general_notes": "Good session"
        },
        "warmup_0": {
            "completed_items": ["Cat-Cow x10", "Bird-Dog x5/side"]
        },
        "ex_1": {
            "completed": True,
            "user_note": "Felt strong",
            "sets": [
                {"set_num": 1, "weight": 24, "reps": 10, "rpe": 7},
                {"set_num": 2, "weight": 24, "reps": 10, "rpe": 7.5},
                {"set_num": 3, "weight": 24, "reps": 10, "rpe": 8}
            ]
        },
        "cardio_1": {
            "completed": True,
            "duration_min": 16,
            "avg_hr": 142,
            "max_hr": 149
        }
    }


@pytest.fixture
def coach_registered_client(client):
    """A client that has been registered with the coach module."""
    client_id = "test-client-001"
    response = client.post(f"/api/coach/register?client_id={client_id}&client_name=TestClient")
    assert response.status_code == 200
    return client_id


@pytest.fixture
def coach_seeded_database(client, coach_registered_client, sample_plan, sample_log, tmp_coach_db):
    """Coach database seeded with sample plan and log data for testing."""
    import sqlite3

    # Use local time for dates — coach MCP tools like get_workout_summary
    # use date.today() (local) to compute their windows. Seeding UTC dates
    # causes the seed to land outside the function's window when UTC and
    # local disagree (e.g., evening PDT).
    today = datetime.now().strftime("%Y-%m-%d")
    yesterday = (datetime.now() - timedelta(days=1)).strftime("%Y-%m-%d")

    conn = sqlite3.connect(tmp_coach_db)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON")

    # One shared seed implementation for this conftest AND the e2e conftest
    # (test/seeds.py) — the two used to carry drifting near-duplicate SQL.
    seed_coach_plan(conn, today=today, yesterday=yesterday)

    conn.commit()
    conn.close()

    # Upload log via API
    client.post(
        "/api/coach/sync",
        json={
            "clientId": coach_registered_client,
            "logs": {today: sample_log}
        }
    )

    return {
        "client_id": coach_registered_client,
        "plan": sample_plan,
        "log": sample_log,
        "dates": [today, yesterday]
    }


# ==================== Analysis-Specific Fixtures ====================

@pytest.fixture
def analysis_initialized_db(tmp_analysis_db):
    """An initialized analysis database."""
    from modules.analysis_db import init_database
    init_database(str(tmp_analysis_db))
    return str(tmp_analysis_db)


@pytest.fixture
def mock_claude_cli():
    """Mock the Claude CLI execution for analysis tests.

    Mirrors execute_claude_query's REAL contract — a (response_text, cli_meta)
    tuple and the real keyword signature. The old fake returned a bare string,
    so the seam could never catch a signature/shape regression."""
    async def fake_execute(prompt, extra_tools=None, timeout=None, llm_dir=None):
        text = "## Workout Summary\nTest response.\n\n## Performance Analysis\nAll good."
        meta = {
            "duration_ms": 1234, "duration_api_ms": 1000, "num_turns": 2,
            "total_cost_usd": 0.01, "mcp_servers": ["journal-localdb"],
        }
        return text, meta
    with patch("modules.analysis.execute_claude_query", side_effect=fake_execute) as mock:
        yield mock
