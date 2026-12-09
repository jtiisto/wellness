# Installation Guide

## Prerequisites

- Python 3.11+ with `venv` and pip (on Ubuntu/Debian: `sudo apt install python3-venv`)
- Node.js 18+ — the git hooks run the PWA's JS unit tests (`node --test test/js/*.test.js`); no npm packages are needed
- Claude Code CLI (for the Analysis module; Assistant also detects `claude`, `codex`, and `agy` on `PATH`)
- FastMCP 4.x (in `requirements.txt`) for MCP servers
- `markdown-it-py` (in `requirements.txt`) for Assistant GFM proposal parsing
- NumPy (in `requirements.txt`) for the HR analysis CLI
- matplotlib — **optional**, charts only (see below)

## Development Setup

### 1. Clone and install

```bash
cd wellness
python3 -m venv venv
source venv/bin/activate
pip install -r requirements.txt -c constraints.txt

# Enable the shared git hooks (pre-commit tests, tiered pre-push gate, post-commit dispatcher)
git config core.hooksPath githooks
```

The hooks live in `githooks/` (tracked). `core.hooksPath` is per-clone local config, so the one-time command above is required on every fresh clone — without it, the commit/push quality gates don't run. Machine-specific post-commit actions (e.g. an off-machine backup) belong in an untracked `.git/hooks-local/post-commit`, which the tracked `githooks/post-commit` dispatcher runs if present.

**Optional: matplotlib.** The HR analysis CLI (`src/hr_analysis`) renders a chart alongside its JSON report when matplotlib is importable, and skips only the chart when it isn't — so it stays out of `requirements.txt` and off production. Install it where you actually read the reports:

```bash
pip install matplotlib
```

`requirements.txt` states what the app needs; `constraints.txt` pins every package, transitive ones included, to the versions the full suite last passed with, so a fresh clone gets the same stack as the last green run. To upgrade, install without `-c`, run the full suite, and regenerate the pins from that venv. To move a single package (a new FastMCP major, say), install into a fresh venv from a copy of `constraints.txt` with only the pins that conflict with the new range removed, so every other pin holds; then run the full suite and regenerate from that venv the same way:

```bash
pip freeze --exclude-editable > constraints.txt
```

### 2. Install Playwright browsers (for E2E tests)

```bash
playwright install chromium
```

The browser needs system libraries a server install may lack; `sudo venv/bin/playwright install-deps chromium` installs them.

### 3. Start the server

```bash
./bin/server.sh start
```

The server starts on port 9000. Open `http://localhost:9000/wellness/` in a browser or add it to your phone's home screen as a PWA.

The `/wellness` prefix is baked into all frontend paths and handled by the `StripPrefixMiddleware` in the server, so it works with or without a reverse proxy.

### 4. Run tests

```bash
pytest                      # All tests (except E2E browser)
pytest test/journal/        # Journal tests only
pytest -m unit              # Unit tests only
pytest -m integration       # Integration tests only
pytest -m e2e               # End-to-end tests only
pytest test/e2e_browser/    # Playwright E2E browser tests
```

## Production Deployment

### Using the deploy script

```bash
./bin/deploy-prod.sh /path/to/production [/path/to/llm-directory]
```

What gets deployed is driven entirely by **`bin/deploy.manifest`** (the single source of truth): `src/`, `public/`, `mcp_servers/`, `requirements.txt`, `constraints.txt`, and a curated allowlist of `bin/` scripts (`server.sh`, the workout hooks, `garmin-sync.sh`, `reverse_backfill_schedule_polarity.py`). Dev tooling, `docs/`, `plans/`, `test/`, `githooks/`, and the `android/` client tree are intentionally excluded. To add or remove a deployed file, edit the manifest — the guard test `test/test_deploy_manifest.py` fails until every tracked top-level entry and `bin/` script is classified there, so nothing ships (or fails to ship) by accident. `data/` deliberately never ships — the server creates its databases on first start, keeping rsync away from live production data. The optional LLM directory argument specifies where Claude Code CLI runs analysis queries (it must contain `CLAUDE.md` and `.claude/` with MCP configs).

### Manual production setup

```bash
cd /path/to/production
python3 -m venv venv
source venv/bin/activate
pip install -r requirements.txt -c constraints.txt
./bin/server.sh start
```

> **Note:** `server.sh` is the dev/manual control script. A long-running
> production install is better managed as a systemd service whose `ExecStart`
> runs `python src/server.py --port 9000` directly — stop the service before
> deploying and start it after. `server.sh start` rotates the previous run's
> log to `server.log.1` (crash forensics) and `stop` only kills the port's
> owner if it is actually this server.

### Tailscale Setup (with Share)

Wellness and [Share](https://github.com/jtiisto/share) are designed to run side-by-side on the same Tailscale hostname using path-based routing. Both PWAs get non-overlapping scopes (`/wellness/` and `/share/`) so Chrome on Android treats them as separate installable apps.

**1. Start both servers:**

```bash
# Wellness — port 9000
./bin/server.sh start

# Share — port 9100 (separate project)
```

**2. Configure Tailscale path-based routing:**

```bash
sudo tailscale serve --https 9443 --set-path /wellness --bg http://localhost:9000
sudo tailscale serve --https 9443 --set-path /share --bg http://localhost:9100
```

**3. Verify the configuration:**

```bash
sudo tailscale serve status
```

**4. Access the apps:**

```
https://<tailscale-hostname>:9443/wellness/
https://<tailscale-hostname>:9443/share/
```

On Android, "Add to Home Screen" installs each as an independent PWA.

### Without Tailscale

The app works without Tailscale for local development and testing:

```
http://localhost:9000/wellness/
```

The `StripPrefixMiddleware` in `server.py` strips the `/wellness` prefix from incoming requests so backend routes stay at root (`/api/journal/sync`, `/api/coach/sync`, etc.) while the frontend uses prefixed paths (`/wellness/api/journal/sync`). This means the same server works both behind Tailscale (which also strips the prefix) and via direct access.

### Workout hooks

The Coach module supports pre- and post-workout hooks — shell scripts that fire when you tap Start/End Workout in the UI. The primary use case is capturing stats (training readiness, HRV, body battery) before exercise overwrites them on your fitness device.

**Configuration:**

| Variable | Default | Description |
|----------|---------|-------------|
| `PRE_WORKOUT_HOOK` | `bin/pre-workout-hook.sh` (if exists) | Script to run before a workout |
| `POST_WORKOUT_HOOK` | `bin/post-workout-hook.sh` (if exists) | Script to run after a workout |

If no env var is set, the server falls back to the example scripts in `bin/`. If neither exists, the hook buttons are hidden in the UI.

**Script contract:**

- Exit code 0 = success, non-zero = failure
- Stdout = flat JSON object with string/number/boolean/null values (optional)
- Stderr is ignored (use it for logging)

Example output:

```json
{
  "training_readiness": 70,
  "hrv_status": "balanced",
  "body_battery": 85,
  "sleep_score": 82
}
```

Hook results (exit code + parsed key/value data) are stored in `coach.db` and linked to the workout session. The example scripts in `bin/` output hardcoded sample data — replace them with real data collection (e.g., query the garmy database, call an API).

### LLM directory configuration

The Analysis and Assistant modules invoke AI CLIs in a specific working directory so they inherit MCP server configurations and project instructions. This directory is resolved in order:

1. `ASSISTANT_LLM_DIR` environment variable (Assistant module only)
2. `ANALYSIS_LLM_DIR` environment variable (shared by Analysis and Assistant)
3. `.llm-dir` file in the wellness project root (written by the deploy script)
4. Falls back to the parent of the wellness directory

### Assistant module (server)

The Assistant module powers multi-turn conversational coaching and two-phase workout-plan editing on the native Android client (`GET /api/modules?client=android`; omitted from the PWA tab list).

| Variable / File | Default | Description |
|-----------------|---------|-------------|
| `ASSISTANT_DB_PATH` | `data/assistant.db` | SQLite database storing threads, messages, active-turn leases, and idempotency receipts. |
| `ASSISTANT_CONFIG_PATH` | `$XDG_CONFIG_HOME/wellness/assistant.json` (`~/.config/wellness/assistant.json`) | Optional JSON config setting `default_provider` (`agy` / `claude` / `codex`), `turn_timeout_sec` (`1..3600`, default `360`), `providers.<id>` (`label`, `default_model`, `models`; `models` pins the list, and without it Codex and agy report their own lists, see ARCHITECTURE "Model lists"), `starters` (custom/override starter prompts merged with built-ins), and `external_mcp_servers`. |
| `ASSISTANT_AGY_BIN`, `ASSISTANT_CLAUDE_BIN`, `ASSISTANT_CODEX_BIN` | `PATH`, then `~/.local/bin/<provider>` | Optional explicit CLI binary path override per provider (when set in the environment, only that path is checked). |

`GET /api/assistant/config` resolves each provider binary via `ASSISTANT_<PROVIDER>_BIN` > `PATH` > `~/.local/bin/<provider>`, so any subset of installed CLIs works out of the box. Standard turns start their own `coach_mcp` process with `COACH_MCP_READ_ONLY=1`, which makes that process refuse every write to `coach.db`; explicit `Apply` turns (`action: "apply"`, or retrying/recovering a failed `Apply` turn) omit the variable so approved plan edits can proceed. The Assistant sets it itself; nothing needs configuring. Every turn, ordinary or Apply, can run shell commands as the server user with no sandbox, so the coaching directory's scripts work. The flag stops the Coach MCP tools only; a command or script that opens a database or writes a file itself is not restricted on any turn (`docs/ARCHITECTURE.md` has the details).

---

## MCP Server Setup

The application includes three MCP servers that provide AI tools with structured access to wellness data:

- **Journal MCP** (`mcp_servers/journal_mcp/`) - Read-only SQL access to journal tracking data
- **Coach MCP** (`mcp_servers/coach_mcp/`) - Read/write access to workout plans, read-only access to logs
- **HR MCP** (`mcp_servers/hr_mcp/`) - Read-only access to captured heart-rate sessions and their analysis

All three use the FastMCP framework and communicate over stdio transport.

`mcp_servers/pyproject.toml` packages the three as `wellness-mcp-servers` so another venv can install them and get real `coach-mcp`, `journal-mcp` and `hr-mcp` console scripts:

```bash
pip install -e /absolute/path/to/wellness/mcp_servers
```

Editable installs only: each package's `__init__` puts this clone's `src/` on `sys.path` relative to its own file, so a regular (non-editable) install loses `src/` and fails to import. The first consumer is the mcp-daemon (`~/dev/mcp-daemon`), which hosts every health MCP server in one process; the stdio setup below is unchanged and remains the fallback.

### Claude Code

Add the MCP servers to your Claude Code settings file at `.claude/settings.local.json` in the directory where Claude Code will run:

```json
{
  "mcpServers": {
    "journal-localdb": {
      "command": "python3",
      "args": ["-m", "journal_mcp"],
      "cwd": "/absolute/path/to/wellness/mcp_servers",
      "env": {
        "JOURNAL_DB_PATH": "/absolute/path/to/wellness/data/journal.db"
      }
    },
    "coach-localdb": {
      "command": "python3",
      "args": ["-m", "coach_mcp"],
      "cwd": "/absolute/path/to/wellness/mcp_servers",
      "env": {
        "COACH_DB_PATH": "/absolute/path/to/wellness/data/coach.db"
      }
    },
    "hr-localdb": {
      "command": "python3",
      "args": ["-m", "hr_mcp"],
      "cwd": "/absolute/path/to/wellness/mcp_servers",
      "env": {
        "HR_DB_PATH": "/absolute/path/to/wellness/data/hr.db"
      }
    }
  }
}
```

The `cwd` must point to the `mcp_servers/` directory so Python can resolve the module packages. The `env` overrides are optional - each server defaults to `../../data/<module>.db` relative to its own location.

The HR server starts even when `hr.db` does not exist yet (HR history starts empty — the file appears when the server accepts its first capture batch); its tools then report that in a message rather than failing to launch.

#### Verifying MCP tools

After configuring, start Claude Code in the configured directory and check that the tools are available:

```
claude
> /mcp
```

You should see `journal-localdb`, `coach-localdb`, and `hr-localdb` listed with their tools (e.g., `execute_sql_query`, `list_trackers` for journal; `get_workout_plan`, `set_workout_plan` for coach; `list_sessions`, `get_session_report` for HR).

### Gemini CLI

Add MCP servers to your Gemini CLI settings file at `~/.gemini/settings.json`:

```json
{
  "mcpServers": {
    "journal-localdb": {
      "command": "python3",
      "args": ["-m", "journal_mcp"],
      "cwd": "/absolute/path/to/wellness/mcp_servers",
      "env": {
        "JOURNAL_DB_PATH": "/absolute/path/to/wellness/data/journal.db"
      }
    },
    "coach-localdb": {
      "command": "python3",
      "args": ["-m", "coach_mcp"],
      "cwd": "/absolute/path/to/wellness/mcp_servers",
      "env": {
        "COACH_DB_PATH": "/absolute/path/to/wellness/data/coach.db"
      }
    },
    "hr-localdb": {
      "command": "python3",
      "args": ["-m", "hr_mcp"],
      "cwd": "/absolute/path/to/wellness/mcp_servers",
      "env": {
        "HR_DB_PATH": "/absolute/path/to/wellness/data/hr.db"
      }
    }
  }
}
```

The configuration format is the same as Claude Code. Gemini CLI will discover and expose the MCP tools automatically.

### MCP Server Details

#### Journal MCP tools

| Tool | Description |
|------|-------------|
| `explore_database_structure` | List tables with row counts and descriptions |
| `get_table_details` | Column schema and sample data for a table |
| `execute_sql_query` | Run arbitrary SELECT/WITH queries (read-only) |
| `list_trackers` | List tracker definitions, optionally by category |
| `get_entries` | Get journal entries by date range or tracker name |
| `get_journal_summary` | Summary statistics (completion rates, active days) |

All queries are validated to be read-only (SELECT/WITH only). A row limit is automatically applied to prevent runaway queries.

#### Coach MCP tools

Read tools:

| Tool | Description |
|------|-------------|
| `get_workout_plan` | Get plans (blocks, exercises) for a date or date range |
| `list_scheduled_dates` | List dates that have plans scheduled |
| `get_workout_logs` | Logs for a date range, with sets and pre/post workout stats |
| `get_workout_summary` | Overview of workout activity for the last N days |
| `get_exercise_history` | All logged sessions for a specific exercise |
| `search_exercises` | Search the exercise registry by name, equipment, or category |

Write tools (plans only — logs are never writable via MCP):

| Tool | Description |
|------|-------------|
| `set_workout_plan` | Create or replace a single day's plan |
| `ingest_training_program` | Load a multi-date training program (raw LLM or transformed format) |
| `delete_workout_plan` | Delete a day's plan — refused if the day has workout logs |
| `update_plan_metadata` | Update day name, location, phase, or duration without touching exercises |
| `update_exercise`, `add_exercise`, `remove_exercise` | Granular exercise editors |
| `update_block`, `add_block`, `remove_block`, `reorder_blocks` | Granular block editors |

Unlike the Journal MCP, the Coach MCP exposes no raw SQL tools — all access goes through the structured tools above. It opens the database in read-only mode for queries and read-write mode only for plan modifications.

#### HR MCP tools

Read-only throughout — the `hr` module's batch endpoints are the only writer of `hr.db`:

| Tool | Description |
|------|-------------|
| `list_sessions` | Captured sessions (newest first), each saying whether the cardio guide recorded a timeline for it |
| `get_session_report` | Full analysis of one session: HR + zones, RMSSD, DFA alpha1, bouts, quality — and, for a guided session, per-segment time in band against the recorded timeline |
| `get_latest_session_report` | The same report for the most recent capture |
| `get_aligned_timeseries` | Compact HR/quality buckets plus the guide's segment boundaries, for reading a session's shape yourself |
| `get_vo2_summary` | A planned interval structure vs. what the capture shows — for unguided captures; a guided one already carries its own |

A capture is named by its **session id** and never by a clock — no tool accepts a time window, and a guided ride's analysable extent comes from the timeline the guide recorded rather than from a caller's. Every per-session tool takes that id; `get_latest_session_report` is the one selector and picks the newest capture itself. Where one capture spans two guided exercises, the per-session tools take an `exercise_key` and ask rather than guess when it is missing.

The metrics come from the shared `src/hr_analysis` package, so these tools and the `python -m hr_analysis` CLI report the same numbers.

### Environment Variables

The MCP servers accept environment variables to override database paths:

| Variable | Default | Description |
|----------|---------|-------------|
| `JOURNAL_DB_PATH` | `mcp_servers/../data/journal.db` | Path to journal SQLite database |
| `COACH_DB_PATH` | `mcp_servers/../data/coach.db` | Path to coach SQLite database |
| `COACH_MCP_READ_ONLY` | unset | `1` makes the Coach MCP server refuse every write tool (set by the Assistant on ordinary turns) |
| `HR_DB_PATH` | `mcp_servers/../data/hr.db` | Path to HR SQLite database (shared with the server and the analysis CLI) |

### Trends module (server)

The Trends module reads the coach/journal databases via the same
`COACH_DB_PATH` / `JOURNAL_DB_PATH` variables (read-only), plus the Garmin
health DB for the body-weight chart:

| Variable | Default | Description |
|----------|---------|-------------|
| `GARMIN_DB_PATH` | `~/.garmy/health.db` | Garmin health SQLite DB (written by the external sync job). Read-only; the weight chart and the Health tab's recovery cards (HRV/RHR/sleep) hide gracefully when the file is absent. |
| `BODYSPEC_DB_PATH` | `~/.bodyspecy/bodyspec.db` | BodySpec DEXA SQLite DB (written by its sync tool). Read-only; the Health tab's composition cards and weight-chart scan markers hide gracefully when the file is absent. |
| `QUESTY_DB_PATH` | `~/.questy/questy.db` | Quest labs SQLite DB (written by its sync tool). Read-only; the Health tab's labs cards hide gracefully when the file is absent. |
| `WELLNESS_TRUSTED_CLIENTS` | loopback + Tailscale ranges | Comma-separated CIDRs of allowed client sources (the app 403s everything else — the server binds 0.0.0.0 and Tailscale is the auth layer, so LAN strays must be refused in-app). Setting the variable REPLACES the default set (`127.0.0.0/8, ::1/128, 100.64.0.0/10, fd7a:115c:a1e0::/48`); the single value `*` disables the guard. |
| `WELLNESS_CORS_ORIGINS` | *(empty — CORS off)* | Comma-separated origins granted cross-origin API access. The PWA is same-origin and the native app sends no Origin header, so leave unset unless a browser client on another origin genuinely needs access. |

The Health tab's sleep need/debt panel additionally needs
`src/modules/sleep_params.py` — the fitted constants, which are personal data
(regressed from a private sleep history) and therefore **untracked**. Copy
`src/modules/sleep_params.example.py` (placeholder values, correct shape) and
fill in your own. Without the file the endpoint returns
`{"available": false}` and the panel hides; the example values are never used
as a fallback. Deployment: `bin/deploy-prod.sh` **seeds** the file to prod when
prod does not have one and never overwrites an existing prod copy — if dev and
prod diverge, the deploy warns and leaves prod's copy alone, so a prod-only
refit is safe from a routine deploy.

### Garmin module (server)

The Garmin module triggers the external garmy sync on demand (a Trends
pull-to-refresh). It owns no database — it runs a script and reads
`GARMIN_DB_PATH` above read-only to tell when the last sync finished.

| Variable | Default | Description |
|----------|---------|-------------|
| `GARMIN_SYNC_CMD` | `bin/garmin-sync.sh` if present, else unset | The sync script the module runs. When it resolves to nothing — or to a path that does not exist — `POST /api/garmin/sync` answers `{"status": "unconfigured"}` and the client simply skips the Garmin phase, so a dev clone without garmy degrades instead of failing. |
| `GARMY_SRC` | `~/dev/garmy/src` | Where `bin/garmin-sync.sh` finds the garmy package (it is a source checkout, not a packaged dist). Read by the script, not by the server. |

`bin/garmin-sync.sh` takes two positional arguments — `last-days` (default 7)
and `resync-days` (default 3). **The defaults are the cron scope**, so the same
script serves both callers: cron runs it with no arguments, and the server runs
it as `garmin-sync.sh 2 2` for an on-demand top-up. Output is appended,
timestamped, to `~/.garmy/sync-cron.log`; the server reads only the exit code.

Because the script is tracked and listed in `bin/deploy.manifest`, deploying
**replaces** prod's untracked copy (the deploy's only never-clobber pattern is
`*-workout-hook.sh`). After the first deploy carrying it, check that cron's next
scheduled run still lands in `sync-cron.log` as expected.

### Disabling modules (optional)

All modules are enabled by default — a fresh checkout serves every tab.
A deployment can switch modules off with a comma-separated list in the
server's environment (systemd unit or `bin/server.sh` environment):

```
WELLNESS_DISABLED_MODULES=analysis
```

Effects per disabled module: its API routes are not mounted (404), it
disappears from `/api/modules` (no tab; a client whose saved active module
was disabled falls back to the first module), and its startup work is
skipped (e.g. Analysis report-recovery). Disabled modules stay maintained
and tested — re-enabling is removing the variable and restarting. Example:
a deployment that prefers Trends + interactive LLM sessions can disable
Analysis this way.

---

## Troubleshooting

### Server won't start

- Check if port 9000 is already in use: `lsof -i :9000`
- Check logs: `./bin/server.sh logs`
- Try the test port: `./bin/server.sh --test start` (uses port 9001)

### PWA shows wrong app or "already installed"

Chrome on Android identifies PWAs by scope on the same origin. If Wellness and Share don't have non-overlapping scopes, Chrome may conflate them. Both apps must be on subpaths (`/wellness/` and `/share/`) — never at root (`/`). Check `manifest.json` for correct `scope`, `start_url`, and `id` fields.

### Tailscale routing not working

- Verify config: `sudo tailscale serve status`
- Both apps must be running on their respective ports before configuring Tailscale
- Tailscale `--set-path` strips the prefix before forwarding — the apps handle this via `StripPrefixMiddleware`

### MCP server errors

- Ensure FastMCP 4.x is installed: `pip install -r requirements.txt -c constraints.txt`
- Verify the database files exist in `data/` (they are created on first server start — except `hr.db`, which appears with the first captured heart-rate batch; the HR tools say so rather than failing)
- Check that `cwd` in MCP config points to the `mcp_servers/` directory, not the individual server directory
- Test a server directly: `cd mcp_servers && python3 -m journal_mcp`

### Analysis module not working

- Ensure Claude Code CLI is installed and accessible as `claude` in PATH
- Verify the LLM directory has `.claude/settings.local.json` with MCP server configs
- Check that the LLM directory is correctly configured (env var, `.llm-dir` file, or default)
- Analysis queries time out after 180 seconds by default; individual queries can register a longer `timeout` (the built-in weekly review uses 400s)
