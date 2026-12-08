# Architecture

## Overview

Wellness is a modular, self-hosted health application: five user-facing modules plus two headless (API-only) modules, sharing a unified backend, and **two clients** — an offline-capable PWA (focused on Journal, Coach, Trends, and Analysis) and a native Android app — speaking the same protocols against the same server. A module owns its own SQLite database, API router, sync protocol, and frontend state — with deliberate, documented departures: Trends owns no database (it reads the others' through read-only accessors), Assistant has an Android tab and no PWA surface, HR has no tab on either client (its writing client is the Android app; its readers are a CLI and an MCP server), and Garmin is a headless command surface with a one-table device-clock DB.

```
  ┌──────────────────────────────┐      ┌──────────────────────────────┐
  │         PWA Frontend         │      │    Native Android client     │
  │  Journal · Coach · Analysis ·│      │  Journal · Coach · Analysis ·│
  │            Trends            │      │  Trends · Assistant · Tools  │
  │   LocalForage (IndexedDB)    │      │  Room (SQLite) · BLE strap   │
  └───────────────┬──────────────┘      └───────────────┬──────────────┘
          HTTP sync / fetch                HTTP sync / fetch + HR batch POST
                  │                                     │
┌─────────────────┼─────────────────────────────────────┼───────────────┐
│                 ▼                                     ▼               │
│  ┌─────────┐ ┌───────┐ ┌────────┐ ┌───────────┐ ┌──────────┐ ┌──────┐ │
│  │  /api/  │ │ /api/ │ │ /api/  │ │   /api/   │ │  /api/   │ │ /api │ │
│  │ journal │ │ coach │ │ trends │ │ assistant │ │ analysis │ │ /hr  │ │
│  └────┬────┘ └───┬───┘ └────┬───┘ └─────┬─────┘ └────┬─────┘ └──┬───┘ │
│  journal.db  coach.db    (no DB —  assistant.db  analysis.db   hr.db  │
│                          read-only      │            │                │
│                          accessors)   agy · claude · codex CLI        │
│                                              │                        │
│                                   ┌──────────┴─────────┐              │
│                                   │     MCP Tools      │              │
│                                   │  journal · coach   │              │
│                                   │    hr · garmin     │              │
│                                   └────────────────────┘              │
│                        FastAPI + Uvicorn                              │
└────────────────────────────────────────────────────────────────────────┘
```

## The Two Clients

|  | PWA (`public/`) | Android (`android/`) |
|---|---|---|
| Stack | Preact + Signals + HTM, no build step | Kotlin, Jetpack Compose, Room, Ktor |
| Offline store | LocalForage (IndexedDB) | Room, `isDirty` + `dirtyGeneration` flags |
| Tabs | Server `GET /api/modules` (default PWA projection excludes `"pwa": False` entries, plus `public/js/app.js` filters against `importMap` on both live fetch and `localStorage` fallback: Journal · Coach · Analysis · Trends), plus a Tools menu (force sync, data export, debug log) | Server `GET /api/modules?client=android` filtered to compiled Android screens (`Journal · Coach · Analysis · Trends · Assistant` in `config.MODULES` order — typically 4 + **Tools** when `analysis` is disabled in prod; horizontally scrollable when >5 total tabs), plus **Tools** (sync/export/logs, **server address book**, **HR-strap pairing**) |
| HR capture | — | The only capture client: Garmin chest strap over BLE → the `/api/hr` batch endpoints |
| Interactive AI | One-shot Analysis reports only | **Assistant** (multi-turn interactive threads across `agy` / `claude` / `codex`, starters, propose-then-`Apply`, auto Coach sync) plus Analysis |
| Report status markers | Wire tokens render as emoji | The same tokens render as monochrome ink marks + mono words |
| Visual design | Dark-theme CSS | The Logbook design language (paper/ink). Authority: `docs/conventions/logbook-design.md`, a generated mirror of the shared conventions module; implementation: `android/specs/logbook-design-system.md` |

Everything protocol-level is **identical by construction**, not by coincidence: sync logic is ported as pure functions with mirrored test suites (the `test/js` suites and their Kotlin unit-test twins pin the same cases), shared judgment rules get exactly one predicate per stack (see the emptiness rule below), and the HR wire contract is pinned by one golden-fixture directory both test suites read (`test/hr/golden/`). The server is the single arbiter for both clients, and a protocol change lands as **one atomic commit** across server, PWA, and Android — the repo's git hooks are path-scoped so such a commit runs both toolchains' gates. The Android tree is self-contained for build and workflow concerns (`android/CLAUDE.md`, `android/specs/`) and defers to this document for every wire contract.

## Design Principles

**Module isolation.** Each module has its own database, API prefix, frontend state, and sync logic. Modules share only the FastAPI process, static file serving, and frontend shell (tab navigation). A *headless* module (HR) is the same thing minus the frontend half: it is mounted and isolated identically, but carries no tab and no client state. A module can be disabled without affecting others via `WELLNESS_DISABLED_MODULES`. Data-layer isolation is **structural, not by-convention**: each router captures its own injected `DbAccessor` (no module-global DB path), so nothing at module scope can leak one module's — or one instance's — database into another's.

**Offline-first.** The entire app works offline after at least one online visit. The service worker precaches the app shell — HTML, CSS, and every JS module including the vendored runtime libraries (see Frontend below); the precache list is generated server-side by walking `public/`, so it never drifts from the real asset tree. There is no third-party CDN to be unreachable. Journal and Coach persist all data locally in IndexedDB via LocalForage. The modules list is cached in localStorage so the app shell loads offline. The Analysis module caches report history and individual reports in LocalForage for offline viewing; new queries require server connectivity and show a toast if unreachable. Sync happens automatically when the server is reachable.

**No build step.** The frontend uses Preact with HTM (tagged template literals) instead of JSX. ES6 modules are loaded directly by the browser with no bundler, transpiler, or build pipeline.

**No ORM.** All database access uses raw SQLite3 with parameterized queries and context managers. Schema migrations are handled defensively with `CREATE TABLE IF NOT EXISTS` and `ALTER TABLE ADD COLUMN` wrapped in try/except.

**AI as a service, not a dependency.** The Analysis and Assistant modules are the only components that depend on external AI. They invoke local AI CLIs (`agy`, `claude`, `codex`) as subprocesses, meaning the rest of the app functions without any AI infrastructure.

## Sync

Both Journal and Coach modules use a shared `SyncScheduler` class (`public/js/shared/sync-scheduler.js`) that handles automatic synchronization. Each module creates its own scheduler instance with module-specific sync functions and state getters.

### SyncScheduler

The scheduler triggers sync automatically based on:

- **Edit debounce** — When local data changes, sync is scheduled after a 2.5s debounce window to batch rapid edits
- **Periodic polling** — Every 30s (Coach first polls the cheap `/plans-version` and full-syncs only on a version change or local dirty data; Journal has no pre-check and runs a full sync every tick)
- **Network restore** — Syncs immediately when the browser comes back online
- **Page visibility** — Re-syncs when the app regains focus after being backgrounded

Error handling uses exponential backoff (5s base, 120s max). Network errors retry silently; server errors show toast notifications. The scheduler pauses when the app is backgrounded or offline.

### Journal: Optimistic Concurrency on Opaque Timestamp Tokens

The Journal tracks fine-grained daily data (supplements taken, habits checked) for a single sequential client. Sync uses optimistic concurrency on an opaque server-issued timestamp token (`_baseLastModifiedAt`) — the client wall clock is never part of the server's comparator, so client clock skew cannot cause legitimate edits to be rejected.

**Protocol:**

1. **Client registers** with a unique ID (`POST /sync/register`) — debug breadcrumb only, no correctness dependency.
2. **Pull** changes since last sync (`GET /sync/delta?since=<timestamp>`). Omitting `since` returns the full current sync window — all active trackers plus the last 7 days of entries — for initial pull / post-reinstall. The response's `serverTime` (which the client stores and sends back as the next `since`) is a **watermark stamped before the reads and offset a couple of seconds into the past** (`db.sync_watermark`), and the two reads run in one snapshot (`db.read_transaction`). This closes a boundary race: stamping `serverTime` *after* the reads let a write that committed mid-read carry a timestamp below `serverTime` yet be unseen by the pull, then be skipped forever by the next `> since`. The small overlap re-delivers such a row on the next pull; re-delivery is harmless because the client applies non-dirty rows idempotently and skips rows it holds dirty. (Coach's `GET /sync` uses the same watermark.)
3. **Upload** changed records (`POST /sync/update`). Each record carries `_baseLastModifiedAt` — the last server-issued stamp the client observed for that row. Brand-new records omit the field; the server treats absence as "INSERT only if no row exists with this key". **The upload response's `serverTime` is never the pull watermark** — only the delta's is (same rule as coach, and as the native client). Storing the upload's stamp over the delta's discarded the overlap, so a row the other client committed between this client's delta and its upload fell outside the next `> since` window and was never delivered — silent cross-client staleness until that row was next touched. Belt and braces: the client no longer advances the cursor there, *and* the upload envelope's `serverTime` is itself backdated by the same overlap (`db.apply_watermark_overlap`, the single subtraction `db.sync_watermark` also uses) so an older client generation applying the old rule stays correct. Only the envelope moves — the per-record `lastModifiedAt` stamps in the same response are the real write time, because they are the base tokens the next upload echoes.
4. **Per-record acceptance:** if `stored.last_modified_at <= incoming._baseLastModifiedAt`, the upload overwrites the stored row and the server stamps the new `last_modified_at`. Equal timestamps accept (the typical case: client pulled, then uploads an edit without any intervening server-side change).
5. **Per-record rejection:** if the stored timestamp is strictly newer than the client's base token, the record is rejected with `errorKind: "stale"` (or `"missing"` when the server has no row matching a base-token-bearing upload). The reject response carries the current `serverRow` so the client recovers in-cycle without waiting for the next delta pull. This is also how the lost-response case settles: a retry after a successful-but-unacknowledged upload arrives with a now-stale base token, the server returns the current row, and the client adopts it — same-content edits converge.
6. **`missing` is a deletion instruction.** There is no row to mirror, so `serverRow` stays `None` and the rejection carries `deleted: true`: *this row does not exist here — converge by dropping it locally*. Both clients treat a rejection as **resolved** (it clears the record's dirty flag), so without the instruction the client kept a row the server did not have, permanently and invisibly — never re-uploaded because no longer dirty, and undeliverable by any delta, which can only carry rows that exist. The client routes a missing tracker through the same cleanup as a server-side delete (drop the tracker, its entries, and their dirty state) and drops a missing entry on its own; the dirty purge is unconditional even for a record re-edited mid-sync, because a dirty key whose row is gone from `dailyLogs` can never upload again and would pin the sync indicator red forever (`computeDropDeletedEntries`). **Only genuinely-absent rows get the flag** — a `stale` rejection carries a real `serverRow` and never it, so the field cannot become a general deletion channel. Note the two distinct levels: `serverRow.deleted` is a real soft-deleted tracker row (the tombstone the client already knew), the rejection-level `deleted` means *no row at all*. How the state arises: nothing in the app hard-deletes a tracker or an entry (tracker deletion is a soft `deleted` flag, and entries outlive their tracker for MCP history), so `missing` means the server's rows were replaced out from under a client that still holds tokens — a restore from backup, a re-created DB, or a client pointed at a different instance (e.g. the `--test` server on 9001 while holding prod tokens). Rare, but previously permanent. Additive on the wire: the field is a sibling of `errorKind`, both clients read `serverRow` only, so any client generation that predates it is unaffected.

**Sync status:** green (clean), red (dirty data), gray (offline / never synced).

**Key design choices:**
- No user-visible conflict UI: conflicts resolve silently, server-side. The
  per-record arbitration, watermark-overlap and missing-rejection rules below
  are what make that safe with two clients editing concurrently
- Server is the only arbiter; the client never compares two client-generated timestamps
- Soft deletes via `deleted` flag — entries persist server-side even after their tracker is soft-deleted, so MCP queries can analyze historical data
- Tracker IDs are UUIDs (`crypto.randomUUID()`), so creating a new tracker with the same name as a deleted one mints a distinct row — old and new histories stay structurally separate
- Sync delta filters `JOIN trackers ON t.deleted = 0` so the client only sees entries for active trackers; MCP read tools intentionally return entries for deleted trackers
- Overwrites archive the prior row to `entries_archive` / `trackers_archive` with a 14-day retention window for manual SQL recovery
- LocalForage carries an `app_schema_version` so a future protocol change can detect stale local data and force a clean re-pull

**Data model:**
```
trackers (id, name, category, type, meta_json, last_modified_at, deleted)
entries  (date, tracker_id, value, completed, last_modified_at)
         PRIMARY KEY (date, tracker_id)

entries_archive  (id, date, tracker_id, value, completed, last_modified_at, superseded_at)
trackers_archive (id, tracker_id, name, category, type, meta_json, deleted, last_modified_at, superseded_at)
```

The `trackers.version`, `trackers.last_modified_by`, `entries.version`, `entries.last_modified_by` columns and the `sync_conflicts` table remain in the schema as vestigial artifacts of the previous protocol — they are no longer read or written, and the physical drop is deferred indefinitely to avoid a risky `CREATE NEW + INSERT SELECT + DROP + RENAME` recreate cycle.

**Tracker `meta_json` — free-form settings passthrough.** Any tracker field the sync protocol doesn't own (`_TRACKER_RESERVED_KEYS` in `journal.py`) is serialized into `meta_json` on upload and merged back onto the tracker on read. The server does not interpret most of it — `unit`, `defaultValue`, `accumulator`, and the legacy `frequency`/`weeklyDay` ride this passthrough with full optimistic-concurrency arbitration, archiving, and delta for free, because the tracker row is the sync unit. (`scheduleHistory` and `polarity` are **no longer** in `meta_json` — they are reserved keys stored in dedicated columns; see **Canonical storage** below.) New settings are additive: no wire/schema change and no LocalForage schema bump.

**Tracker scheduling (`scheduleHistory`).** A tracker is scheduled on a set of weekdays (integers `0`=Sun..`6`=Sat). The schedule is *effective-dated* so a later change never rewrites the past: `meta_json.scheduleHistory` is an array of segments `{ effectiveFrom: 'YYYY-MM-DD', days: [0..6] }`. "Which days is this tracker expected on, as of date D" picks the segment with the greatest `effectiveFrom <= D` (falling back to the earliest segment when D precedes all of them). Absence of `scheduleHistory` means "daily" (all days) — the derivation also honors the legacy `frequency: 'weekly' + weeklyDay` shape, so pre-existing trackers need no data migration. As a one-time cleanup the client *normalizes* legacy trackers on load and on delta apply (`normalizeTrackerSchedule` / `computeNormalizedConfig`): a legacy weekly tracker becomes a single genesis segment `[weeklyDay]`, a daily/absent one just drops the fields (absence == daily), and changed trackers are marked dirty so the cleaned shape uploads and the server converges. It is idempotent (a no-op once converged) and the legacy derivation fallback is retained, so an un-normalized tracker keeps working until it does.

Writes follow an **apply-from-today** rule set (all client-side, in `public/js/journal/utils.js` `computeScheduleHistoryUpdate`): a no-op guard (an unchanged day-set writes nothing); the first edit of a legacy/daily tracker materializes a genesis segment carrying the old schedule from a far-past sentinel (`SCHEDULE_GENESIS_DATE = '0000-01-01'`, which sorts below any real date) plus the new schedule effective today; a same-day re-edit replaces the latest segment in place (keeping `effectiveFrom` strictly increasing); any later change appends a new segment. Past segments are immutable, so history stays interpreted against the schedule that was in effect at the time.

**Pausing.** A tracker is *paused* by writing an **empty-days** segment (`days: []`) — an effective-dated schedule change like any other, so it flows through the same write rules (pause appends a today `[]` segment; a same-day unpause replaces it; a new tracker can be born paused with a single genesis `[]` segment). Because the data model already treats empty scheduled-days as "no days", pause is entirely UI-level and needs no protocol change: an empty set makes `isExpectedOn` false so the grid hides the tracker (`shouldShowTracker`) and the 7-day dots render `off`, and the MCP counts zero scheduled days so every adherence rate is null ("nothing to measure"). Prior segments are untouched, so pre-pause history stays fully interpreted and the pause window is self-documenting (the `[]` segment's `effectiveFrom` is the pause date). The config UI seeds the weekday picker for a paused tracker from `lastActiveScheduleDays` (the most recent non-empty segment) so unpausing restores the pre-pause days rather than snapping to Daily. This empty-days escape hatch is why the `buildTrackerSaveFields` empty→Daily coercion (a footgun-guard against saving a tracker onto *no* days) applies **only to non-paused saves** — `paused: true` bypasses it.

**Local-date rule.** Day-of-week is derived from the *local* calendar date (`parseLocalDate(dateStr).getDay()`), and segment selection is a plain `YYYY-MM-DD` string comparison — no `Date`, no timezone. `new Date('YYYY-MM-DD')` (UTC-midnight parse) is deliberately avoided because it shifts the weekday in negative-offset timezones; a pinned unit test runs under `TZ=America/Los_Angeles` to guard this.

**Grid visibility.** A tracker shows on a date when it is *expected on that date* **or** *already has a log entry that date* (`shouldShowTracker` = `isExpectedOn` OR entry-exists). The entry-exists predicate is simply presence of a record for the tracker in that day's log — even an empty `completed: false` one — so an exceptional off-schedule entry (e.g. a weekday-only supplement taken on a weekend) stays visible and editable. This visibility rule is deliberately separate from any goal/completion semantics, and from the judgment rule below: an emptied row keeps its place on screen precisely so it can still be found and written to.

**Entry presence for judgment (the emptiness rule).** Unchecking a checkbox does **not** delete the entry row — every client writes `{completed: false}` and keeps it, and the wire has no entry delete (deletions are tombstoned at the *tracker* level only). Judgment therefore cannot key off row existence, or an uncheck could never be retracted and the day would read "missed"/"broken" forever. **For every judgment site, an entry counts as present iff `completed == true` OR its value is non-null.** An all-empty row (`completed` false/absent, no value) judges exactly like no row at all. A written value keeps the row counted even once the box is cleared — the value is the assertion, and blanking the field is its retraction.

One predicate per stack, and nothing else may re-derive it: `entry_present` / `entry_present_sql` (`src/modules/journal_adherence.py`), `entryCountsAsLogged` (`public/js/journal/utils.js`), `EntryDto?.countsAsLogged()` (`core/data/journal/TargetLogic.kt`). The SQL form exists because several server aggregates judge presence without loading rows (first/last-entry bounds, summary `COUNT`s, the Trends focus `HAVING` gate); it spells `completed = 1` explicitly, since the column is nullable and `NULL OR …` is not false in SQLite.

**Blanking means clearing the value, not writing an empty one** — the write-side obligation the rule depends on. `""` and `0` are values, so a client that echoes a blank field back into storage leaves the row asserting a logged day that nothing on screen shows (the bug the note widget shipped with: it wrote its text unconditionally, and only the *checkbox* half of its patch looked at blankness, so a cleared note could never be retracted). Every value widget on both clients therefore clears on an empty commit: the numeric field, the checkbox taking back its own seeded default, and the note field on a blank edit. Android clears to *absent*, the PWA writes an explicit null; the server stores NULL for either, since an omitted `value` and a `value: null` are the same upload. Blankness for text is each client's idiomatic test (Kotlin `isBlank()`, JS `trim()`), which can differ only on exotic unicode whitespace — accepted, not unified. Rows that already stored `""` before this rule are **not migrated and not rewritten on read**: they keep counting as logged until the user blanks the field once more, which now takes.

The rule is **judgment-only**. Raw listings are untouched and still return every stored row: the sync delta, the MCP's `get_entries`, and the Trends chart series (a client needs the `completed: false` point to render it). The storage distinction between an *absent* and an *explicitly-null* value is likewise unchanged at the wire and DB layers — both simply read as "no value" when judging.

Segments are objects (not bare arrays) so a future `kind` discriminator (rolling multi-week cycles, weekly counts) can be added without another migration.

**Canonical storage.** `scheduleHistory` and `polarity` live in **protocol-owned columns** — `trackers.schedule_json` (the segments array as JSON) and `trackers.polarity` (added by migration 3, mirrored on `trackers_archive`). The server captures them from the tracker upload into the columns on every upsert, archives them with the prior row, and emits them as top-level `scheduleHistory` / `polarity` fields on read — so the **sync wire shape is unchanged** (they were already top-level in the tracker dict; only the storage location moved). They are `_TRACKER_RESERVED_KEYS`, so they are **the single source of truth and are no longer written into `meta_json`**; migration 4 stripped the transitional copies out of every live and archived `meta_json` blob (lifting into the column first for any row whose column was NULL). Rollback to a pre-columns revision therefore requires a data step: run `bin/reverse_backfill_schedule_polarity.py` to re-embed the column values into `meta_json` before reverting the code. This makes the schedule and polarity canonical server data so the journal MCP can compute schedule adherence server-side (and `list_trackers` merges the columns into its `metadata` dict, so its consumer shape is unchanged). Adherence is still deliberately kept out of `get_journal_summary`, whose completion rate stays entries-based.

**Tracker polarity.** `polarity` (the canonical `trackers.polarity` column) is an optional `'positive' | 'negative' | 'neutral'` label (absent = unspecified/neutral) describing a tracker's valence — e.g. a habit to build (`positive`), a behavior to avoid (`negative`), or a neutral measurement. The collapsed-category summary and the expanded row's 7-day dots now read it (below), and the MCP adherence tool is the other consumer; it stays out of the checkbox/completion logic. It is kept orthogonal to scheduling (meaning vs. routine).

**Tracker targets.** A quantifiable tracker can carry a typed value target — `{min?, max?}` numbers (min-only = at-least, max-only = at-most, both = range, `min == max` = exact). Like the schedule, it is **effective-dated** so a goal change never rewrites past adherence: `targetHistory` is an array of `{ effectiveFrom: 'YYYY-MM-DD', target: {min?,max?}|null }` segments, selected per date by the same shared segment rule (greatest `effectiveFrom <= D`, earliest fallback, genesis sentinel `'0000-01-01'`; a `target: null` segment records a target removed effective-dated). It is stored in the canonical **`trackers.target_json`** column — a **brand-new field, single-source from day one** (`target` / `targetHistory` are `_TRACKER_RESERVED_KEYS`, never in `meta_json`; migration 5 just adds the column, no backfill; mirrored on `trackers_archive`; emitted top-level on read, wire-invariant). The client parses a single text input ("10" → polarity-defaulted min/max, "150-170" → range) into the typed shape (`parseTarget`/`formatTarget`) and writes `targetHistory` with the same apply-from-today rules as the schedule (shared `selectSegmentForDate` on read, shared segment-edit core on write). Adherence's target-aware "met" evaluation lives in the MCP (`compute_adherence`); the journal grid additionally shows a **single-day** status inline (progress/headroom/range line per row) via a pure JS twin (`targetStatus`/`dayStatus` in `public/js/journal/utils.js`) kept faithful to `adherence.py` by a mirrored assertion table — windowed adherence math is deliberately never duplicated client-side.

**Collapsed-category summary.** Each collapsed category pill carries a schedule- and polarity-aware rollup (`categorySummary` / `formatCategorySummary` in `public/js/journal/utils.js`): among trackers *expected* that day (not-expected ≠ missed), only **actionable** ones — a non-neutral polarity (build/avoid) or a target in effect — are judged, bucketed by single-day `dayStatus`, so a checked positive habit, an avoided (un-logged) negative, and a value meeting its target all read "on track" ("3 of 4 on track" / "All on track"). Untargeted **neutral** trackers are *observations* (e.g. a "Headache" log), not goals: they are excluded from the on-track fraction and, when a category is pure observation, shown as denominator-free activity ("2 logged"); an all-observation day with no entries is suppressed. It is a single-day view (no naive completion count); windowed adherence stays in the MCP. Each expanded row also carries a **7-day dot row** (`recentDayStates`): the same single-day predicate repeated across the last seven local days (off-schedule days muted, today marked) — actionable trackers show met/partial/missed, observations show noted/quiet — giving recent texture without duplicating windowed adherence, which remains MCP-only.

### Coach: Per-Record Server-Token Arbitration

The Coach module handles workout plans (authored server-side, typically by AI) and workout logs (written by the user during a session). Plans flow one-way from server to client. Log writes use **per-record optimistic concurrency** — full journal parity (R1 + R3): a server-issued token per *record* (one feedback record + N exercise records per day), so client clock skew can never reject a legitimate edit, and a partial/multi-device payload can never destroy un-mentioned records. The client echoes the last server `_lastModified` it saw for each record as that record's `_baseLastModifiedAt`; the server compares its own *stored* stamp against that *server-issued* base, never the client's wall clock, and applies each record independently via **upsert** (never a whole-day delete-and-rebuild).

**Protocol:**

1. **Client registers** (`POST /register`)
2. **Sync pull** fetches plans (all or since last sync) and logs (30 days or since last sync) (`GET /sync?client_id=<id>&last_sync_time=<timestamp>`)
3. **Log upload** sends workout logs (`POST /sync`); the day carries a `_baseLastModifiedAt` for its feedback record and each exercise carries its own. The server arbitrates each record independently (no existing row or NULL stamp → insert; `stored.last_modified <= base` → update, replacing that exercise's sets/items; stale base → keep the server's record; **hard cutover** — a token-absent write to an existing record is rejected). Un-mentioned exercises are never touched. There is **no whole-upload reject**: the server returns the reconciled day per uploaded date in `results[date]` (the merged `serverRow`, carrying each record's `_lastModified`), which the client adopts under its generation check. The existing day is archived to `*_archive` before mutation (14-day recovery). (`_lastModifiedAt` is retained as an advisory/display field only — never the arbiter.) **Unchanged-content guard:** an accepted record whose client-owned content already equals the stored row is not written at all — no UPDATE, no re-stamp, no set/checklist delete+reinsert. Clients upload the WHOLE day, so re-stamping records the upload merely carried turned one set tick into a fresh stamp on every record of the day, staling every other device's base tokens and manufacturing rejections for records nobody edited. The comparison asks "would this write be a no-op at the storage level" — the four exercise scalars plus the complete set and checklist lists in storage order, against rows read back from the DB — and biases every ambiguity to *changed*, because a false "unchanged" would silently drop an edit while a false "changed" merely costs a stamp. (`_set_row_values` is the single normalization used by both the INSERT and the comparison, so they cannot drift.) Server-derived metadata — `session_id`, `exercise_id`, `canonical_slug` — still re-resolves from the plan on an unchanged record, but **without** advancing the stamp: none of it is in the lean sync shape, so no client learns it, and stamping for a change no client made is the amplification being removed (`exposure` remains frozen at first insert either way). Consequence for consumers: an ACCEPTED upload can legitimately return a record's OLD stamp; adopting it verbatim is correct, since arbitration accepts on `stored <= base`.
4. **Change detection** via `GET /plans-version`, which returns the latest timestamp across plan edits (`workout_sessions.last_modified`), plan deletions (`deleted_plans.deleted_at`), **log writes** (`workout_session_logs.last_modified`), and **log-entry deletions** (`deleted_exercise_logs.deleted_at`) — so another device's logged sets reach a continuously-visible client on the next 30s poll, not only on a refocus. The scheduler polls this endpoint every 30 seconds, triggering a full sync when the version changes (the poll records the version it saw, so a version moved by a log stamp doesn't re-trigger every tick).
5. **Plan deletion propagation** — When a plan is deleted via MCP, a tombstone is written to `deleted_plans`. Incremental sync includes a `deletedPlanDates` array for tombstones newer than `last_sync_time`. The client removes those dates from local storage. Tombstones are pruned automatically when they age out of the sync window. Only future/unlogged plans can be deleted — plans with workout logs are immutable.
6. **Log-entry deletion propagation** — The client deletes one exercise entry (today: the ad-hoc extra session's Delete button) by replacing it with a local tombstone `{"_deleted": true, "_lastModified": <last server stamp>}`; an UNSTAMPED entry (never adopted a sync response) becomes a stampless tombstone — it uploads, is rejected against an existing row (hard cutover), and the adopted server row lets the user re-delete with a fresh stamp, instead of the old remove-the-key behavior that silently resurrected the server copy. A day carrying a pending tombstone always uploads (`logHasPendingDeletions`), even contentless and never-synced. The tombstone rides the normal upload (`withBaseTokens` echoes its stamp as `_baseLastModifiedAt`) and is arbitrated with the same `should_accept_log_write` predicate: accepted → the server hard-DELETEs the `exercise_logs` row (children removed explicitly; the day was already archived) and records `(date, exercise_key, deleted_at)` in `deleted_exercise_logs`; stale base (a remote edit won) → rejected, the surviving row returns in `results[date]` and the deleting client re-adopts it (server-wins); row already gone (retry) → idempotent tombstone refresh. On result adoption, an uploaded tombstone is always resolved by its verdict — even on a date re-modified mid-sync (the general per-record rule below; a tombstone's token is additionally never advanced): `serverRow` carries the key → the delete lost, adopt the surviving record; key absent → drop the tombstone. (Merely advancing the tombstone's token there turned a REJECTED delete into an accepted one on retry, destroying the other client's newer edit.) The tombstone then guards against **resurrection**: a later edit that echoes a base token for the deleted record is rejected (delete wins — the token proves it edits the deleted row), while a token-less create is a deliberate re-add and clears the tombstone. **Re-add over a pending local tombstone** (delete → immediately add again, before the delete synced): `withEntryUpdated` drops `_deleted`, KEEPS the stamp, and marks the entry `_readd: true` — against a still-live server row the kept stamp wins as a normal update; against an already-deleted row the `_readd` marker tells the resurrection guard this client authored the delete itself, so the insert is accepted and the tombstone cleared. (`_readd` is transient — never stored or echoed by the server.) Other clients converge because the incremental log query re-delivers a day whose tombstone is newer than `last_sync_time` (a hard DELETE leaves no child stamp to move the day) — the adopted server day simply lacks the key. Deleting the last entry keeps the (empty) `workout_session_logs` row, matching the existing emptied-synced-day behavior. Tombstones are pruned with `deleted_plans` when they age out of the sync window.

**Sync safety layers:**
- **HTTP cache prevention** — `GET /sync` returns `Cache-Control: no-cache, no-store, must-revalidate`; client fetch calls use `cache: 'no-store'`. Prevents stale sync responses from being served from browser HTTP cache (e.g., after Android storage clear).
- **Per-record arbitration** — `_store_log()` arbitrates the feedback record and each exercise record via the pure `coach_logs.should_accept_log_write(stored, base)`: server-stamp vs server-issued base token, no client clock. Accepted records upsert; stale records keep the server's version. The reconciled day is returned in `results[date]` for the client to adopt.
- **Upsert, not delete-rebuild** — exercises absent from a payload are never touched, so a partial or multi-device upload (`{ex1,ex3}` over server `{ex1,ex2}`) merges to `{ex1,ex2,ex3}` instead of dropping `ex2`. (The R3 successor to the old whole-day delete-and-rebuild and its zero-exercise content guard, both removed — feedback-only uploads are now safe and accepted.)
- **Batch transaction wrapping** — `workout_sync_post` wraps the multi-date `_store_log` loop in a `BEGIN IMMEDIATE` transaction with auto-rollback on failure (atomic across dates, and across the coach MCP writer process).
- **Soft-delete archive** — Before mutating an existing day, all its data (session log, exercise logs, set logs) is copied to `*_archive` with a `superseded_at` timestamp (defensive, so any overwrite is recoverable). Archives older than 14 days are purged during sync.
- **Client upload selection** — The upload phase sends a dirty date's log when it carries content **or** when the server already knows the day (a token-bearing *empty* log is a deletion update: each emptied record echoes its base token, the server clears its copy under normal per-record arbitration). Dirty dates that can never upload — the log was pruned out of the sync window, or is empty and was never synced — are dropped from the dirty set with a debug breadcrumb instead of wedging the client red forever. The set of dates whose dirty flag clears via the generation check is exactly the set sent. Both `triggerSync` and `forceSync` echo per-record tokens and adopt the reconciled `results` day.
- **Result adoption is per record on a re-modified date** — A date whose generation moved during the POST is adopted neither wholesale nor not at all: the generation counter is per DATE, so it says nothing about WHICH record the user touched, and `advanceRecordTokens` decides one record at a time. A record that was uploaded and is still identical to what went on the wire (uploaded copy minus its echoed `_baseLastModifiedAt`, compared structurally) has been arbitrated, so the server's row IS its verdict and replaces the local copy — accepted merge and rejection survivor alike. Only a record that *differs* from the uploaded copy is the actual mid-sync re-edit: it keeps its content and advances its token to the server's stamp, or its retry would echo a base the server has already moved past and the re-edit would be rejected away. A record absent from the upload was created after the payload was built, has no verdict, and is left untouched (as is every record when the caller passes no uploaded map at all). `session_feedback` is arbitrated on the day token, so the same identical-to-uploaded test decides whether the server's feedback is adopted; the day token advances either way, since a feedback re-edit's retry needs a fresh base too. Keeping ALL local content while advancing EVERY token — the behavior before this rule — left content the server had just REJECTED sitting behind a winning base: the next cycle passed `stored <= base` and silently destroyed the other client's newer accepted edit, on every device. The native Android client mirrors this record-for-record; the two clients must arbitrate identically or they diverge.

**Sync status:** green (clean), red (dirty logs), gray (offline).

**Key design choices:**
- Plans are read-only from the client's perspective (created via MCP or direct DB access)
- Logs use per-record server-token arbitration (R1 + R3): a server-issued token per feedback/exercise record applied via upsert, never the client clock and never a whole-day rebuild — full journal parity (un-mentioned records preserved; conflicting records resolve server-wins)
- Relational plan structure: session -> blocks -> exercises -> checklist items
- Relational log structure: session log -> exercise logs -> set logs
- Canonical exercise slugs link planned exercises to logged exercises and the exercise registry
- Plans with logs cannot be deleted — the MCP delete tool enforces this and directs the caller to use edit tools instead

**Data model (plans):**
```
workout_sessions   (id, date, day_name, location, phase, duration_min)
session_blocks     (id, session_id, position, block_type, title, duration_min,
                    rest_guidance, rounds, work_duration_sec, rest_duration_sec)
planned_exercises  (id, session_id, block_id, exercise_key, name, exercise_type,
                    targets..., superset_group, tempo, target_rpe, target_load,
                    exposure, canonical_slug, segments_json)
checklist_items    (id, exercise_id, position, item_text)
deleted_plans      (date, deleted_at)  -- tombstones for incremental sync
```

`rounds` / `work_duration_sec` / `rest_duration_sec` on `session_blocks` are
the canonical home for circuit and interval timing — it describes the whole
block, not a single exercise (do all the block's exercises, that's one round,
repeat). They were added by migration (`ALTER TABLE` in `init_database`).

`superset_group` is a free-form text label scoped per block — consecutive
exercises sharing the same label render as a single visual group in the UI
(e.g. antagonist pair, triplet). Plan authors set it via the structured field;
encoding pair info in the exercise `name` (e.g. `"Bench Press (Pair A)"`) is
rejected by the server because the suffix would leak into `canonical_slug`
and break cross-session comparison.

`tempo`, `target_rpe`, and `target_load` are the optional strength-prescription
*modifiers*: all free-form TEXT (`target_rpe` may be a range like `"6-7"`;
`target_load` is free-form, e.g. `"70%"` / `"24kg"` / `"level 5"`), display-only,
and server-authoritative. They ride the existing plan-sync payload —
`assemble_plan` (the one reader for both the sync GET and the MCP read tools)
emits them, so no extra endpoint or client-store change is needed. `tempo` was
added by migration 4; `target_rpe` / `target_load` by migration 5 (guarded
`ALTER TABLE planned_exercises`). They superseded folding cues into
`guidance_note` (tempo's `"Tempo X"` substring; the `load_guide` cue → now
`target_load`); historical notes are left as-is (no backfill).

Progression is tracked through *logs*, not plans, so these prescription fields
are intentionally free-form (not numerically modelled). The mandatory targets
(sets × reps, or duration) render in the always-visible exercise header
(`formatTarget`); these optional modifiers render together in one compact
"prescription line" in the expanded body (`buildPrescription` → RPE · load ·
tempo, omitting absent tokens). Per-set nuance ("last set RPE 9", drop sets)
stays in `guidance_note`.

`exposure` is the optional per-exercise **identity key** naming *which recurring
exposure of a movement* a row is — a HEAVY and a LIGHT exposure of the same lift
in one week. Those deliberately share one `canonical_slug` so history stays
unified, which is exactly why the chains need a dedicated key to tell them
apart: the only prior handle was parsing the session `day_name`, and a mid-plan
rename silently repartitioned it. It is identity, **not semantics** — the server
attaches no meaning to the value (no effort bands, caps, progression rules);
consumers key their own config on (`canonical_slug`, `exposure`), so a new
vocabulary never costs a deploy. `normalize_exposure` (`coach_plans.py`) is the
single normalization authority — trim, collapse internal whitespace, UPPER, and
**reject** past 32 characters rather than truncate (truncation would silently
collapse two distinct keys into one) — shared by `validate_plan`, plan ingest
(`insert_block`), the MCP editors (`add_exercise` / `update_exercise`, where
`None`/`""` clears) and the `get_exercise_history` filter, so `"  heavy "` is
the same key as `"HEAVY"` on every path. Absence is meaningful and cheap: no
exposure = the slug's single/default exposure, nothing warns, and most exercises
never carry one. It does not affect `canonical_slug` derivation. Added by
migration 7 — guarded `ALTER TABLE`s on `planned_exercises`, `exercise_logs`,
and `exercise_logs_archive` (the archive stays lossless).

`segments` is the optional **target-HR timeline** on a `duration` or `interval`
exercise: a flat, ordered list of `{duration_sec, hr_min?, hr_max?, label?,
role?}` describing what the heart rate should be doing, second by second, for the whole
of that cardio session. It is the first structured representation of an HR target
anywhere in the coach data model — before it, targets were prose in
`guidance_note` ("HR 135-148") — and it exists because the Android client draws
the live strap trace against it (`android/specs/cardio-guidance.md`).

The values are **absolute bpm**, always: nothing in this system resolves a
symbolic zone (there is no zone table and no stored HRmax), so the authoring LLM
computes the numbers and may echo the zone's name in `label`. `hr_min` alone is a
floor, `hr_max` alone a ceiling, both a range; at least one must be present, and
`hr_min <= hr_max` when both are. `duration_sec` is required and >= 1. The list
is the whole timeline, explicit and in order — a VO2 session's repeats are
written out — and **nothing is derived** from block `rounds` /
`work_duration_sec`: an exercise without `segments` has no timeline and renders
exactly as it did before the field existed, which is the common case.

`role` (added 2026-08-22) is a segment's optional **purpose** — one of `warmup`,
`work`, `cooldown`, a closed set whose unknown *values* are rejected as loudly as
unknown keys. **Absent means `work`**, which is what keeps every pre-role plan
behaving to the byte. It is semantics rather than display: neither client's
static segments line reads it. What consumes it is the Android guide — the
work-role spans are the ones a finished guided ride averages its heart rate over
when it auto-fills the log, and a timeline with exactly one work segment is the
one shape `+ 5 MIN` may lengthen (that segment, with everything after it shifting
later; a segmentless `duration` ride stays extendable too — it is all work by
absence). The guide-events `timeline_json` snapshot inherits the field for free,
being the same wire shape; a work segment records there as *absence*, since that
is what absence means and it keeps a role-less ride's record identical to the
ones written before roles existed. An explicit `"role": "work"` on the wire is
stored as authored — the value is legal to send, and dropping it as redundant
would make the round trip lossy for an author reading their own plan back.

Storage is `planned_exercises.segments_json` TEXT (migration 8, guarded
`ALTER TABLE`) — the journal's `trackers.schedule_json` precedent: a structure
read and written whole, never queried by row, so a child table would buy nothing.
`normalize_segments` / `validate_exercise_segments` (`coach_plans.py`) are the
single validation authority, applying `IntervalIntent`'s rules (booleans are not
integers, `int()` or reject, floor of 1) to each segment and **rejecting unknown
keys** rather than dropping them — a misspelled `hr_maxx` would otherwise store a
floor-only segment that reads as deliberate. An empty list means "no timeline"
and normalizes to absent, so the wire never carries `"segments": []`. As with
`exposure`, the authority is shared by `validate_plan` (the point every plan
write path inherits), plan ingest (`insert_block`, which `add_block` reaches
without `validate_plan`), and the MCP editors (`add_exercise` /
`update_exercise`, where `None`/`[]` clears; `update_exercise` checks the type
the row *will have*, since the same call may be changing it). `assemble_plan`
emits the parsed list sparsely, and a malformed blob emits nothing rather than
failing the day's sync (the `_load_json_list` precedent).

Both clients render one static mono line from it in the expanded cardio exercise
body — `5:00 125–140 · 3:00 160–175 · 2:00 ≤150`, floor as `≥N`, ceiling as
`≤N`, range with an en dash (`formatSegments` in `coach/utils.js`, its twin in
Android's `CoachNotation`). The Android client additionally uses it as the
timeline for the live guidance overlay; the PWA has no live HR and shows only the
line. Coach golden fixtures are **not** shared between the two stacks
(`android/testdata/golden/coach/` vs `test/`), so both were updated in the same
protocol commit.

**A log row inherits the exposure at its first insert and then freezes it.**
`_store_log` reads it off the planned exercise alongside the canonical slug and
stores it on the exercise-log INSERT; the UPDATE path deliberately omits the
column — an asymmetry with `canonical_slug`, which re-resolves from the plan on
every write. Re-resolving exposure would let a later plan edit (or a cleared
value, or a `day_name` rename) leak into an already-logged row on the user's
next edit of that day, repartitioning history after the fact — precisely the
failure mode `day_name` could never prevent. "Logging time" is therefore the
row's first insert; off-plan/ad-hoc entries have no planned row and stay NULL,
and `_archive_existing_log` copies the column through.
`get_exercise_history(slug, exposure=…)` filters on that **frozen log value**
(`AND el.exposure = ?`), which is the point of freezing it; unfiltered, every
entry emits its own. Emission is asymmetric too: `assemble_plan` emits it
wherever plans appear (sync GET and the MCP read tools alike), but
`assemble_log` only in the **rich** shape (`derive_completion=True`, i.e.
`get_workout_logs`) — the lean sync log shape stays wire-invariant, since the
PWA reads exposure off the plan object it already has. There is **no backfill**:
rows logged before the deploy carry no exposure at all (the data epoch, recorded
in `coach_plan_guide.md`).

In the PWA, `ExerciseItem` renders the value as a small chip
(`.exercise-pill--exposure`, distinct from the name-derived pills) when present
and nothing when absent, and passes it to `findLastPerformance`, which prefers
the most recent **same-exposure** session even over a newer one of a different
exposure (progression chains run per exposure) and falls back to the newest
any-exposure match so a brand-new key — and pre-epoch history, which carries
none — still shows something, with the date hint for context. Matching walks the
historical *plans* in the synced window (which carry the field), not the logs,
which is what lets the lean log wire stay unchanged. The PWA's hint names only the
date; the Android footer also names the **source tier** whenever the fallback served
a session of another tier (`last at HEAVY · Jun 1`) — amended 2026-09-02 after a
first-ever day at one tier showed another tier's session under "last at this tier"; see
`android/specs/coach-ui.md`.

**Ingest & transform pipeline:**

`ingest_training_program` (coach MCP) accepts plans in two shapes and routes them
through `_transform_block_plan`:

- **Raw LLM block format** — blocks contain either `instructions: [...]` text
  (cardio) or `exercises: [...]` whose entries lack a `type`.
  `_transform_block_plan` walks each block and calls
  `_transform_block_to_exercises` to derive types from `block_type`,
  aggregate raw warmup movements into a checklist, and split cardio
  `instructions` into a single exercise with `type: duration` (Zone 2) or
  `type: interval` (when the text mentions VO2/HARD).
- **Transformed format** — exercises already carry a `type`. Blocks in this
  shape pass through verbatim, so re-ingesting an existing plan is a no-op.

`type` — not `id` — is the marker of an already-formed exercise: the per-block
predicate is "every exercise has a `type`" (matching `_needs_transform`), so a
plan mixing raw and transformed blocks only transforms the raw ones. A missing
`id` does **not** by itself force a block through the transform; ids are
backfilled afterwards by `_ensure_exercise_ids`, an idempotent pass that
assigns a deterministic `{block_type}_{block}_{n}` id to any exercise lacking
one. This split keeps the transform lossless for a pre-formed exercise that is
merely missing its id — `_transform_block_to_exercises` copies each input
exercise and only *fills* absent canonical fields, and the warmup branch
preserves a pre-built checklist's `items` instead of rebuilding them from the
exercise name.

For interval/circuit blocks the LLM emits structured timing fields at the
**block** level:

```json
{
  "block_type": "cardio",
  "duration_min": 20,
  "rounds": 4,
  "work_duration_sec": 180,
  "rest_duration_sec": 120,
  "instructions": ["4 x (3 min HARD / 2 min easy)", "HR 160-175"]
}
```

These stay on the block — `_transform_block_to_exercises` does **not** copy
them onto the synthesized cardio exercise. `BlockView` renders a compact
timing badge in the block header (`formatInterval` → `4 × 3:00/2:00`), and an
interval exercise's `formatTarget` falls back to the block's timing when it
doesn't carry its own. (Pre-canonical-block plans that stored timing on the
exercise still render, because `formatTarget` checks the exercise first.)

Likewise, a block's `rest_guidance` text stays on the block — it is **not**
folded into exercise `guidance_note` fields. An exercise's `guidance_note`
carries only exercise-specific cues (`load_guide`, `notes`); `tempo` is a
structured field of its own and is no longer folded into the note.

**Editing plans in place:**

`set_workout_plan` / `ingest_training_program` replace a whole plan (delete +
re-insert, blocked when a workout log exists). For everything short of that,
the coach MCP exposes granular editors that mutate the relational rows
directly and bump `workout_sessions.last_modified` so the next sync picks the
change up:

| Level | Tools |
|-------|-------|
| Plan metadata | `update_plan_metadata` (day_name, location, phase, total_duration_min) |
| Exercise | `update_exercise`, `add_exercise`, `remove_exercise` |
| Block | `update_block`, `add_block`, `remove_block`, `reorder_blocks` |

Block tools address a block by its 0-indexed `position`. `update_block` patches
`block_type` / `title` / `duration_min` / `rest_guidance` and the canonical
timing fields (`rounds` / `work_duration_sec` / `rest_duration_sec`).
`add_block` inserts a block (appending or shifting later blocks down) and runs
any inline `exercises` / `instructions` through the same transform
`set_workout_plan` uses, keeping new exercise keys unique within the session;
the block-write path (`_insert_block`) is shared with `_store_plan_to_db`.
`remove_block` refuses to drop a non-empty block unless `force=true` and
re-packs positions; `reorder_blocks` takes a permutation of `0..N-1` and
rewrites positions in a two-phase update (park in `N..2N-1`, then settle) to
respect `UNIQUE(session_id, position)`. None of the block tools are
log-guarded — like `remove_exercise`, removing an exercise that has a log
entry leaves that entry without a matching plan exercise.

**Data model (logs):**
```
workout_session_logs  (id, session_id, date, pain_discomfort, general_notes)
exercise_logs         (id, session_log_id, exercise_id, exercise_key, user_note, duration_min, avg_hr, max_hr, canonical_slug, exposure)
set_logs              (id, exercise_log_id, set_num, weight, reps, rpe, unit, duration_sec, completed)
checklist_log_items   (id, exercise_log_id, item_text)
deleted_exercise_logs (date, exercise_key, deleted_at)  -- log-entry tombstones (migration 6)
```

**Completion is derived, not stored.** There is no exercise- or session-level `completed`
column. An exercise's completion is computed at read time from its logged data
(`src/modules/coach_completion.py`): the read tools return `attempted` (any data logged),
`completed` (the planned target met — `None` when the target is unknown), and `progress`
(`{done, target}`). Rules by type: strength/circuit/weighted_time → done-sets vs `target_sets`;
checklist → logged items vs planned items; duration/interval → `duration_min` vs
`target_duration_min`. Sessions roll up to "fully completed" when every planned exercise is
completed. There is deliberately no stored exercise-level flag: a manual checkbox decoupled from
data entry reads false on real, fully-logged work; only the per-set `set_logs.completed` "done"
tick exists, as an input to the derivation.

**Off-plan (extra) sessions.** The PWA's rest-day empty state (today only —
the standard `isEditable` rule) offers an **"Add Zone 2 session"** button:
draft duration / avg HR / max HR fields held in component state until Save
(Save requires a duration, since a duration-less cardio entry carries no
uploadable content), which commits the entry to the log store under the
well-known key `extra_zone2` (`EXTRA_SESSION_KEY` in `public/js/coach/utils.js`);
from then on it edits/auto-saves like planned cardio, and Delete tombstones it
(protocol point 6). There is **no explicit flag**: an entry is off-plan when
`exercise_logs.exercise_id` is NULL AND (the day has no plan —
`workout_session_logs.session_id` NULL — OR the key is a well-known ad-hoc key;
`is_off_plan_entry` in `src/modules/coach_logs.py` is the single definition).
The ad-hoc-key arm keeps the label correct when a plan is authored AFTER the
extra synced (the next upload relinks the day's `session_id` — `store_plan`'s
log guard is scoped to *replacing* a plan, so creating the first plan on an
extra-session date is allowed), and keeps orphaned logs of removed planned
exercises from reading as extras. The server maps ad-hoc keys to registry
slugs (`AD_HOC_LOG_SLUGS` in `coach_logs.py`, `extra_zone2` → `zone_2`,
self-healing the registry row) so extras appear in `get_exercise_history`
alongside planned Zone 2 work. Read surfaces mark the signal explicitly:
`assemble_log` (rich/MCP shape only) and `exercise_history` emit
`off_plan: true` per entry, `get_workout_logs` marks the day wrapper
(`session_id` NULL), and `get_workout_summary` reports extras separately as
`extra_sessions` / `extra_session_dates` (dates with ≥1 content-bearing
off-plan entry) while `completed_workouts` counts only plan-linked days
carrying feedback or plan-linked exercise content — so rates can't exceed
100%, an emptied husk row counts nowhere, and an extra-only relinked day is
not a "completed planned workout". The analysis prompt schema hint
(`_COACH_SCHEMA` in `src/modules/analysis_queries.py`) documents the
convention so SQL-writing analyses credit extras as additional volume, never
plan adherence. A rest day whose log carries content earns the calendar's
`completed` dot.

**Data model (log archives — 14-day retention):**
```
workout_session_logs_archive  (id, original_id, date, superseded_at, superseded_by, ...)
exercise_logs_archive         (id, original_id, session_log_id, exercise_key, ...)
set_logs_archive              (id, original_id, exercise_log_id, set_num, weight, reps, ...)
```

**Data model (hooks):**
```
workout_hook_results  (id, session_id, hook_type, fired_at, exit_code)
                      UNIQUE(session_id, hook_type)
workout_hook_data     (id, result_id, key, value)
                      UNIQUE(result_id, key)
```

### Workout Hooks

The Coach module supports configurable pre/post-workout hooks — shell scripts that fire when the user taps Start/End Workout. Hook script paths are resolved via `PRE_WORKOUT_HOOK` / `POST_WORKOUT_HOOK` env vars, falling back to example scripts in `bin/`.

**Execution flow:**

1. Client sends `POST /api/coach/workout/{session_id}/start` (or `/end`)
2. Server upserts a `workout_hook_results` row (exit_code = NULL, indicating pending)
3. Server spawns the hook script via `asyncio.create_subprocess_exec` and returns immediately
4. Client shows the button as green based on the HTTP 200, not script completion
5. When the script finishes: exit code is stored; stdout is parsed as JSON and key/value pairs are stored in `workout_hook_data`
6. Undo deletes the result row (cascade deletes data); retry upserts and re-fires

**API endpoints:**

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/api/coach/workout/{session_id}/start` | Notify server that workout is starting |
| `POST` | `/api/coach/workout/{session_id}/end` | Notify server that workout has ended |
| `DELETE` | `/api/coach/workout/{session_id}/start` | Undo a workout start |
| `DELETE` | `/api/coach/workout/{session_id}/end` | Undo a workout end |
| `GET` | `/api/coach/workout/{session_id}/status` | Get workout status for a session |
| `GET` | `/api/coach/workout/config` | Get available workout actions |

The API is modeled around user actions (start/end workout), not the underlying hook mechanism. The frontend doesn't need to know that hooks exist — it just tells the server the workout is starting or ending, and the server decides what to do.

**Frontend behavior:**

The workout day header becomes collapsible when workout actions are available. Expanding it reveals Start/End Workout buttons. The Start button locks (no undo) once exercise data is entered. When no actions are configured, the header displays normally with no collapsible behavior.

**Exercise entry gating:**

When a Start Workout action is configured, exercises are read-only until the user taps Start at least once. This ensures pre-workout hooks (e.g., Garmin stats snapshot) aren't forgotten. The gate unlocks when any of these conditions is true:

1. The user clicked Start (any outcome — success, failure, or pending counts)
2. Exercise data already exists in the log (crash recovery / returning to a workout in progress)
3. The status fetch failed (offline fallback — never lock the user out)
4. No Start action is configured (no gate, behaves as before)

This means the pre-workout hook won't fire when offline, which is intentional: the hook captures live pre-workout stats that aren't available without server connectivity.

### Force Sync

Both modules support force sync (accessible from the settings menu). Force sync reports per-module counts of uploaded and accepted records.

Both modules' force sync is server-arbitrated — the normal sync flow with a full pull; the client never decides a winner by comparing client-generated timestamps.

Coach's force sync uploads the dirty set through the same per-record base-token contract as normal sync (`selectLogsToUpload`/`withBaseTokens`), adopts the server's reconciled `results`, then downloads the full window (no `last_sync_time`) and applies it to non-dirty dates only. Dirty flags clear only for dates actually sent whose generation counter is unchanged, so an edit made mid-force-sync stays dirty for the next cycle.

Journal's force sync does a full pull (delta with no `since`), then re-uploads all currently dirty records through the same `_baseLastModifiedAt` optimistic-concurrency contract used by normal sync. Generation counters are snapshotted before the upload so concurrent edits during the force sync stay dirty and get picked up by the next cycle.

### Analysis: Offline Cache (No Sync)

The Analysis module has no bidirectional sync protocol — all authoritative state lives on the server. However, the frontend caches data in LocalForage for offline access:

- **Report history list** — cached after each successful `loadHistory()` call. When offline, the History tab shows the cached list.
- **Individual reports** — cached after each successful `loadReport()` call (completed/failed reports only). Cached reports are viewable offline.
- **Submitting new queries** requires server connectivity. If the server is unreachable, a toast notifies the user.
- **Initialization** — if `loadQueries()`/`checkPending()` fail on init (server unreachable), the module opens to History view with cached data rather than showing an error.

**Stale report recovery** has two layers:

- **Startup recovery** — any reports left in `status='running'` or `status='pending'` from a previous server crash are marked `status='failed'`. This runs once at startup, before the server accepts requests, so a non-terminal row is necessarily orphaned (no async task survives a restart) — including the case where the crash landed in the brief `create_report`→`update_report_running` window, leaving a stuck `pending` row.
- **Runtime reaper** — new reports are created via `create_report_if_idle` (`analysis_db.py`), a single `BEGIN IMMEDIATE` transaction that first fails any pending/running report older than the largest registered query timeout plus a grace period, then inserts the new report only if no live one remains (returning `None` → the caller answers 409). The atomicity replaced the racy `has_active_report` + `create_report` two-step (a double-tap could launch two CLI subprocesses); the age-gated reap covers the residual case where a report's terminal write itself failed, which under startup-only recovery wedged the 409 guard until the next restart. The age gate is what makes the sweep safe — a legitimately long-running report is never reaped.

**Flow:**
1. User selects a pre-built query from the UI
2. Server creates a report record (status: pending) and launches Claude Code CLI as an async subprocess
3. Frontend polls `GET /reports/pending` until the report completes
4. Claude Code CLI runs with MCP tool access, generating a markdown report
5. Report is stored in `analysis.db` and displayed in the UI

**Runtime toggle.** Analysis is enabled by default, like every module. A
deployment that prefers Trends (below) for glanceable stats and Assistant for
interactive coaching sessions can switch it off with
`WELLNESS_DISABLED_MODULES=analysis`, which unmounts its routes (API 404s),
drops it from `/api/modules` (no tab), and skips its startup recovery. The
module stays maintained and tested regardless of the toggle.

### Assistant: Multi-Turn Interactive Sessions (Android + Server)

Assistant is the interactive counterpart to Trends and Coach: multi-turn AI
threads for moving/rescheduling workouts, making targeted LLM-guided edits to
workout plans (including mid-workout swaps on already-logged days), getting
post-workout feedback across Coach logs + HR strap captures + Garmin metrics,
and running multi-step workout progression with back-and-forth adjustments
before writing changes to `coach.db` and `llm_dir` markdown plan files.

**Client surface & legacy-safe discovery.** Assistant owns `data/assistant.db`
and mounts at `/api/assistant` with a `MODULES` entry after `trends` (`id:
"assistant"`, `name: "Assistant"`, `icon: "message-square"`, `color:
"#34d399"`, `"pwa": False`). `GET /api/modules` (no query param — called by the
PWA, including any pre-deploy cached service-worker bundle) filters `not
m.get("headless") and m.get("pwa", True)` and keeps returning the 4 PWA tabs,
while `GET /api/modules?client=android` filters only `not m.get("headless")` so
Android receives `journal`, `coach`, `analysis`, `trends`, `assistant`. In
addition, the PWA's `filterSupportedModules` (`public/js/shared/modules-filter.js`,
applied to both live fetch and `localStorage` fallback before `activeModuleId`
selection and background store init) and Android's `COMPILED_FEATURE_DESTINATIONS`
filter against compiled client screens (`android/specs/shell-modules.md`). On
Android, `"assistant"` is compiled into `COMPILED_FEATURE_DESTINATIONS` and
`ShellModulesStore.COMPILED_DEFAULT_MODULE_IDS` (`journal`, `coach`, `analysis`,
`trends`, `assistant`), `:feature:assistant` owns the Logbook UI (`NEW_THREAD`,
`THREAD`, `HISTORY`) and revision-fenced `AssistantViewModel` draft/modal state
on top of app-lived `AssistantStore` (`android/specs/assistant.md`), and
`WellnessApp.kt` collects `AssistantEvents` at the shell level so background
turn notifications fire regardless of the active tab.

**Wire contract:**

- **`snake_case` JSON throughout**, matching Trends and Garmin.
- **Optional keys are omitted, never null.** Response payloads are assembled
  explicitly rather than dumping raw SQLite dicts, so absent optionals (`model`,
  `default_model`, `icon`, `placeholder`, `forked_from_id`,
  `proposal_message_id`, `progress_step`, `error_message`, `completed_at`,
  `response_markdown`, `active`) are omitted on the wire. Required booleans and
  scalars (`turn_timeout_sec`, `models`, `requires_input`, `resumable`,
  `proposal_open`, `action`, `attempt_id`, `attempt_num`,
  `started_at`) are **always emitted**.
- **Empty mutation bodies:** `/stop` requires `{attempt_id}` and `/retry`
  requires `{expected_attempt_id}` (`422` if omitted). `/dismiss-proposal`
  accepts `{proposal_message_id?}` (`{}` or empty body parses as omitted and
  returns `409 stale_proposal`; Android always sends `{proposal_message_id}`).
- **Status markers** in `response_markdown` use the shared `[ok]` / `[watch]` /
  `[act]` wire vocabulary (`src/modules/status_markers.py`, read-time
  normalization shared with Analysis).

**Endpoints (`200` on GET / `/stop` / `/dismiss-proposal` / `DELETE`; `201` on turn admissions):**

| Method | Path | Request → Response |
|--------|------|--------------------|
| `GET` | `/api/assistant/config` | → `{default_provider, turn_timeout_sec, providers: [{id, label, available, default_model?, models[]}]}` |
| `GET` | `/api/assistant/starters` | → `[{id, label, description, icon?, requires_input, placeholder?}]` |
| `GET` | `/api/assistant/active` | → `{active?: {thread_id, message_id, attempt_id, attempt_num, status, action, started_at}}` (`{}` when idle; runs orphan settlement first) |
| `GET` | `/api/assistant/attempts/{attempt_id}` | → `{attempt_id, thread_id, message_id, status}` (`404 attempt_not_found`; reads `attempt_receipts` and live `messages` in one `read_transaction` snapshot) |
| `GET` | `/api/assistant/threads` | → newest-50 by `updated_at DESC, id DESC`: `[{id, title, provider, model?, forked_from_id?, status, resumable, proposal_open, proposal_message_id?, created_at, updated_at}]` |
| `POST` | `/api/assistant/threads` | `{client_request_id?, provider?, model?, starter_id?, sync_note?, message?}` → `201 {thread_id, message_id, attempt_id, attempt_num, started_at, status: "pending"}` |
| `GET` | `/api/assistant/threads/{id}` | → `{id, title, provider, model?, forked_from_id?, status, resumable, proposal_open, proposal_message_id?, created_at, updated_at, messages: [...]}` (runs orphan settlement first; single read snapshot) |
| `POST` | `/api/assistant/threads/{id}/messages` | `{client_request_id?, action?: "message" \| "apply", proposal_message_id?, sync_note?, message?}` → `201 {thread_id, message_id, attempt_id, attempt_num, started_at, status: "pending"}` |
| `POST` | `/api/assistant/threads/{id}/stop` | `{attempt_id}` → `200 {status, attempt_id}` |
| `POST` | `/api/assistant/threads/{id}/retry` | `{client_request_id?, expected_attempt_id, sync_note?}` → `201 {thread_id, message_id, attempt_id, attempt_num, started_at, status: "pending"}` |
| `POST` | `/api/assistant/threads/{id}/fork` | `{client_request_id?, provider, model?, action: "message" \| "apply" \| "recover", proposal_message_id?, expected_attempt_id?, sync_note?, message?}` → `201 {thread_id, message_id, attempt_id, attempt_num, started_at, status: "pending"}` |
| `POST` | `/api/assistant/threads/{id}/dismiss-proposal` | `{proposal_message_id?}` → `200 {proposal_open: false}` |
| `DELETE` | `/api/assistant/threads/{id}` | → `200 {deleted: true}` (`409` while a turn in the thread is `pending`/`running`) |

**Message & thread invariants:**
- Ordinals are `0`-indexed per thread: Turn 1 creates user `ordinal = 0`
  (`status = "completed"`, `attempt_id = ""`, `attempt_num = 1`, `started_at =
  created_at`) and assistant `ordinal = 1` (`display_text = ""`, `status =
  "pending"`, `attempt_id = <uuid>`, `attempt_num = 1`, `started_at =
  created_at`); Turn `k` creates user `2k-2` and assistant `2k-1`.
- Each item in `messages[]` carries `{id, ordinal, role, action, display_text,
  attempt_id, attempt_num, status, created_at, started_at}` plus
  optional `response_markdown`, `progress_step`, `error_message`, `completed_at`.
  (`prompt_sent`, `consumed_proposal_id`, `proposal_snapshot_text`, `runner_pgid`,
  `runner_birth_id`, `runner_boot_id`, and `cli_metadata` stay server-internal.)
- `threads.provider_session_id` is written **only** when Turn 1 settles as
  `completed` (and never rotated on later turns; a resumed turn only echoes the
  same ID). Thread `status` equals its latest assistant message's `status`
  (`"pending" | "running" | "completed" | "failed" | "cancelled"`); thread
  `resumable` is `true` iff `provider_session_id` is non-null.
- Thread `proposal_open` is `open_proposal_message_id is not None` (emitting
  `proposal_message_id` when `true`). Every turn admission, completion, and orphan settlement
  updates `threads.updated_at` so retried older threads rise to position 0 of
  `GET /threads`.

**Structured error envelopes & precedence:**
1. **Stateless syntactic checks run FIRST, followed by speculative prompt preparation (errors deferred until dedup misses) and `request_dedup` lookup as the FIRST SQL statement inside `BEGIN IMMEDIATE`:**
   - Stateless checks validate JSON types, UUID syntax on `client_request_id`, NUL-byte absence on all request string fields, and raw field length ceilings (`message <= 16,000` chars, `sync_note <= 1,000` chars).
   - Speculative prompt preparation reads current DB/config state outside the write lock to build `(composed_prompt, deferred_error)` — **capturing** any domain/composition failure (`404 thread_not_found`, `404 starter_not_found`, `409 stale_proposal`, `409 attempt_mismatch`, `409 invalid_retry_state`, `409 unresumable_thread`, `422 validation_error` on `> 96 KiB` composed UTF-8 prompt or unavailable `provider`/`model`) in `deferred_error` instead of raising before `request_dedup`.
   - Inside `BEGIN IMMEDIATE`, statement 1 queries non-expired `request_dedup` by `client_request_id`: a matching `(method_path, payload_hash)` replays the immutable stored `201` `receipt_json` verbatim — **even if** `deferred_error` was set because the proposal was already consumed, a retry succeeded, or the source/target thread was later deleted — and two concurrent identical requests serialize cleanly on `BEGIN IMMEDIATE` so the second hits the first's committed `request_dedup` row; a mismatched `(method_path, payload_hash)` raises `409 request_id_conflict`.
2. **Input, existence, & full-prompt validation (`404` / `422`) runs SECOND (on `request_dedup` miss inside `BEGIN IMMEDIATE`):** if `deferred_error` is set, the transaction rolls back and raises it; otherwise mutable DB inputs used to compose the prompt (`open_proposal_message_id`, `expected_attempt_id`, `resumable`, transcript tail) are re-verified inside `BEGIN IMMEDIATE` (recomputing and re-checking the `96 KiB` UTF-8 ceiling if concurrent state changed before lock acquisition, rolling back with `404`/`422`/`409` on failure).
3. **Domain state & single-flight (`409`) runs THIRD** inside `BEGIN IMMEDIATE`.

Every domain `404`/`409`/`422` returns `{"detail": "<human message>",
"error_code": "<code>", ...}` at the JSON root (distinguishing a domain `404`
from FastAPI's bare `{"detail": "Not Found"}` when
`WELLNESS_DISABLED_MODULES=assistant` unmounts the router):
- `404`: `thread_not_found`, `starter_not_found`, `attempt_not_found`.
- `409`:
  - `busy`: `{"detail": "A turn is already in progress.", "error_code": "busy", "active_thread_id": <int>, "active_attempt_id": "<uuid>"}`.
  - `stale_proposal`: `proposal_message_id` missing or unequal to
    `threads.open_proposal_message_id` on `apply` (`/messages` or `/fork`) or
    `/dismiss-proposal`.
  - `unresumable_thread`: `/messages` called on a thread with `resumable ==
    false`.
  - `invalid_retry_state`: `/retry` (or `/fork` with `action == "recover"`)
    called when the thread's latest assistant message is not in
    `('failed', 'cancelled')`.
  - `attempt_mismatch`:
    - on `/retry` or `/fork(action="recover")`: `expected_attempt_id` does not
      equal the thread's latest assistant message's `attempt_id` (prevents a
      stale device from retrying a newer failed `Apply` turn it never displayed);
    - on `/stop`: `attempt_id` is neither the active/DB attempt on `thread_id`
      nor a retained `attempt_receipts` entry with `receipt.thread_id ==
      thread_id`. (Lookup order on `/stop`: check `attempt_receipts` first — if
      found with `receipt.thread_id == id`, return idempotent `200` even if the
      thread was later deleted; if `receipt.thread_id != id`, return `409
      attempt_mismatch`; if absent from `attempt_receipts`, check `threads` →
      `404 thread_not_found` if no thread `id` exists, else check live/DB
      message on `id` → `409 attempt_mismatch` if `attempt_id` differs,
      including expired >7d receipts.)
  - `stop_in_progress`: `/stop` could not complete or confirm terminal
    settlement within its strict `3.5s` budget (whether waiting on an initial
    read or `coordinator.lock` — in which case cancellation may not have been
    recorded yet — or waiting on process-group shutdown, pipe cleanup, `agy`
    `*.md` sync-back, or the final
    `BEGIN IMMEDIATE` receipt commit). The **single-flight slot** stays
    occupied through `VERIFIED_GONE`, pipe cleanup and `agy` sync-back, and
    `done_event` stays unset until that final receipt commit completes; clients
    keep polling and allow retrying `Stop`.
  - `request_id_conflict`: `client_request_id` reused with a different
    `method_path` or `payload_hash`.
  - `thread_active`: `DELETE /threads/{id}` while a message in the thread is
    `pending` or `running`.
- `422` (`validation_error`, plus FastAPI's standard schema `422` array for
  malformed types, e.g. missing `attempt_id` on `/stop` or missing
  `expected_attempt_id` on `/retry`).

**Data model (`assistant.db` after migration 2, which drops the `coach_mutated` column that migration 1 created on `threads`, `messages` and `attempt_receipts` — `messages.started_at` persisted and updated on `/retry`):**
```sql
threads  (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL,
          provider TEXT NOT NULL, model TEXT, provider_session_id TEXT,
          starter_id TEXT, forked_from_id INTEGER,
          open_proposal_message_id INTEGER,
          created_at TEXT NOT NULL, updated_at TEXT NOT NULL)
messages (id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id INTEGER NOT NULL,
          ordinal INTEGER NOT NULL, role TEXT NOT NULL, action TEXT NOT NULL,
          consumed_proposal_id INTEGER, proposal_snapshot_text TEXT,
          display_text TEXT NOT NULL, intent_body TEXT, prior_pairs_json TEXT,
          prompt_sent TEXT, response_markdown TEXT, attempt_id TEXT NOT NULL,
          attempt_num INTEGER NOT NULL, status TEXT NOT NULL,
          progress_step TEXT, runner_pgid INTEGER, runner_birth_id TEXT,
          runner_boot_id TEXT,
          error_message TEXT, cli_metadata TEXT,
          created_at TEXT NOT NULL,
          started_at TEXT NOT NULL,   -- minted on admission & overwritten on /retry
          completed_at TEXT,
          UNIQUE(thread_id, ordinal),
          FOREIGN KEY(thread_id) REFERENCES threads(id) ON DELETE CASCADE)
attempt_receipts (attempt_id TEXT PRIMARY KEY, thread_id INTEGER NOT NULL,
                  message_id INTEGER NOT NULL, status TEXT NOT NULL,
                  completed_at TEXT NOT NULL)
request_dedup (client_request_id TEXT PRIMARY KEY, method_path TEXT NOT NULL,
               payload_hash TEXT NOT NULL, receipt_json TEXT NOT NULL,
               created_at TEXT NOT NULL)
```

Greenfield database initialized via `DbAccessor(db_path, foreign_keys=True)` +
`enable_wal` + `MIGRATIONS`, with all SQLite calls executed off the event loop
via `asyncio.to_thread`. Both `threads.id` and `messages.id` use `AUTOINCREMENT`
so deleted IDs are never reused. Neither `attempt_receipts` nor `request_dedup`
carries a cascading FK to `threads`: `DELETE /threads/{id}` verifies existence
and non-active status and deletes the thread inside one `BEGIN IMMEDIATE`
transaction while retaining `request_dedup` (pruned after 24h) and
`attempt_receipts` (pruned after 7d). `GET /threads/{id}` and
`GET /attempts/{attempt_id}` each read inside one `read_transaction` snapshot.

**Single-flight, serialized `AttemptCoordinator`, crash-surviving `pgid`, and `/stop`:**

1. **App lifespan & DB path wiring (`src/server.py`):** `create_app` passes the
   exact resolved module DB paths (`coach_db_path`, `journal_db_path`,
   `hr_db_path` from `resolved_db_paths` / `get_module_db_path`) and a
   `register_shutdown` hook into `assistant.create_router(db_path, ...)`
   (defaulting to `get_module_db_path(...)` in standalone router tests; at most
   one live router supervises a given `assistant.db` path). `server.py`'s
   `lifespan` awaits all registered shutdown hooks on exit, calling
   `AttemptCoordinator.shutdown()` — which uses the exact `released`-aware
   teardown path below (closing `gate_w` and reaping `proc` with **zero** group
   signals if `!released`, or running unreaped-`proc` `SIGTERM` → `SIGKILL` →
   `proc.wait()` if `released`).
2. **Pre-exec subreaper gate (`src/modules/assistant_gate.py`), race-free
   signalling, `GroupState`, and fenced orphan settlement
   (`settle_orphan_turn(..., terminal_status)`):**
   - **Pipe & control-socket ownership (`gate_r`/`gate_w`, `status_r`/`status_w`,
     `<data_dir>/assistant_gates/<attempt_id>.sock`):**
     `run_attempt` opens two non-inheritable pipes — release pipe `(gate_r,
     gate_w)` (`server` owns write-end `gate_w`; `assistant_gate` owns read-end
     `gate_r`) and leader-status pipe `(status_r, status_w)` (`server` owns
     read-end `status_r`; `assistant_gate` exclusively owns write-end `status_w`)
     — and spawns `sys.executable -I <resolved_assistant_gate_py> <gate_r>
     <status_w> <sock_path> <cli_bin> <cli_argv...>` via an un-cancelled
     executor future (`inflight_spawn_future`) calling `subprocess.Popen`
     (`start_new_session=True`, `pass_fds=(gate_r, status_w)`, `close_fds=True`
     — `-I` runs `assistant_gate` in CPython isolated mode ignoring all
     `PYTHON*` env vars, `cwd`, and user site-packages while carrying any
     intended CLI `PYTHONPATH` separately in `WELLNESS_GATE_CLEAN_PYTHONPATH`,
     and `Popen` avoids `asyncio.create_subprocess_exec` so
     `asyncio`'s child watcher never auto-reaps `proc.pid` before `run_attempt`
     finishes signalling!). `finally:` joins `inflight_spawn_future` before
     closing pipe fds; if `Popen` raises, all four pipe fds close cleanly, and
     immediately after `Popen` returns `proc`, the server detaches a raw
     non-blocking `O_NONBLOCK` stdin descriptor (closing `proc.stdin`'s empty
     `BufferedWriter` immediately so teardown never blocks on a buffered
     `stdin.close()`) and **closes its parent copies of child-side `gate_r` and
     `status_w`** so `status_r` hits EOF immediately if `assistant_gate` exits
     early.
   - **Gate initialization & pre-release cancellation (`released: bool = False`,
     zero group signals before release):** `assistant_gate` (`pid == pgid`) sets
     `prctl(PR_SET_CHILD_SUBREAPER, 1)` on Linux, ignores `SIGPIPE` (and catches
     `BrokenPipeError` on every `status_w` write so a server crash closing
     `status_r` never aborts `assistant_gate` while descendants remain!),
     installs a `SIGTERM` handler that keeps `assistant_gate` alive while
     forwarding `SIGTERM` to its children, binds
     `<data_dir>/assistant_gates/<attempt_id>.sock` (`0600`), writes
     `{"event": "gate_ready", "pgid": pid, "birth_id": starttime}\n` to
     `status_w` (flushing without closing `status_w`), and blocks on
     `os.read(gate_r, 1)` (closing `gate_r` immediately after read). While
     `assistant_gate` is paused (`released == False`):
     1. The server reads `gate_ready` on `status_r` (independently verifying
        `pgid == proc.pid` and `/proc/<proc.pid>/stat` `starttime == birth_id`
        before trusting them) and dispatches off-loop preflight via a strong
        executor-backed future (`inflight_preflight_future =
        loop.run_in_executor(None, preflight_fn)` with a cooperative
        `abort_preflight: threading.Event` — **never** calling `.cancel()` on
        `inflight_preflight_future` itself, and awaiting it in the initial race
        only through `shield_waiter = asyncio.ensure_future(asyncio.shield(inflight_preflight_future))`
        raced against `cancel_waiter = asyncio.create_task(state.cancel_event.wait())`,
        cancelling **only** `shield_waiter` and `cancel_waiter` on exit!):
        commits `(runner_pgid, runner_birth_id, runner_boot_id)` onto `messages`
        (`BEGIN IMMEDIATE`) on **every** turn and, unless `abort_preflight`
        is already set, prepares provider isolation artifacts.
     2. Starts the `status_r` CLI-exit reader task **alongside** the `stdout`
        and `stderr` stream reader tasks.
     3. Under the `AttemptCoordinator` lock, publishes `(proc, pgid)` onto
        `AttemptState` and rechecks `state.cancel_requested`:
        - **If `True` (pre-release cancel):** leaves `released = False` and
          enters `finally:` (which closes `gate_w` without writing `b"1"` and
          reaps `proc.wait()` with **zero** `os.killpg` calls!).
        - **If `False`:** writes `b"1"` to `gate_w`, sets `released = True`,
          and closes `gate_w`.
     Upon reading `b"1"`, `assistant_gate` spawns the CLI in the **same process
     group** (`subprocess.Popen(..., close_fds=True)` so neither the CLI nor any
     descendant ever inherits `status_w` or `<attempt_id>.sock`'s listener fd!).
     When the direct CLI child exits, `assistant_gate` best-effort writes
     `{"event": "cli_exit", "cli_returncode": rc}\n` to `status_w` (ignoring
     `BrokenPipeError`) and closes `status_w`, and continues servicing
     `<attempt_id>.sock` as `pid == pgid` until `waitpid(-1)` returns `ECHILD`
     (all descendants reaped) before unlinking `<attempt_id>.sock` and exiting
     last.
   - **Race-free signalling & `GroupState` (`VERIFIED_GONE` vs `LIVE_OR_AMBIGUOUS`):**
     - **Live `run_attempt` signalling when `released == True` (anchored by
       unreaped `subprocess.Popen` `proc`):** because `proc` (`pid == pgid`) is
       the server's own **unreaped** direct child, Linux kernel semantics
       guarantee `pgid` **cannot be recycled** to any other process or group
       until the server calls `proc.wait()` — even if `assistant_gate` has
       exited into zombie (`Z`) state! Furthermore, `assistant_gate` catches
       `SIGTERM` so `SIGTERM` never kills the gate before descendants exit
       (forwarding `SIGTERM` and escalating `pidfd_send_signal(..., SIGKILL)`
       across all `pgrp == pgid or ppid == pgid` descendants after `1.0s`).
       Therefore, **iff `released == True`**, `run_attempt` sends
       `os.killpg(pgid, SIGTERM)` and keeps `assistant_gate` alive (never
       sending `SIGKILL` to a live subreaper!) while observing `proc`
       non-reapingly via `/proc/<proc.pid>/stat` (`state == 'Z'`, never calling
       `proc.poll()` which would reap `proc.pid` early!) until `assistant_gate`
       finishes its `pidfd` `SIGTERM -> 1.0s SIGKILL` descendant drain, writes
       the authenticated `<data_dir>/assistant_gates/<attempt_id>.drained`
       receipt (`{pgid, birth_id, boot_id}`), and exits into zombie (`Z`) state;
       only once `proc` is `Z` (still unreaped so `pgid` stays pinned!) does
       `run_attempt` sweep `os.killpg(pgid, SIGKILL)`, await
       `asyncio.to_thread(proc.wait)`, unlink `<attempt_id>.sock`
       (`missing_ok=True`), and require **both** `GroupState == VERIFIED_GONE`
       and verified `<attempt_id>.drained` before releasing the single-flight
       slot. (When `released == False` — e.g.
       preflight failure, pre-release `/stop`, or pre-release server shutdown —
       closing `gate_w` and awaiting `asyncio.to_thread(proc.wait)` suffices:
       `run_attempt` unlinks `<attempt_id>.sock` (`missing_ok=True`) and makes
       **zero** `os.killpg` calls, **including zero signal-`0` probes**!)
     - **Post-crash orphan / ownerless termination (zero external numeric
       `killpg`; `pidfd`-anchored member signalling so gate stays alive to reap
       & reply):** after a server restart (`proc` is no longer our child),
       orphan recovery **never** sends `SIGTERM`/`SIGKILL` by numeric
       `runner_pgid`! Instead, if `<attempt_id>.sock` exists on matching
       `boot_id`, it connects, verifies `SO_PEERCRED` (`peer_pid == runner_pgid`
       and `/proc/<peer_pid>/stat` `starttime == runner_birth_id`), and writes
       `"SHUTDOWN\n"`. Inside `assistant_gate` (whose own running `pid == pgid`
       pins the group!), every per-member signal (`SIGTERM` first, then
       `SIGKILL` after `1.0s`) uses **`pidfd`-anchored signalling** (`os.pidfd_open`
       + post-open revalidation + `signal.pidfd_send_signal`, **never** raw
       `os.kill(pid, sig)`!): for each candidate `member_pid != pgid` discovered
       in `/proc/[0-9]*/stat`, the gate opens `pidfd = os.pidfd_open(member_pid,
       0)`, re-reads `/proc/<member_pid>/stat` **after** `pidfd_open` to confirm
       `(pgrp == pgid or ppid == pgid) and starttime >= gate_birth_id` (proving
       `pidfd` points to an actual group/subreaper member and not a recycled
       PID!), and calls `signal.pidfd_send_signal(pidfd, sig)` (ignoring
       `ProcessLookupError`), repeating until `waitpid(-1)` returns `ECHILD` and
       no non-self member with `pgrp == pgid` or `ppid == pgid` remains — **only
       then** writing `<attempt_id>.drained`, unlinking `<attempt_id>.sock`,
       writing `"GONE\n"` on the socket (abnormal exception cleanup never emits
       `"GONE\n"` or `<attempt_id>.drained`!), and exiting `0`. Same-boot orphan
       settlement (including startup recovery) requires both
       `GroupState == VERIFIED_GONE` and verified `<attempt_id>.drained` whenever
       `(runner_pgid, runner_birth_id)` were recorded.
     - **Read-only `GroupState` evaluation (shared by teardown and orphan
       checks):**
       - `VERIFIED_GONE`: `runner_pgid IS NULL`, **or** `runner_boot_id !=
         current_boot_id`, **or** `os.killpg(runner_pgid, 0)` raises `ESRCH`,
         **or** `/proc/<runner_pgid>/stat` is readable on `current_boot_id`
         with `starttime != runner_birth_id` (proving our entire group exited
         and `<runner_pgid>` was reused by an unrelated group).
       - `LIVE_OR_AMBIGUOUS` (any other state — `os.killpg(runner_pgid, 0)`
         returns `0` or raises `EPERM` without positive reuse proof): **never
         send external numeric `killpg`**; fail closed by leaving the message
         row `running` and keeping the single-flight slot occupied until `GroupState ==
         VERIFIED_GONE`.
   - **Coordinator-locked orphan settlement (with in-lock attempt & live-owner
     recheck):** once `GroupState == VERIFIED_GONE`, `settle_orphan_turn`
     acquires the `AttemptCoordinator` lock and — **inside that single lock
     critical section and `BEGIN IMMEDIATE` transaction** — **re-verifies**:
     (a) `AttemptCoordinator` has no live owner for `expected_attempt_id`, and
     (b) `messages` row `id == message_id` still carries
     `attempt_id == expected_attempt_id` and `status IN ('pending', 'running')`
     (if another handler already settled `expected_attempt_id` — even if
     `/retry` subsequently reused `message_id` for a newer attempt `B` or a
     newer attempt already owns the active slot — `settle_orphan_turn` is a
     no-op that never touches `active_attempt`, populates
     `settled_receipt_box[0]` from the winning
     `attempt_receipts[expected_attempt_id]` row, removes
     `orphan_tasks[expected_attempt_id]` iff it still points to this task, and
     **then** calls `orphan_done_event.set()`!). When still unsettled, it
     unlinks `<attempt_id>.sock` (`missing_ok=True`), commits `terminal_status` (`'failed'` for
     startup and overdue GET/POST reapers; `'cancelled'` for ownerless `/stop`:
     sets `messages.status = terminal_status`, `error_message` when `'failed'`,
     `progress_step = NULL`, `completed_at = now`, inserts
     `attempt_receipts`, updates
     `threads.updated_at = now`, and preserves `threads.open_proposal_message_id`
     when `action == 'message'` else `NULL`), **populates
     `settled_receipt_box[0]` with that committed receipt**, **removes
     `orphan_tasks[expected_attempt_id]` iff it still points to this task**,
     and **then** calls `orphan_done_event.set()`.
3. **Serialized, cancellation-shielded admission, spawn, cleanup, and `/stop` (`AttemptCoordinator`):**
   - **No pre-registration or request-cancellation gap:** every launch endpoint
     (`/threads`, `/messages`, `/retry`, `/fork`) executes its coordinator-locked
     admission through a coordinator-retained task (`admit_task`, held in a
     strong task set and awaited by the HTTP handler via
     `await asyncio.shield(admit_task)` so a client disconnect mid-SQLite-write
     never cancels `admit_task`!). Inside `admit_task`, `AttemptCoordinator`'s
     `asyncio.Lock` is held **across** the off-loop `BEGIN IMMEDIATE` DB commit
     (`request_dedup` + `messages` insert/reset via `asyncio.to_thread`),
     synchronous `AttemptState` registration in memory, and `spawn(run_attempt)`
     before releasing `coordinator.lock`. `/stop` and orphan checks acquire the
     **same** coordinator lock, so neither an observer nor a `request_dedup`
     replay can **ever** see a committed `pending` DB row or `201` receipt
     without its registered `AttemptState` and spawned runner!
   - **Enforced live-turn timeout (`turn_timeout_sec`), pipe-independent
     leader-exit observation, & single `released`-branched teardown:**
     1. **Monotonic `asyncio.timeout(config.turn_timeout_sec)` enforcement
        (default `360s`):** `run_attempt` wraps pre-release gate setup
        (`gate_ready` read + preflight isolation prep, raced with
        `state.cancel_event.wait()`) **and** the entire CLI streaming phase
        (main `stdout.readline()` / `status_r` loop, the post-terminal-frame
        `2s` `status_r` wait, and the post-early-exit `250ms` `stdout.readline()`
        drain — up to latching `cli_succeeded`) inside **one**
        `asyncio.timeout(config.turn_timeout_sec)` monotonic deadline! If
        `TimeoutError` fires before `cli_succeeded` is latched, `run_attempt`
        sets `abort_preflight.set()`, sets outcome to `'cancelled'` if
        `state.cancel_requested` was already set or `'failed'` with
        `error_message = f"Assistant turn timed out after {turn_timeout_sec}s"`
        otherwise, and enters the **exact same `finally:` teardown** below
        (which runs *outside* the expired `asyncio.timeout` scope: in the
        nominal case `SIGTERM` → `SIGKILL` settles within `~1.5s`, while if
        process reap stalls or `GroupState` remains `LIVE_OR_AMBIGUOUS`, server
        settlement remains conditional on teardown completing (`VERIFIED_GONE`)
        and Android's `turnTimeoutSec + 15s` stalled-poll ceiling is the point
        at which `RECHECK` + `STOP` become available!). Likewise, our read-only
        overdue check on `GET /active`, `GET /threads/{id}`, and new admissions
        triggers `settle_orphan_turn(..., terminal_status='failed')` only when
        `AttemptCoordinator` has **no** live `run_attempt` owner and
        `started_at` exceeds `turn_timeout_sec + 15s` with `GroupState ==
        VERIFIED_GONE`.
     2. Once `released == True` (`cli_succeeded: bool = False`), `state.cancel_event.wait()`
        is raced against **every** streaming wait — the main `stdout.readline()`
        / `status_r` loop, the post-terminal-frame `2s` `status_r` wait, **and**
        the post-early-exit `250ms` `stdout.readline()` drain! `cli_succeeded =
        True` is latched at the single instant when **both** a valid successful
        terminal NDJSON result frame **and** `cli_returncode == 0` from
        `status_r` have been observed while `not state.cancel_event.is_set()`.
        If `state.cancel_event` fires at any point *before* `cli_succeeded` is
        latched (including during preflight, the `2s` `status_r` wait, or the
        `250ms` `stdout` drain!), `run_attempt` sets `abort_preflight.set()` and
        immediately aborts the wait into `finally:` (marking the turn `cancelled`
        and skipping `agy` sync-back); once `cli_succeeded == True` is latched, a
        subsequent `cancel_event` leaves outcome and post-success sync-back
        intact.
     3. In `finally:` (all blocking OS/filesystem/SQLite operations — including
        `proc.wait()`, `/proc` scans, `agy` `*.md` sync-back, and
        `assistant.db` queries — run **off the event loop via
        `asyncio.to_thread`** so `/stop`'s `3.5s` deadline always fires
        promptly):
        - **First (join any in-flight preflight worker via un-cancelled
          `inflight_preflight_future` before touching `gate_w` or the
          slot):** sets `abort_preflight.set()` and
          — if `inflight_preflight_future` was started — awaits
          `asyncio.shield(inflight_preflight_future)` (catching and recording any
          worker exception; because `inflight_preflight_future` itself is
          **never** cancelled in the initial timeout/stop race, this await is
          guaranteed to block non-blockingly until the `ThreadPoolExecutor`
          worker function returns!) while `released == False` and `AttemptState`
          still holds the single-flight slot! Thus even a worker paused *after*
          its `abort_preflight` check finishes completely before `finally:`
          releases the slot to a subsequent turn!
        - **If `released == False`:** closes `gate_w` (if open), awaits
          `asyncio.to_thread(proc.wait)` (if `proc` was spawned), and unlinks
          `<attempt_id>.sock` (`missing_ok=True`) — **making zero `os.killpg`
          calls, including zero signal-`0` `GroupState` probes** (closing the
          unreleased gate and reaping `proc` suffices completely!).
        - **If `released == True`:** runs the unreaped-`proc`-anchored
          `SIGTERM` → `SIGKILL` → `await asyncio.to_thread(proc.wait)` sequence
          above and polls until `GroupState == VERIFIED_GONE` (failing closed
          and retaining the single-flight slot while
          `GroupState != VERIFIED_GONE`!).
     4. **Next**, cancels/awaits `stdout`, `stderr`, `stdin`, and `status_r`
        tasks under a bounded `1s` timeout (closing `status_r` and pipe
        transports).
     5. **Next**, on `agy` `action == "apply"` **iff `cli_succeeded == True`**,
        runs the directory-fd-confined two-phase `*.md` sync-back via
        `asyncio.to_thread` below (any sync-back conflict or `OSError` flips
        attempt outcome to `status = 'failed'` with `error_message` before the
        next step, **without** skipping receipt settlement!).
     6. **Finally**, runs a supervised, fenced finalization loop that acquires
        the `AttemptCoordinator` lock and — **inside one lock critical section**
        — commits the single atomic `BEGIN IMMEDIATE` settlement
        (`messages`, `attempt_receipts`, `threads` via `asyncio.to_thread`),
        unlinks `<attempt_id>.drained`, **populates `state.settled_receipt_box[0]`
        with that committed receipt**, clears the active slot, and **then**
        calls `state.done_event.set()` (releasing `coordinator.lock` across
        retry backoffs on transient `OSError` / `sqlite3.OperationalError` while
        retaining `active_attempt` and the computed terminal outcome so
        completed turn results are never discarded).
     - **Strict `3.5s` `/stop` budget, lock release before waiting, & zero
       post-deadline I/O:** `/stop` runs its entire body inside **one**
       `asyncio.timeout(3.5)` monotonic budget:
       1. *Pre-lock WAL `read_transaction` fast path (non-blocking on
          `coordinator.lock` / `BEGIN IMMEDIATE` writers):* checks
          `attempt_receipts` first (`200` if found with `receipt.thread_id ==
          id`; `409 attempt_mismatch` if `receipt.thread_id != id`), then checks
          `threads`/`messages` (`404 thread_not_found` if thread `id` is absent;
          `409 attempt_mismatch` if latest assistant `attempt_id !=
          req.attempt_id`; `200` if already terminal).
       2. *Brief coordinator lock section (revalidation + wakeup, **released
          before awaiting**!):* acquires `async with coordinator.lock:`,
          re-checks `attempt_receipts` / DB state in case settlement completed
          since Step 1 (`200` if now settled for `id`; `409 attempt_mismatch` if
          another attempt replaced it), and then:
          - **If live `AttemptState` owns `req.attempt_id`:** sets
            `state.cancel_requested = True` **and `state.cancel_event.set()`**
            (waking a released runner immediately into `finally:`!), captures
            `(state.done_event, state.settled_receipt_box)`, and **exits
            `async with coordinator.lock:`** so `run_attempt`'s `finally:` can
            acquire `coordinator.lock` to commit settlement and set `done_event`!
          - **If ownerless orphan owns `req.attempt_id`:** registers or reuses a
            per-attempt single-flight shielded task (`orphan_tasks[req.attempt_id]
            = asyncio.shield(...)`) running the `<attempt_id>.sock` shutdown +
            lock-owning `settle_orphan_turn(..., terminal_status='cancelled')`,
            captures its `(orphan_done_event, settled_receipt_box)`, and **exits
            `async with coordinator.lock:`** before awaiting!
       3. *Wait outside lock (still inside the same `3.5s` budget):* awaits
          `done_event.wait()` (or `orphan_done_event.wait()`); if it resolves
          with a committed receipt (`settled_receipt_box` non-null), returns
          `200` directly from memory (`409 stop_in_progress` if an orphan check
          observed `GroupState != VERIFIED_GONE` without settling).
       4. *Timeout at `3.5s`:* if `TimeoutError` fires anywhere in Steps 1–3
          (any started shielded orphan settlement continues to commit in the
          background!), `/stop` **immediately returns `409 stop_in_progress`
          with zero post-deadline DB lookups**.

**Mechanical read-only boundary & single vetted MCP registry (`action == "message"` vs `"apply"`):**

Every non-`Apply` execution (Turn 1 and resumed Turn 2+ alike, including any
delegated subagents, skills, hooks, or MCP startup/tool calls) enforces
read-only access to `llm_dir` and refuses every write tool of its own
`coach-localdb` server (the flag's scope is stated below; verified in synthetic fresh +
resumed integration tests across all three providers, including delegated calls,
ambient-discovery mutation between validation and launch, and startup
side-effect blocking):
1. **Single vetted MCP registry (`VETTED_MCP_SERVERS`):**
   - Built deterministically from the three in-repo wellness stdio MCP servers
     (`coach-localdb`, `journal-localdb`, `hr-localdb` using
     `os.path.abspath(sys.executable)` — preserving virtualenv `bin/python`
     symlinks so `pyvenv.cfg` and `fastmcp` stay active — `-m <pkg>`,
     `cwd = <wellness_root>/mcp_servers`,
     and resolved `COACH_DB_PATH` / `JOURNAL_DB_PATH` / `HR_DB_PATH`) merged
     with operator-vetted stdio entries in `assistant.json`'s
     `external_mcp_servers` map (e.g. `garmy-localdb`, whose idempotent Garmin
     sync pull into Garmin's external DB is explicitly permitted during
     `workout_feedback` and never touches `coach.db`, `journal.db`, `hr.db`, or
     `llm_dir`; `journal-localdb` and `hr-localdb` open SQLite with `?mode=ro`).
   - `coach-localdb` (`mcp_servers/coach_mcp`): on `action == "message"` its
     registry entry carries `COACH_MCP_READ_ONLY=1` in `env`
     (`build_vetted_mcp_servers(coach_read_only=True)`); `action == "apply"`
     omits the variable. `coach_mcp` reads it once at startup into
     `MCPConfig.read_only`, and `DatabaseManager.get_connection(read_only=False)`
     then raises `PermissionError`, so every write tool of that turn's own
     `coach_mcp` process fails while reads keep working. The flag binds only
     the process launched with it: a `coach_mcp` started by another MCP client,
     and the Coach module's own sync API, are unaffected. There is no guard file,
     and the flag leaves nothing of its own to clean up after a crash (orphan
     sockets and drained receipts are settled as before). `plan_provider_launch` drops
     any `COACH_MCP_READ_ONLY` inherited from the server's own environment, so
     only the registry entry decides.
   - **Every provider's MCP launch configuration and MCP tool allowlist are
     generated programmatically by Assistant from `VETTED_MCP_SERVERS`, with
     ambient user/workspace MCP & hook discovery excluded.**
2. **Effective capability & isolation enforcement per CLI provider (fresh & resumed turns):**
   - **`agy` (isolated `HOME = <data_dir>/agy_home` + isolated `cwd = <data_dir>/agy_workspace`, empirically verified):**
     - *Assistant-controlled discovery environment (zero ambient discovery):*
       before releasing `gate_w`, Assistant prepares two `0700` server-owned
       directories so concurrent mutations or symlinks in `~/.gemini/` or
       `llm_dir` cannot alter what `agy` discovers or starts:
       1. `<data_dir>/agy_home`: writes `<agy_home>/.gemini/config/mcp_config.json`
          atomically from `VETTED_MCP_SERVERS`, writes empty
          `<agy_home>/.gemini/config/hooks.json` (`{}`), ensures an empty
          `<agy_home>/.gemini/config/plugins/` directory, writes empty
          `<agy_home>/.gemini/antigravity-cli/settings.json` (`{}`), copies
          `antigravity-oauth-token` and `installation_id` (`0600`, `O_NOFOLLOW`
          — failing preflight before `gate_w` release if missing, unreadable,
          or a symlink!), links read-only `builtin`, and keeps Assistant's own
          `conversations/` and `brain/` inside `<agy_home>/.gemini/antigravity-cli/`.
       2. `<data_dir>/agy_workspace`: contains an empty `.git/` ceiling
          directory (stopping `agy`'s upward customization walk at
          `<data_dir>/agy_workspace`!) and a symlink-free (`O_NOFOLLOW`)
          regular-file mirror of allowed text/skill files from `llm_dir`
          (`*.md`, `plans/**/*.md`, `skills/**/*`, `.agents/rules/*.md`,
          `.agents/skills/**/*` — **never** copying `hooks.json`,
          `mcp_config.json`, `plugins.json`, `plugin.json`, `.mcp.json`, or
          symlinks!). Preflight verifies before releasing `gate_w` that
          `<agy_home>/.gemini/config/mcp_config.json` matches
          `VETTED_MCP_SERVERS`, `<agy_home>/.gemini/config/hooks.json` is the
          exact generated `{}` file, `<agy_home>/.gemini/config/plugins/` is
          empty, `<agy_home>/.gemini/antigravity-cli/settings.json` is `{}`, and
          `<data_dir>/agy_workspace` contains **zero** hook/MCP/plugin config
          files (`hooks.json`, `mcp_config.json`, `plugins.json`, `plugin.json`,
          `.mcp.json`) or symlinks.
     - *`action == "message"`:* runs with `HOME=<data_dir>/agy_home` and
       `cwd=<data_dir>/agy_workspace`, passing `--settings <inline JSON>` with
       `"agentMode": ""` (`default` mode — avoiding `/plan` artifact writes),
       `"toolPermission": "request-review"`, `"allowNonWorkspaceAccess": false`,
       `"statusLine": {"enabled": false}`, `"title": {"enabled": false}`,
       `"permissions": {"deny": ["write_file(*)", "command(*)",
       "unsandboxed(*)", "execute_url(*)", "read_url(*)"], "allow":
       ["read_file(*)", *[f"mcp({k}/*)" for k in VETTED_MCP_SERVERS]]}` (never
       `--dangerously-skip-permissions`). Enforced across both the root agent
       and delegated subagents, and `<data_dir>/agy_workspace` is **never**
       synced back to `llm_dir` on `message` turns!
     - *`action == "apply"`:* runs in the same `HOME=<data_dir>/agy_home` and
       refreshed `cwd=<data_dir>/agy_workspace` (recording baseline SHA-256
       digests of mirrored `*.md` files at turn start), passing
       `--mode=accept-edits` (`"agentMode": "accept-edits"`, which works even
       when `kernel.apparmor_restrict_unprivileged_userns = 1`) and
       `--settings <inline JSON>` with `"permissions": {"deny": ["command(*)",
       "unsandboxed(*)", "execute_url(*)", "read_url(*)"], "allow":
       ["read_file(*)", "write_file(*)", *[f"mcp({k}/*)" for k in
       VETTED_MCP_SERVERS]]}`. After `GroupState == VERIFIED_GONE` **and `cli_succeeded == True`**
       (`status == "SUCCESS"`, `cli_returncode == 0`, and `not
       state.cancel_event.is_set()` at latch time), a directory-fd-confined two-phase
       sync-back publishes `*.md` plan changes (confined to top-level `*.md` and
       `plans/**/*.md`, excluding dotfiles and customization dirs) to the
       turn-start `turn_llm_dir` (verifying `(st_dev, st_ino)` matches the
       preflight-mirrored directory inode so a mid-turn workspace swap is
       rejected, preserving existing file modes on edits, using `0600` on newly
       created files, and unlinking unpublished temp files on any failure)
       across edits, creations, and deletions. **All** path lookups in both
       Phase 1 and Phase 2 walk **every** ancestor component from the opened
       root directory fd (`agy_workspace` and `llm_dir`) via
       `os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=cur_fd)`
       and operate on leaves via `dir_fd=parent_fd` + `O_NOFOLLOW` (closing all
       opened dir fds in `finally:`, treating any `ELOOP` or `ENOTDIR` on any
       ancestor under either root as an immediate Phase-1 conflict across **all
       three** operations!). **Phase 1 (all-before-any check)** validates every
       changed path up front before writing or unlinking anything:
       - *Modified existing path (`rel_path in baseline` and workspace SHA
         differs):* ancestor walk under both roots succeeds with `O_DIRECTORY |
         O_NOFOLLOW`, leaf in `agy_workspace` is a regular `O_NOFOLLOW` file,
         and leaf in `llm_dir` (`open(..., O_RDONLY | O_NOFOLLOW,
         dir_fd=dst_parent_fd)`) is a regular file whose SHA-256 equals
         `baseline[rel_path]`.
       - *Newly created path (`rel_path not in baseline`):* ancestor walk under
         `agy_workspace` succeeds with `O_DIRECTORY | O_NOFOLLOW` and its leaf
         is a regular `O_NOFOLLOW` file; under `llm_dir`, walking ancestors
         with `O_DIRECTORY | O_NOFOLLOW` treats `ELOOP`/`ENOTDIR` as a
         conflict, treats `FileNotFoundError` on an intermediate missing
         directory as **confirmed destination absence** (no leaf `stat` needed
         until Phase 2 `mkdir`s it!), and when all parent dirs exist
         (`dst_parent_fd` opened) requires `os.stat(leaf, dir_fd=dst_parent_fd,
         follow_symlinks=False)` to raise `FileNotFoundError` (conflict if any
         file, directory, or symlink exists).
       - *Deleted mirrored path (`rel_path in baseline`):* **first** verifies
         workspace-side absence via the `O_DIRECTORY | O_NOFOLLOW` walk under
         `agy_workspace` (`FileNotFoundError` on an intermediate dir or leaf
         confirms deletion; `ELOOP`/`ENOTDIR` is a Phase-1 conflict!), **then**
         walks `llm_dir` with `O_DIRECTORY | O_NOFOLLOW` (`ELOOP`/`ENOTDIR` is
         a conflict; `FileNotFoundError` on an intermediate dir or leaf is a
         clean no-op; an existing regular `O_NOFOLLOW` leaf at `dst_parent_fd`
         must match `baseline[rel_path]`, else conflict!).
       (Serialized across Assistant turns by single-flight; external out-of-band
       editors saving during the sub-millisecond Phase-2 `os.replace`/unlink
       window are best-effort, matching `claude`/`codex` direct `Edit`/`Write`
       in `llm_dir`, while any Phase-1 conflict aborts **before** any file in
       `llm_dir` is written or deleted.) **Phase 2** creates missing child
       directories via `os.mkdir(..., dir_fd=cur_fd)` + `O_DIRECTORY |
       O_NOFOLLOW` open, writes staged temp files in `dst_parent_fd` +
       `os.replace(tmp, leaf, src_dir_fd=dst_parent_fd, dst_dir_fd=dst_parent_fd)`,
       and unlinks verified deleted leaves via `os.unlink(leaf,
       dir_fd=dst_parent_fd)`. Any Phase-1 conflict or Phase-2 `OSError` marks
       the attempt `failed` (`error_message` naming the path, leaving any
       already-applied Phase-2 changes in place for `Retry`'s state-inspection
       guard) while **still** running the normal atomic receipt/thread
       settlement.
   - **`claude`:**
     - Writes an Assistant-owned `<data_dir>/assistant_mcp_config.json`
       generated strictly from `VETTED_MCP_SERVERS`, and passes
       `--strict-mcp-config --mcp-config <data_dir>/assistant_mcp_config.json` +
       `--settings '{"disableAllHooks":true,"allowManagedHooksOnly":false}'` on
       **every** turn (excluding all user/project/plugin MCP configs and hooks).
     - *`action == "message"`:* passes `--permission-mode dontAsk --tools
       "Read,Glob,Grep,Skill" --allowedTools` with
       `"Read,Glob,Grep,Skill," + ",".join(f"mcp__{k}__*" for k in VETTED_MCP_SERVERS)`
       (never `--dangerously-skip-permissions`). Empirically verified: built-in
       `Edit`, `Write`, `MultiEdit`, `NotebookEdit`, `Bash`, `Agent` (subagents),
       and web tools are completely absent from the session's tool table, and
       `dontAsk` confines reads to `llm_dir`.
     - *`action == "apply"`:* passes `--permission-mode acceptEdits --tools
       "Read,Glob,Grep,Skill,Edit,Write" --allowedTools` with
       `"Read,Glob,Grep,Skill,Edit,Write," + ",".join(f"mcp__{k}__*" for k in VETTED_MCP_SERVERS)`
       (empirically verified to promote cleanly across `--resume <sid>`,
       confining file writes to `llm_dir` + `coach-localdb`).
   - **`codex`:**
     - Passes `--ignore-user-config --ignore-rules -c 'web_search="disabled"'`
       plus explicit `-c 'mcp_servers=<vetted_toml>'` generated strictly from
       `VETTED_MCP_SERVERS` on **every** turn (loading `$CODEX_HOME` auth while
       ignoring user `config.toml` hooks, rules, and non-vetted MCPs).
     - *`action == "message"`:* passes `-c 'sandbox_mode="read-only"' -c
       'approval_policy="never"'` on **both** `codex exec` (Turn 1) and
       `codex exec resume` (Turn 2+), enforcing an OS kernel/bubblewrap
       read-only filesystem across commands, file tools, and any delegated
       agents while keeping `~/.codex` session state writable.
     - *`action == "apply"`:* passes `-c 'sandbox_mode="workspace-write"' -c
       'approval_policy="never"'` on **both** `codex exec` and
       `codex exec resume` (with `cwd=llm_dir`, confining filesystem writes to
       `llm_dir` while stdio `coach-localdb` writes to `coach.db`).

**Coach plan changes (no server-side detection):**

The Assistant never opens `coach.db` and keeps no record of whether a turn
changed the Coach plan. Plan changes reach clients through Coach's own sync:
every `coach_mcp` plan write stamps `workout_sessions.last_modified` or
`deleted_plans.deleted_at`, the stamps `GET /api/coach/plans-version` and the
Coach sync delta are built from. The Android client requests a Coach sync the
first time it observes an attempt as terminal (a thread's latest attempt in a
live poll or snapshot, an attempt receipt, or a confirmed stop response), once
per attempt id, whatever the turn's `action` or outcome. The request is a
prompt, not a guarantee. Independently of it, the Coach client runs a poll
check on a nominal 30-second cadence while foregrounded and online: it
requests a sync when local data is dirty, or when `plans-version` returns a
non-empty version that differs from the last one it consumed. Incremental
pulls use the client watermark.

**Normal-usage pre-turn sync barrier (Android client obligation):**

Before `AssistantStore` posts any new launch request (skipped on exact
`PendingReplaySubmission` retries), `PreTurnSyncBarrier` (`<= 8s`, best-effort)
runs **three independent parallel branches** so a slow BLE stop never delays
Coach or Journal uploads: (1) Coach `SyncScheduler.awaitFlushIfNeeded()`,
(2) Journal `SyncScheduler.awaitFlushIfNeeded()`, and (3) HR
`HrCaptureController.awaitPendingStop()` → `HrCaptureStore.awaitQuiescence()` →
`hrScheduler.awaitFlushIfNeeded()` → `hrSyncStore.awaitQuiescence()`
(`android/specs/assistant.md`). If any local source remains dirty, left open, or
timed out after the barrier, the client passes a compact `sync_note` string
(`<= 1,000` chars).

### Trends: Read-Only Cross-Module Aggregates

Trends is the "what happened" surface: deterministic chart aggregates over
coach + journal + Garmin data — zero LLM, no prose insights (interpretation
lives in interactive Claude sessions against the MCP servers).

**The deliberate exception to module DB isolation.** Trends owns NO database.
Its registry entry has no `db_env`/`db_default`; `create_app` calls its
factory with no argument, and the factory builds its OWN **read-only**
accessors (`DbAccessor(..., read_only=True)`, sqlite URI `mode=ro`) to the
coach/journal paths via `config.get_module_db_path` — honoring the same env
vars the owners use, which is also what isolates tests for free — plus the
external Garmin health DB (`GARMIN_DB_PATH`, default `~/.garmy/health.db`,
written by the user's sync job). `mode=ro` refuses writes AND refuses to
create missing files; a missing/unmigrated source surfaces as 503 on coach/
journal endpoints and as `{"available": false}` on `/weight` (an absent
Garmin DB is a supported state — the chart hides). Note: reading a WAL DB via
`mode=ro` needs `-shm` file access, so reader and writer must be the same
user (they are: one server process; the Garmin job runs as the user).
Multi-SELECT aggregates run inside `read_transaction` for a consistent
snapshot while the owning modules write. Trends never writes, runs no
migrations, and must NEVER borrow the owning module's accessor.

**Aggregation conventions** (`src/modules/trends_queries.py`): local calendar
dates; ISO Monday weeks (weekly aggregates floor `start` to Monday, the week
containing today is `"partial": true` so it isn't compared against complete
weeks); per-exercise weights in the exercise's dominant logged unit,
cross-exercise sums in kg; Epley e1RM with the true-single special case;
qualifying set = logged weight+reps (the legacy per-set `completed` tick is
ignored); Zone 2 is exercise-TYPE-based (`duration`) because prod slugs are
fragmented; off-plan attribution reuses `coach_logs.is_off_plan_entry`
semantics with keys from `AD_HOC_LOG_SLUGS`; ASSISTED exercises (registry
`exercises.equipment='assisted'` — the logged weight is machine assistance,
more = easier) are scored by EFFECTIVE load = Garmin body weight (nearest
sample at-or-before the session, else earliest after) minus assistance across
every strength aggregate (series, bests, PRs, tonnage), with the raw
assistance echoed as `assistance`; when no body weight is resolvable those
sets DROP OUT of the aggregates rather than being ranked as if the assistance
were lifted (the classification is registry data — ingest infers `assisted`
from the name as a default, but the math never parses names); journal weekly
adherence = one
`compute_adherence` call per week bucket (the shared function stays
untouched — it lives in `modules/journal_adherence.py`, extracted from the
journal MCP which now re-exports); NEUTRAL (non-actionable) trackers get
`weekly_usage` entries-per-week buckets instead of an adherence ribbon —
for episodic observations (an as-needed med) the trend is frequency, not
the often-constant value; streaks count scheduled days only (pause
windows transparent; an unmet TODAY doesn't break the current streak unless
the miss is already irreversible — a negative-polarity lapse entry or an
at-most target exceeded); PRs =
session e1RM strictly above the slug's prior all-time max (first session is
baseline). Overview thresholds are config-free constants in
`trends_queries.py`. **Deterministic callouts** (v2 Phase 4 — rule-based
chips, no prose, no extrapolation): a strength exercise's Records row gets a
"plateau" chip when the recent 4-week max e1RM is within ±2% of the prior
4-week max at unchanged-or-higher mean top-set RPE (≥3 sessions and ≥1 RPE'd
session per window, else no signal); an Overview focus row gets a "↓
dropping" badge when its 14-day rate is ≥0.15 below the preceding 14-day
window (both windows clamped to first-entry — a tracker born inside the
current window never badges).

**Health tab (v2 Phase 1).** Non-training body signals over the same range
selector: HRV (last-night avg, dots below Garmin's low-zone ceiling in the
warning tone) charted against **Garmin's own baseline band**
(`hrv_baseline_balanced_low/upper`, rendered via the stepped-band primitive
grouped by `dailyBandSegments` — no invented thresholds), resting HR with
7d/28d rolling means, sleep hours with the score on a fixed right-hand scale
and an 8h guide (deliberately NO computed correlations; the original
training-load context strips were removed after live feedback — they
duplicated the Strength/Cardio tabs' own charts). One endpoint,
`/api/trends/health/recovery`, reads
`daily_health_metrics` through the existing Garmin accessor with the same
degradation contract as `/weight` (absent DB / missing table →
`{"available": false}`, never a 500); per-field nulls pass through with no
imputation. **Phase 2 — body composition:** `/api/trends/health/composition`
reads the BodySpec DEXA DB (`BODYSPEC_DB_PATH`, default
`~/.bodyspecy/bodyspec.db` — a second external read-only source with the
same degradation contract, tolerant of the sync tool rewriting the file
mid-read). It returns ALL scans up to `end` (scans are months apart; the
range selector doesn't apply — the weight-chart overlay filters
client-side). The Health tab renders total-mass scan RINGS on the body-weight
chart (the scale-vs-DEXA sanity check — lean/fat deliberately do NOT share
that axis, which would flatten the weight trend) plus composition
small-multiples (lean/fat/bf%/VAT/A-G) and a per-scan whole-body BMD table.
**Phase 3 — labs:** `/api/trends/health/labs` reads the Quest DB
(`QUESTY_DB_PATH`, default `~/.questy/questy.db`, same contract) and returns
all reports grouped panel → test → observations. The UI is a panel picker
(PillSelect) over per-test mini charts for tests with ≥2 numeric
observations — the reference range renders as a band (one-sided ranges clamp
to the plot edge), dot coloring uses the LAB's own H/L flag (never a
recomputed range), detection-limit prefixes (`<0.5`) chart at their numeric
value but display with the prefix, and sub-2-observation or qualitative
results fall back to a latest-value table. Labs stay local: read-only
accessor, never uploaded anywhere.

**Phase 4 — sleep need / debt.** `/api/trends/health/sleep?start&end` turns the
same `daily_health_metrics` rows — plus, for the strain term only, the Garmin
DB's `timeseries` heart-rate stream and `activities` windows — into a nightly
ledger:
`{available, as_of, tonight: {date, need_min, debt_min, strain_est,
strain_partial, nap_min?}, days: [{date, need_min, slept_min, debt_min, strain_est,
gap?, nap_min?}]}`. Each night is keyed by its **WAKE date** (Garmin's own `metric_date`),
and carries the need that was already determined the evening before —
`need = baseline + the debt it ENTERED on + f(previous day's strain) − the
previous day's naps`, where the
strain estimate
comes from that day's activity (see the tiered estimator below; clamped to
0..21 — missing inputs count as zero, so strain is always present)
and the shortfall left over
(`need − slept`, after a device bias applied to the arithmetic only —
`slept_min` ships raw for display) carries forward as a capped fraction. A
row's `debt_min` is the debt **on waking** from that night — the night's own
product, `min(cap, half · max(0, need − slept_weq))` — not the debt it started
with. The night's own need is therefore explained by the row **before** it:
`need = baseline + previous consecutive row's debt_min + f(strain)`. The
outgoing side is what is emitted for one reason: on a request whose `end` is
today — the only shape the app sends — `tonight.debt_min` then **equals the
last emitted row's `debt_min`** whenever that row is today's or yesterday's,
so the headline card and the chart's last point are the same number by
construction (they diverge — card 0 — only past that carry window; and a
clipped `end` hides newer rows from `days` while `tonight`, which ignores the
range, still carries them — deliberate, and pinned as such).
The debt entering a night resets to **0 across a gap**: a night whose previous
calendar day has no scored sleep — a missing row or a sleepless one — starts a
fresh ledger and is flagged `gap: true`, which is why its need carries no debt
component (baseline plus the prior day's strain term — not necessarily
baseline itself); the flag says nothing about the row's own `debt_min`, which is
whatever that night left behind and is routinely nonzero. History's first night
is that same reset WITHOUT the flag (an epoch, not a hole). The ledger always
replays from the start of history, so `start`/`end` clip only what is emitted
and a 4-week request agrees with an all-history one on every shared row; `as_of`
(the last scored night over the FULL history) and `tonight` ignore the range
entirely. Contract for the clients: `days` always present, `debt_min` never
negative, `strain_est` on every row, optional keys (`gap`, `as_of`, `tonight`,
and tonight's `strain_partial`) **omitted, never null**.

**Naps (added 2026-09-03).** The fitted model's nap term is live: garmy's
`daily_health_metrics.nap_duration_hours` (with `nap_count`) is the sleep Garmin
filed under day X — everything between that morning's wake and the next
morning's, late-night fragments included, which is exactly the sleep WHOOP
credits to the night ending on X+1 (verified against every nap in the live
history). So the night keyed X+1 subtracts nap(X) from its need at full weight,
no device bias and no cap (a fragmented night can file two hours of "naps" and
pull that need well below baseline — as WHOOP does); `tonight` subtracts today's
naps so far. The value ships as `nap_min` on the row it was credited to and on
`tonight`, **omitted when zero**. garmy's NULL (a day not resynced since nap
support) reads as zero credit, so nothing shifts until the backfill lands; the
ledger replays all history, so rows move as it does. The column is probed, not
assumed — an older Garmin DB without it serves the ledger unchanged. The
recovery series row carries the same figure as `nap_hours` (omitted when absent
or zero) for the Sleep chart. Strain is untouched: naps are not exertion, and
the wrist TRIMP over a nap is negligible.

**Device clock (added 2026-09-03).** The server never assumes its own timezone
is the watch's. Garmin's daily rows are already keyed by the DEVICE's local
day, and the wrist stream is true-UTC epochs, so the one thing the server has
to know is which zone the watch was in at any instant — and the phone, which
travels with the watch, tells it. Every request from the Android client carries
two headers: `X-Client-Zone` (an IANA zone id, e.g. `Europe/Helsinki`) and
`X-Client-Offset-Min` (that zone's UTC offset in minutes at send time, DST
included). The PWA sends neither: a laptop at home is not where the watch is,
and a second reporter would make the timeline flap. A middleware in the app
hands valid headers (a zone id `zoneinfo` knows, an offset in ±14 h on a
quarter-hour) to the `garmin` module, which owns a small DB of its own
(`data/garmin.db`, `GARMIN_MODULE_DB_PATH`) with one table, `client_zones`
(`observed_at` UTC, `zone_id`, `offset_min`): a **change-point timeline**,
written only when the zone or offset differs from the in-process tail, so the
steady state costs no I/O. Malformed headers are ignored, never a 4xx.

Readers see the timeline as a total function of time: before the first
observation the segment is the **server's own zone** (exactly the behaviour
that predates this section, so history and a headerless deployment read as
before), and each change point opens a new segment at its `observed_at`. Two
derived rules do all the work. **Device-local date of an instant**: the date
of that instant under the segment's zone (`zoneinfo`, so DST is exact and the
offset header is only a cross-check and fallback for an unknown id). **UTC of a
device-local wall time**: the instant whose device-local wall clock equals it
under the zone in force *at that instant*; when a change point within the day
makes two instants qualify, the earlier one wins. A zone change is placed at
the first request after it — the widget's hourly refresh bounds the error to
about an hour of samples, once per trip. The hybrid strain tier buckets wrist
samples by the device-local date of each sample (replacing the former
`localtime` grouping) and places activity windows by the second rule from
Garmin's device-local `start_time`, so a day that straddles a flight is simply
a shorter or longer interval and the strap term and wrist term still
partition it. The estimator's memo carries the timeline's fingerprint (its
length and last `observed_at`) in its marker, so a new change point forces a
rescan rather than serving days bucketed under the old zone. The sleep
ledger's **`today`** is the request's device-local date when the headers are
present (the night the watch just scored is never a "future" row on a phone a
day ahead of the server) and the server's date otherwise; `tonight.date`
echoes whichever was used.

**The strain estimator is tiered**, best evidence first, decided **per calendar
day** rather than per response:

1. **Hybrid (primary)** — Banister TRIMP over the day's actual heart rate. Two
   sources are kept separate because their fidelity differs: the all-day wrist
   stream (`timeseries.heart_rate`, optical, sampled) and the day's activity
   windows (`activities.avg_heart_rate`, usually a chest strap) — both placed on
   the DEVICE's clock, see *Device clock* above. Wrist samples
   falling inside an activity window are dropped — that time is already counted,
   better, by the strap — so the two TRIMP totals partition the day and carry
   their own fitted weights. Each wrist sample is worth the day's **measured**
   median sample gap (clamped to a sane cadence range), so a denser or sparser
   export re-weights itself instead of silently rescaling every day. A day's
   heart-rate reserve floor is its own `resting_heart_rate`, with a
   parameterized fallback; the reserve ceiling is a personal HR max.
   **Eligibility is a wear fraction, not a count (amended 2026-09-05).** A day
   is scored by this tier only when its wrist stream is dense enough to be
   trusted: a settled day needs `min_samples` samples (about 70 % of a
   two-minute day — a watch that was off the wrist drops a tier). The CURRENT
   device day scales that requirement by how much of the day has elapsed on the
   device's clock (against the day's actual length, so a 23- or 25-hour DST day
   is judged fairly, and never persisted in the estimator's memo — a partial day
   is recomputed on every request until it is settled) — `max(one hour of samples at the measured cadence,
   min_samples × elapsed fraction)`, never more than `min_samples` itself, so
   the current day is never held to a stricter bar than a settled one — so the
   tier takes over within about an
   hour of wear and the partial-day estimate then grows smoothly, instead of
   stepping from the daily-feature regression to TRIMP in the late afternoon
   when the last required sample happens to land. Settled days are unchanged, so
   history is byte-identical; "now" for the fraction is the device-local time
   from the device clock, so a watch nine hours east is judged against its own
   afternoon.
2. **Daily-feature regression** — the older form, on days with a
   `max_heart_rate` on the daily row.
3. **Calorie-only fallback** — days without one.

Degradation here is per-day and per-table, and never reaches the endpoint's
`available` flag: a day whose wrist stream is too sparse to trust (watch off the
wrist, below a parameterized sample minimum) simply drops a tier, its activity
TRIMP going down with it rather than standing on a day with no baseline; and a
Garmin DB with no `timeseries`/`activities` tables at all — every DB predating
them — serves the same full ledger it always did, on tier 2. Only
`daily_health_metrics` itself is load-bearing for `available`.

The full-history wrist scan is far too expensive to redo per request, so a day's
TRIMP pair is **memoized per (database path, process)** once it is older than a
7-day recompute window — comfortable margin over the sync job's 3-day backfill.
Everything from the window forward is recomputed on every request, so fresh data
always outranks the memo where data can still move; keying by database path is
what keeps the memo from crossing between databases (and makes the test suite's
per-test databases independent).

The algorithm is fully parameterized: its fitted constants were regressed from
the user's own private sleep history, which makes the NUMBERS personal data
even though they are only numbers, so they live in a gitignored
`src/modules/sleep_params.py` (the `user_queries.py` precedent) with a tracked
`sleep_params.example.py` documenting the dataclass shape under deliberately
absurd placeholders. `trends_queries.sleep_series` takes the params as an
argument and the router resolves them through a seam, so the repo carries the
parameterization and never a value. Two degradation states share one shape —
absent Garmin DB **or** absent params module → `{"available": false,
"days": []}` at HTTP 200 (no `as_of`, no `tonight`); the example values are
never substituted as a fallback. Accepted edges: before 2026-09-03 the Garmin
bridge carried no naps, so the nap term was absent (~6% of nights read a little
high) — days not yet resynced still read that way; tonight's `strain_est` is partial by definition (`strain_partial`
says so — the day is still accumulating); and a request made after midnight but
before sleep still reports the previous ledger position — tonight inherits the
last scored night's outgoing debt while that night is no older than yesterday
(an older gap resets it to 0, exactly as the ledger would) — stabilizing once
the night is scored and synced.

**Frontend** (`public/js/trends/`): hand-rolled SVG charts — all
data→geometry math is PURE in `chart-logic.js` (node:test target, the
sync-logic purity pattern); components are thin htm/preact consumers styled
via CSS variables. Offline: `store.js fetchCached` is network-first with a
LocalForage write-through carrying `fetchedAt`; on network failure the cached
payload serves and a stale badge shows its age (the Analysis cache pattern
plus the staleness stamp it lacked). Range selector 4w/12w/6m/All is shared
across screens.

**Testing pattern** (product decision): endpoints tested hard (exact JSON,
`test/trends/`), chart geometry as pure node tests
(`test/js/trends-chart-logic.test.js`), e2e minimal and structural (tab
renders, picker flow, offline cache + stale badge) — NO pixel/visual
assertions; the user reviews visuals directly. Both test harnesses pin
`GARMIN_DB_PATH` to a nonexistent temp path so no test ever reads the real
`~/.garmy/health.db`.

### HR: Idempotent Batch Ingestion (Headless)

HR is the server half of heart-rate capture on the native Android client: RR
intervals streamed off a Garmin chest strap, the set-completion toggles and
cardio-guide actions that let a beat stream be read against a coach workout, and
the capture sessions that group them. It is the first **headless** module — it
owns `data/hr.db` and mounts at `/api/hr` like any other, but has no PWA tab, no client-side state and
no bidirectional sync. The client pushes; the server stores; nothing flows back
but counts. Everything that *reads* the data does so out of band, through the
`hr_analysis` CLI and the HR MCP server (both below).

**This section is the protocol's home.** `android/specs/hr-protocol.md` defers
here, matching how every other protocol is documented. The golden fixtures
below are what keep the two test suites honest about it.

**Headless modules.** The `config.MODULES` entry carries `"headless": True` and
no `name`/`icon`/`color`. `create_app`'s mount loop is untouched — a headless
module is mounted exactly like the rest — but `GET /api/modules` filters
headless entries out, which is what keeps `hr` off the tab bar and out of
`app.js`'s import map. That filter is load-bearing, not cosmetic: the handler's
projection reads `name`/`icon`/`color` unconditionally, so a *listed* tabless
module would `KeyError` the one endpoint the app shell needs to boot.

**Wire contract:**

- **camelCase throughout** — request and response, envelope and row alike —
  from a single `_WireModel` base carrying Pydantic's `to_camel` alias
  generator, so no field ever spells its own alias. (Coach's snake_case row
  fields are a preserved PWA-era blob format, not a precedent for new
  protocols.)
- **Optional fields are omitted, never null.** The client serializes with
  explicit nulls off; the server models carry the documented defaults, so an
  omitted `isGapBefore` stores `0` and an omitted `sensorType` stores
  `garmin_hrm`.
- **Epoch-ms integers are data, not watermarks.** There is no server-issued
  token anywhere in this protocol — the opaque-timestamp rule governing journal
  and coach sync has nothing to govern here.
- Unversioned paths and no auth of its own: transport security is
  `ClientGuardMiddleware`'s Tailscale allowlist, as for every module.
  `clientId` in each envelope is the same self-asserted diagnostic identifier
  the coach/journal syncs send — not a credential, and deliberately not stored
  (`hr.db` has no clients table).

**Endpoints:**

| Method | Path | Request → Response |
|--------|------|--------------------|
| `GET` | `/api/hr/status` | → `{status, samplesCount, setEventsCount, sessionsCount}` |
| `POST` | `/api/hr/samples/batch` | `{clientId, samples[]}` → `{accepted, duplicates, totalReceived}` |
| `POST` | `/api/hr/set-events/batch` | `{clientId, events[]}` → same shape |
| `POST` | `/api/hr/guide-events/batch` | `{clientId, events[]}` → same shape |
| `POST` | `/api/hr/sessions/batch` | `{clientId, sessions[]}` → `{upserted, totalReceived}` |

`/status` is the client's reachability probe; the four batch POSTs are the whole
ingestion surface. The probe deliberately still answers three counts — it exists
to prove the server is reachable and holding data, not to enumerate tables, and
a client that has to be upgraded to keep reading a reachability check is a worse
protocol than one whose probe stays put.

**Data model:**
```
intervals   (device_id, timestamp_ms, seq, heart_rate_bpm, rr_interval_ms,
             is_gap_before, session_id, sensor_type, received_at)
            PRIMARY KEY (device_id, timestamp_ms, seq)
set_events  (event_id, date, exercise_key, set_num, item_key, action,
             client_timestamp_ms, session_id, received_at)
            PRIMARY KEY (event_id)
guide_events(event_id, date, exercise_key, action, client_timestamp_ms,
             session_id, extension_sec, timeline_json, received_at)
            PRIMARY KEY (event_id)
sessions    (session_id, device_id, started_at_ms, ended_at_ms,
             workout_date, workout_session_id, received_at)
            PRIMARY KEY (session_id)
```

Columns are snake_case mirrors of the wire fields. There are **no foreign keys
between the four tables**: batches drain in whatever order the client empties
its queues, so an interval or a toggle may legitimately name a session whose row
has not been uploaded yet — and since analysis reads the capture off
`intervals`, such a session is still fully analysable.

`seq` earns its place in the `intervals` key: it disambiguates beats sharing a
receipt millisecond **without editing their timestamps** — the tempting
alternative, bumping a colliding beat forward a millisecond, corrupts the very
inter-beat deltas this data exists to measure. That makes
`ORDER BY (timestamp_ms, seq)` the **only** ordering authority — nothing
re-sorts beats in Python downstream.

`set_events` is keyed on the client-generated `event_id`, and an `uncheck` is
**undo-as-data**: nothing is ever deleted, and a consumer folds the stream in
`clientTimestampMs` order to derive final state (the coach day-log blob remains
the display truth). A toggle carries at most one of `set_num` / `item_key`;
neither present is an exercise-level toggle. `(date, exercise_key)` is the join
back to coach data.

`guide_events` is that table's sibling, on the same rails and with the same join
key: it records the cardio guide's two **user actions** — `start`, the instant
the rider anchored the target-HR timeline, and `extend`, five appended minutes —
so a beat stream can be read against the timeline it was ridden to. Three
decisions shape it:

- **Boundaries are derived, not materialized.** Every segment boundary is the
  anchor plus the cumulative `duration_sec` values in `timeline_json`, shifted
  by the timestamped `extend` rows. Runtime boundary events would have holes the
  derivation does not: the overlay ticks only while it is composed, and it is
  routinely dismissed mid-ride. There is no stop event either — a guide stops
  being *read*, which is not something that happens, and DONE is a reading of
  the clock rather than a transition. A fresh run simply appends a second
  `start`; every row is kept and "latest start wins" is the analysis side's
  policy, not the server's.
- **`session_id` is NOT NULL here**, unlike its sibling's, and the system's
  **two-case model** is the reason. Either wellness is the sole authority for a
  ride — strap capture and guide used together, every row keyed by one session
  id — or the ride lives entirely on the Garmin side and wellness records only
  the completion checkbox, exactly as for strength work. There is no third case:
  a strapless guided ride is a watch ride. The session is therefore the analysis
  key, its presence is the recording precondition, and a sessionless guide event
  would be dead weight no session-keyed query could reach.
- **`timeline_json` is opaque and stored verbatim**: the segments as the guide
  drew them, in the coach wire's own segment shape (`duration_sec` / `hr_min` /
  `hr_max` / `label` / `role`, the last written only when it is not `work` —
  absence carries that meaning), empty when the plan authored none. It is copied into
  `hr.db` rather than joined from `coach.db` so this database stays
  self-contained — nothing on the analysis side reads the coach's — and because
  a plan edited after the ride must not change what the ride was guided against.

`extension_sec` belongs to `extend` and `timeline_json` to `start`, and that
pairing is a client convention the server deliberately does not enforce: a
cross-field rule would 422 a row whose only fault is that a later client records
more than this server expected, and 422 costs the client a quarantined row.

**Idempotency, per endpoint:**

- **Samples, set-events and guide-events `INSERT OR IGNORE`** on their natural
  keys, so a retried flush stores nothing new and the stored row — `received_at` included —
  is never restamped. `OR IGNORE` reaches wider than the PK (it would swallow a
  NOT NULL or CHECK violation too), which is safe only because every such
  constraint is already enforced by the Pydantic models above it, where a
  violation becomes the 422 the client knows how to act on.
- **Sessions full-row upsert** on `session_id`: `ON CONFLICT DO UPDATE` over
  *every* column, so the newest upload replaces the stored row outright instead
  of merging into it — an optional the client stops sending **clears** its
  column rather than lingering from an earlier upload, keeping the stored row a
  faithful copy of the client's rather than the union of every upload ever sent.
  Not `OR IGNORE`, because a session legitimately changes after its first upload
  (started → workout-anchored → ended); safe without arbitration because a
  session has exactly one writer, the capturing device. Sessions are also the
  one table whose `received_at` is restamped per upload.

**Counts are reconciliation promises.** `accepted` / `duplicates` / `upserted`
come from the connection's change counter, never `len(rows)`: `INSERT OR IGNORE`
silently drops rows whose key is already stored, and those are exactly the
duplicates the client is being told about. `accepted + duplicates ==
totalReceived` therefore holds by construction, which is what lets a client
reconcile a flush whose response it never received. `upserted` counts
**distinct** sessions written — a batch repeating a `sessionId` collapses to
that id's last occurrence before the write, so the number reports rows changed
while `totalReceived` reports rows sent.

**422 is the client's bisect cue.** Validation is deliberately shallow —
Pydantic types, the `action` enum, the date pattern, non-negative integers — and
deliberately **whole-request**: one poison row 422s the entire batch and nothing
from that request reaches the tables. This is the contract, not an oversight,
and it is why **nothing here may be made stricter than the spec**.

| Server response | Client behavior |
|---|---|
| 2xx | mark the batch's rows synced / clear the session's needs-upload flag |
| **422** | **bisect** — recursively split the batch to isolate the poison rows, quarantine only those, resubmit the valid remainder (circuit breakers cap quarantines per run). Only 422 triggers bisection |
| other 4xx | systemic — no bisect; the sync run fails fast rather than spinning on a batch that will never be accepted |
| 5xx / network | keep the batch, retry with exponential backoff |

A handler that skipped bad rows and answered 200 would strand them silently; one
that answered 400 would make the client abandon a run over a single bad beat.
There are deliberately **no physiological range checks** — 0 and 300 bpm are
both storable, artifacts *are* data, and the analysis layer owns quality
judgment. Date validation is **shape only** (`^\d{4}-\d{2}-\d{2}$`): the server
never parses these into a calendar, so an impossible day like `2030-02-31` is
accepted by design and the client owns date correctness. Unknown fields are
ignored rather than rejected, so a client running ahead of the server is not
bisected fruitlessly over a field this server has not learned yet. Batch sizing
is a client concern (it caps at 1000 rows per request; live flushes are ~10 s /
200-row increments and the cap matters only when draining a backlog) — the
server imposes no limit.

**Explicit nulls are outside the contract, on both sides** — documented
undefined behaviour rather than a guarantee. Because the wire rule is "omitted,
never null", the models were never shaped to answer for `null`, and they answer
inconsistently: a field typed `Optional[...]` accepts `"endedAtMs": null` and
stores NULL, while a defaulted non-optional such as `"sensorType": null` or
`"isGapBefore": null` is a 422. Neither behaviour is depended on — a client that
omits its optionals never meets the difference — and neither should be relied on
by a new consumer.

**`received_at` is a server stamp for diagnostics only**: one value per request,
never read by a query or a protocol rule. The ignore-on-conflict tables keep the
first stamp and the sessions upsert takes the latest, which in each case is the
honest answer to "when did we last hear this row".

**Golden fixtures.** `test/hr/golden/` holds the protocol's canonical payloads
— ONE directory read by both test suites: the server tests POST the files raw
at the real endpoints and compare responses byte-for-byte — key order and
separators, not merely parsed equality — while the Android `HrGoldenFixtureTest`
reads the same files off its unit-test classpath (a Gradle Sync task in
`android/core/data` stages them there). A protocol change edits one file both
suites see in the same commit — there is never a second copy to drift.
**Every calendar date in them is far-future (2030+)**, and that is a convention
to keep: this repo is public and its pre-commit personal-data guard scans staged
literals against the live health databases, where any plausible *past* date can
collide with a real lab, scan or workout date.

**Key design choices:**
- **Greenfield database.** `hr.db` was born inside the module registry, so
  migration 1 uses plain `CREATE TABLE` rather than the defensive
  `IF NOT EXISTS` of the older modules — there is no pre-registry unversioned
  database to adopt, and history begins at the first accepted capture batch.
  Later tables are ordinary registry entries (`guide_events` is migration 2), so
  a deployed `hr.db` gains them in place with every stored row intact.
- **Garmin-only.** No Polar path, no accelerometer or diagnostics endpoints.
  `sensor_type` exists so a future source could be told apart, and defaults to
  `garmin_hrm`.
- **No server-side pruning.** The server keeps everything; retention is a
  client-local concern. Nothing is ever overwritten either, so there is no
  archive table and no counterpart to the coach/journal 14-day recovery window.

**Analysis CLI (`src/hr_analysis`).** The metrics — DFA α1 over rolling 2-minute
windows, RMSSD pooled across beat-adjacent runs, duration-weighted HR and zones,
work/rest bout detection — live in a standalone package run as
`python -m hr_analysis` (`--list`, `--session ID`, `--latest`, plus `--exercise
KEY` and `--whole-capture` for guided sessions — see the analysis contract
below). It is **not part
of the FastAPI app**: nothing under `src/modules/` or `src/server.py` imports it,
so numpy never becomes a dependency of serving a request. It reads `hr.db`
through the shared `DbAccessor(..., read_only=True)` (sqlite `mode=ro`),
resolving the path by the module's own `HR_DB_PATH` > `data/hr.db` rule so
server, CLI and MCP repoint together. `mode=ro` refusing to *create* a missing
file is exactly why it is used here — a plain `sqlite3.connect` would conjure an
empty `hr.db` on a fresh install, which is the wrong answer to every question.
An absent, unreadable or schema-less database raises `HrDataUnavailable` and
prints one actionable sentence; an **empty** history is deliberately not that
error — it prints "No sessions found." and exits 0, because starting empty is
the design, not a failure. numpy is a requirement; matplotlib is optional and
unpinned, and without it the CLI writes its JSON report and skips only the
chart.

**Analysis contract: retrieval is session-id-driven, always.** No entry point —
CLI flag or MCP argument — accepts a wall-clock window. `load_beats` takes a
session id, `list_sessions` takes a limit, and the only windowing left in the
package is *derived*: a guided ride's own `[anchor, anchor + total)` span,
computed from rows the database returned. The reason is the two-case model
above: either wellness owns a ride end to end (capture and guide, one session
id) or the ride happened on the watch and this database has nothing to say about
it. Watch-side activity times therefore participate in **nothing** — never an
input, never a cross-check, never a warning. A Garmin activity started on
mounting the bike and a START pressed after clipping in disagree by minutes as a
matter of course; that misalignment is normal and invisible by construction.
The accepted cost: beats captured before session ids existed stay stored and are
unreachable through the tools. There is little of that data, and the access path
for it would be exactly the surface this ruling retired. Unreachable has to mean
*invisible*, though: `list_sessions` filters `session_id IS NOT NULL`, because
`GROUP BY` would otherwise collect every sessionless beat ever captured into one
phantom row whose id is `None` — a session no other tool can be given
(`WHERE session_id = NULL` matches nothing) and which the CLI's fixed-width
formatter cannot print at all.

The two cases produce two analyses, and **every result annotates which one it
got** in a `structure` block — `guided: true|false`, plus the anchor and the
extends when true — because a caller reading numbers months later cannot know
otherwise:

- **Guided** (`src/hr_analysis/guided.py`): the recorded timeline is the
  authority and nothing is cross-checked against it. The **latest `start`
  wins** (earlier ones are discarded runs, counted rather than hidden); the
  `timeline_json` snapshot resolves into offsets; each `extend` **at or after**
  that anchor applies, and their steps sum. Appended time goes into the segment
  the client's own rule names — **the single work-role segment**, with the last
  segment as the fallback — so which segment absorbed it is deterministic
  offline. Absence of `role` means **work**, mirroring the client, so a pre-role
  ride reads exactly as it did. The window is half-open and **clipped by where
  the beats end**, with the shortfall reported as coverage rather than absorbed:
  an early bail shows `complete: false` and a `missing_tail_sec`, and its unrun
  segments simply hold no beats. Metrics are per segment against that segment's
  **own recorded bounds** (floor / ceiling / range, bounds inclusive) — seconds
  in, below and above the band, which partition its covered time — plus a
  `work` aggregate over the work-role spans only, summed from the per-segment
  numbers so the total agrees with the parts. The recorded segments **are** the
  ride's bouts; the signal-detected `bouts` array stays beside them as an
  independent reading of the same beats. A supplied `IntervalIntent` is ignored
  and **said to be ignored**.
- **Beats are duration-weighted over the whole ride BEFORE they are
  partitioned.** `hr._durations_s` reads a beat's weight off its successor —
  the timestamp delta, capped by that beat's own RR when it is gap-flagged or
  implausibly far — and invents a median tail for the last beat it is handed.
  Weighting each segment's slice separately would therefore pay every boundary
  beat that invented tail instead of the capped truth (a beat at 0:09 whose
  0:15 successor is gap-flagged earns one RR, not a median of the half-ride
  before it). Weighting once leaves exactly one invented tail per ride, the
  real last beat's — and **that tail is clipped at the ride's end**, where the
  weight is minted, because a guess about time after the last beat otherwise
  overruns the schedule into time no segment covers and drops silently out of
  the totals (a ten-second ride with beats at 0:08 and 0:09.5 reads 55 bpm with
  the clip and 50 without, the latter crediting a second of riding that never
  happened). Clipping there is what makes the partition exhaustive *by
  construction* rather than approximately. It is also the one deliberate
  difference from `hr.hr_summary` over the same window, which pays that final
  tail in full because a beat list has no end and a ride does. A beat whose
  weighted span **straddles a boundary has it split at the boundary**, each
  part judged against the band in force then —
  which is what keeps the per-segment seconds a partition of the ride's, and
  the work aggregate addable from the parts. Discrete facts (beat count, peak,
  min, first/last reading, time to band) deliberately do *not* split: those
  belong to the segment holding the beat's timestamp, the client's own
  membership rule. Time is attributed where it was spent; a beat is where it
  happened. The completeness verdict is likewise measured in **raw
  milliseconds** against the scheduled end (a two-second tolerance, one beat's
  silence at 1 Hz) rather than against the tenth-of-a-second offsets printed
  beside it — a verdict must not inherit a display's precision.
- **Unguided**: today's supplied-`IntervalIntent` structure over the session's
  own beats, unchanged.

**One capture can span two guided exercises** (a VO2 session, then a Zone 2
ride). The per-session tools take an optional `exercise_key`: with exactly one
guided exercise it is chosen automatically, and with several and no key the tool
**never guesses** — it returns `{needs_exercise_key: true, guided_exercises:
[…]}` and the caller re-calls. One deliberate divergence from the client: these
averages are weighted by each beat's wall-clock duration (the package's own
idiom, which also caps a dropout so a stale sample is not credited the silence),
while the app's auto-fill weights by beat — so the two can differ by a beat or
two, and mixing the weightings inside one report would be worse.

A **segmentless** guided ride (a `duration` exercise whose author wrote no
timeline records `[]`) has no recorded length at all: its planned duration lives
in the coach plan's `target_duration_min`, which `hr.db` deliberately does not
carry. Such a ride is analysed from its anchor to wherever the beats end, and
the whole of it is work. Everything downstream of that hole reports it as a hole
rather than filling it: `coverage.scheduled_sec`, `coverage.missing_tail_sec`
and `work.scheduled_s` are all null, and the ride gets **no completeness
verdict** — there is no recorded length for it to have fallen short of, so
calling it incomplete would invent a target it missed.

`hr_analysis/quality.py` carries a **⚠ PARITY** block: its five signal-quality
thresholds (20% ectopic deviation, 1.5 omission factor, ≤5% artifact fraction,
0.95–1.05 coverage) and the 120 s DFA window are mirrored *live on-device* by
the Kotlin `SignalQualityTracker`
(`android/core/ble/.../quality/SignalQualityTracker.kt`) behind the capture
UI's signal indicator. No single test can prove the two implementations agree
across languages, so each side pins its own: `test/hr/analysis/
test_parity_constants.py` asserts the documented values (plus the behaviour the
ectopic threshold implies) on the Python side, the Android unit suite pins the
Kotlin side, and the two files' PARITY comments point at each other — a
threshold cannot be edited on either side unnoticed.

### Garmin: On-Demand Sync Trigger (Headless)

Garmin is the smallest module in the app and the only one that stores nothing at
all. It is a **command** surface, not a data one: the Garmin data itself keeps
arriving in `~/.garmy/health.db` (written by `bin/garmin-sync.sh`, from cron or
from here) and keeps being read by Trends. All this module adds is the ability
for a client to say *sync now* and ask *are you done yet* — which is what turns a
Trends pull-to-refresh into fresh data rather than a re-read of this morning's.

It is headless **and** DB-less: the `config.MODULES` entry carries
`"headless": True` and no `db_env`, so `create_app` calls its factory with no
argument (the Trends rule) and `GET /api/modules` filters it out (the HR rule).

**Wire contract:**

- **snake_case**, matching Trends — the consuming surface. (HR's camelCase is
  the documented exception, not a precedent.)
- **Optional keys are omitted, never null.** The status response is assembled
  key-by-key for exactly that reason, so absence is a property of the code
  rather than a serializer setting.
- `last_finished_at` and `last_synced_at` are **epoch-ms integers**, like every
  other instant the native client consumes. The `_at` suffix names the concept;
  the type is the integer.

**`POST /sync` → 200, always**, carrying one of four statuses:

| status | meaning |
|---|---|
| `started` | a sync was launched |
| `running` | one is already in flight — **attach and wait** |
| `cooldown` | too soon; `retry_in_sec` says how long (always ≥ 1 while blocked) |
| `unconfigured` | no runnable script; a dev clone without garmy degrades here |

The 200-with-status-enum is a **deliberate deviation** from Analysis's 409 on a
second submit. A pull gesture treats "already running" as success-shaped: the
client attaches to the in-flight run and waits for it, and an error status would
make the UI apologize for doing exactly the right thing. Analysis's 409 is still
correct *there* — a report submission is a request to create a distinct artifact,
and refusing it protects a result the user is waiting on.

**`GET /sync/status` → `{"running": bool}`** plus `last_finished_at`,
`last_outcome` (`"ok"` | `"failed"`) and `last_synced_at` when known. The client
polls this during the second phase of a Trends pull.

**Single-flight** is per uvicorn process: closure state (`running`,
`last_attempt_mono`, `last_finished_ms`, `last_outcome`) guarded by an
`asyncio.Lock` held across the whole check-and-start, so two simultaneous pulls
cannot both launch. The runner clears `running` in a `finally` — the lesson
Analysis learned about its own status mark: no failure path may leave the module
wedged in `running` until a restart. Subprocess handling follows
`coach._run_hook`: `start_new_session=True` so the timeout's `os.killpg` takes
out the whole tree (killing just the shell would leave the python child syncing
on), a 120 s `asyncio.wait_for`, and stdio wired to `DEVNULL` because the script
owns its own log trail.

**The cooldown** (10 minutes) runs from the last **attempt**, not the last
success — a failing script must not become a retry loop driven by a user's
thumb. Two clocks feed it, because neither alone suffices:

- the **in-process monotonic clock**, authoritative while the server lives,
  amnesiac across a restart (and monotonic so an NTP step cannot stretch or
  shorten the window);
- a **durable backstop**: `MAX(synced_at)` from garmy's own `sync_status` table,
  read through `asyncio.to_thread` behind a `Path.exists()` guard (a read-only
  connect *raises* on a missing file) with `sqlite3.OperationalError` caught for
  the missing-table case. Every "cannot tell" case returns the same answer — no
  evidence — and falls back to the in-process clock.

`synced_at` is garmy's `datetime.utcnow()`: **naive UTC** text, rendered
`YYYY-MM-DD HH:MM:SS.ffffff` and without the fraction when the microseconds are
zero; both parse. `MAX()` over that text is lexical, which for this fixed-width
format is also chronological (a fraction-less stamp sorts before a same-second
fractional one — the correct order), and `MAX` skips the NULLs garmy leaves on
pending rows.

A stamp **in the future is ignored** for cooldown purposes. It proves nothing
about elapsed time; it proves a clock disagreement. Honoring one would compute a
remaining time longer than the window and wedge the trigger for as long as the
skew lasted — silently, with a `retry_in_sec` that never expires. One redundant
garmy run is the cheaper wrong answer. (The stamp is still *reported* in
`last_synced_at`; ignoring it for a decision is not the same as hiding it.)

**Accepted race:** a pull landing during a cron run can start a second garmy
process. The closure state cannot see cron's flight, and the `sync_status`
backstop only partially mitigates it (cron writes that table when it *finishes*,
not when it starts). The cost is wasted Garmin API calls on an idempotent
operation, which is not worth a lockfile protocol between two programs that
otherwise share nothing.

**The script** — `bin/garmin-sync.sh`, tracked and shipped — is prod's **cron
script too**. Its defaults (`${1:-7}`, `${2:-3}`) reproduce the cron's historical
7/3 scope, and the module passes `2 2` for an on-demand top-up. Output is
appended timestamped to `~/.garmy/sync-cron.log` in the format that log has
always used: the server reads only the exit code, but the user reads the trail,
and a bare-stdout runner would have ended it. Shipping the file **replaces**
prod's untracked equivalent — `deploy-prod.sh`'s only never-clobber pattern is
`*-workout-hook.sh` — so the first deploy after this change should be followed by
a check of cron's next run.

## Shared Frontend Utilities

The `public/js/shared/` directory contains cross-module utilities:

- **`sync-scheduler.js`** — `SyncScheduler` class used by both Journal and Coach stores (see above)
- **`dirty-set.js`** — The one implementation of the dirty-tracking generation machinery (mark → snapshot → clear-if-generation-unchanged) used by journal trackers, journal entries, and coach dates
- **`settings.js`** — Settings modal with debug log download, data export, and force sync
- **`debug-log.js`** — Fire-and-forget logging to IndexedDB (max 500 entries, 1-hour TTL) for sync troubleshooting
- **`data-export.js`** — Exports all LocalForage data (journal, coach, app state) as a timestamped JSON file
- **`force-sync.js`** — Orchestrates force sync across both modules and aggregates results
- **`header.js`** — Shared app header with sync status indicator and settings gear

## Technical Stack

### Backend

**FastAPI** serves as the unified web framework. Each module contributes an `APIRouter` via a factory function (`create_router(db_path)`) that initializes its database and returns the router. The factory builds a `DbAccessor` (Journal/Coach/HR) or captures the db_path (Analysis) and binds the route handlers to it as closures — the module holds **no mutable global DB path**, so two routers for the same module can target different databases in one process (proven by `test/test_module_isolation.py`). `server.create_app(db_path_overrides=None)` builds the inner ASGI app and mounts every enabled module's router at its configured prefix — `/api/journal`, `/api/coach`, `/api/analysis`, `/api/trends`, `/api/hr`, `/api/garmin` (a DB-less module like Trends has its factory called with no argument, and a headless one like HR is mounted identically to the rest, only absent from `/api/modules`; Garmin is both at once); production builds it once at the server entrypoint (`python src/server.py`), while tests call it per-test with temp-path overrides to get fully isolated app+DB instances without poking module state. Importing the `server` module is **side-effect-free** — no app is constructed at import time, so the module migrations and the analysis stale-report recovery run only on an actual server start, never as a side effect of a test or tool importing `server`.

**Network posture.** There is no per-route auth — Tailscale is the auth
layer — but the server binds `0.0.0.0`, which also exposes the port on any
LAN the host joins. `ClientGuardMiddleware` therefore 403s any HTTP request
whose socket source is outside the trusted ranges (loopback — which also
covers `tailscale serve`'s proxying and the test suite's synthetic client —
plus the Tailscale CGNAT `100.64.0.0/10` and ULA `fd7a:115c:a1e0::/48`
ranges; `WELLNESS_TRUSTED_CLIENTS` overrides, `*` disables). CORS is
deny-by-default: the PWA is same-origin and the native client sends no
Origin header, so the CORS middleware is only mounted when
`WELLNESS_CORS_ORIGINS` allowlists origins (the old wildcard let any page in
a browser on a reachable device read and write the API). Both are pinned by
`test/test_client_guard.py`.

**Path-based routing.** The app runs under a `/wellness` URL prefix (`BASE_PATH` in `server.py`). All frontend paths are prefixed (e.g., `/wellness/api/journal/sync`), while backend routes stay at root (`/api/journal/sync`). A `StripPrefixMiddleware` ASGI wrapper strips the prefix from incoming requests, enabling the app to work both behind Tailscale `serve --set-path /wellness` (which also strips the prefix) and via direct access at `localhost:9000/wellness/`. The server injects `$BASE_PATH$` into `sw.js` at serve time for service worker path matching.

**SQLite** is used directly (no ORM) with one database file per module. This keeps modules fully isolated at the data layer and simplifies deployment (no database server required). Foreign key constraints are enforced via `PRAGMA foreign_keys = ON` in the Coach module where relational integrity matters (the Coach `DbAccessor` is constructed with `foreign_keys=True`). Both the shared `db.get_db` (used directly and through each module's `DbAccessor`) and Coach MCP configure `PRAGMA busy_timeout = 5000` (5 seconds) to handle concurrent database access gracefully instead of immediately throwing `SQLITE_BUSY`.

**Uvicorn** runs the ASGI application. The server control script (`bin/server.sh`) manages the process via PID files and port detection.

### Frontend

**Preact** (10.19.3) with **Signals** for reactive state management. Components are written using **HTM** tagged template literals, eliminating the need for JSX and any build tooling.

The six runtime libraries (Preact, Preact Hooks, Signals, HTM, LocalForage, marked) are **vendored same-origin** under `public/js/vendor/` rather than loaded from a CDN, so the offline PWA has no third-party runtime dependency and the service-worker install can never fail on an unreachable CDN. The import map in `index.html` maps the bare specifiers to those files. `preact/hooks` and `@preact/signals` import the bare `preact` specifier, which the import map resolves to the single vendored `preact.js` — preserving the one-preact-instance invariant they require. See `public/js/vendor/README.md` for provenance and how to regenerate/upgrade.

Each module's `initializeStore()` is **idempotent** — switching tabs remounts the view but never re-runs the full store load + sync; the `SyncScheduler` started on first init keeps that module synced thereafter.

Each module follows a consistent pattern:
- `View.js` - Root component with initialization logic
- `store.js` - Preact Signals state (reactive variables and computed values)
- `components/` - UI components
- `utils.js` - Helper functions

**LocalForage** provides persistent client-side storage backed by IndexedDB. Journal and Coach modules store all data locally and sync to the server, enabling full offline operation.

**Service Worker** (`sw.js`) and **PWA Manifest** enable installation on mobile devices and offline access to the shell. The SW serves the app shell network-first with a cache fallback, and `/api/*` network-only (LocalForage owns offline data). Its precache list (`APP_SHELL_URLS`) is **injected at serve time** by `server._app_shell_urls()`, which walks `public/` for every JS module (vendored libraries included) plus the shell assets — so a newly added component or library is precached automatically with no hand-maintained list to drift. `$SERVER_VERSION$` (derived from the committed build stamp) ties the cache lifetime to the build. Cache names are **app-prefixed** (`wellness-<version>`): Cache Storage is origin-global and the same origin hosts the Share app, so activation deletes only stale Wellness caches and legacy unprefixed names while preserving known foreign prefixes (`share-`) — the old delete-everything-but-mine cleanup wiped the sibling app's offline cache on every deploy.

### MCP Servers

Three **FastMCP** servers expose wellness data to LLMs:

- **Journal MCP** - Strictly read-only. Opens SQLite in read-only mode (`?mode=ro`). Validates all queries to ensure only SELECT/WITH statements run. Auto-applies row limits. Exposes `get_schedule_adherence`, which computes schedule adherence server-side (in Python, over the canonical `schedule_json` / `polarity` / `target_json` columns): per tracker over a window it counts scheduled vs. logged/done days and reports a per-polarity metric (`adherence` / `avoidance` / `coverage`). When a tracker has a **target** in effect on a day, "done" for that day is whether the day's *value* meets the effective-dated target (not the `completed` checkbox — this fixes the accumulator undercount, where value logging never sets the checkbox); the result then adds `target` (echoed as of window end), `target_met_days`, `target_partial_days` (both targeted-day-only), and `blended_met_days` — the per-polarity rate's numerator, which on days *before* a target took effect falls back to that day's untargeted criterion (positive → checkbox, negative → no-entry avoided), so a window spanning the target's introduction isn't misread as failed. Weekly Trends buckets display `blended_met_days` for the same reason. **No-entry rule:** a scheduled day with no entry counts as *met* for negative-polarity trackers (absence = avoided) and *missed* for positive/neutral. "No entry" here is the emptiness rule above — `entry_present`, not row existence — so a row an uncheck emptied restores the avoided verdict. Non-numeric values (a tracker converted from/to type `note` shares the `entries.value` column) coerce to "no usable value" → *missed*, mirrored in the client twin (`_coerce_numeric` / `coerceNumericValue` — a raw NaN comparison silently read as in-range). An un-normalized legacy weekly tracker (`schedule_json` NULL, `meta_json` `frequency`/`weeklyDay`) is judged weekly via the same fallback the client uses, not daily. The default window is `days` calendar days inclusive of both ends (days=7 → today + 6 prior, matching the PWA dot row); a tracker whose entries all precede the window is still reported (an abandoned habit at 0% is signal), while never-used / first-active-after-window trackers are omitted. `get_journal_summary` stays entries-based — completion and adherence are deliberately separate — but its entry counts (`total_entries`, `active_days`, per-category and per-tracker counts) go through the emptiness rule: an emptied row is not an entry anywhere the tool counts. The `completed = 1` numerator is unchanged by construction, so `completion_rate_percent` reads against *present* entries — a dataset with retracted rows reports a (correctly) higher rate than it did before the rule (pinned by `test_get_journal_summary_ignores_emptied_rows`).
- **Coach MCP** - Read-only for queries and logs. Write access for workout plan management (creating/updating/deleting/moving plans). Deleting a plan is guarded: plans with workout logs attached cannot be deleted, preserving training history integrity. Rescheduling is a single atomic tool, `move_workout_plan(from_date, to_date, swap)` — the session row moves with its identity and children intact (never delete-and-recreate), the vacated date gets a sync tombstone, the destination sheds any stale one, and `swap=true` exchanges two days' plans without tombstoning either. Its worked-plan guard is deliberately narrower than delete's date-based one: only a log *belonging to the plan* (session-linked, or with exercise rows referencing its planned exercises) pins it — an off-plan extra-Zone-2 log is a resident of the date, not the plan, and never blocks a move. Uses a mode-switching connection manager. Workout logs include pre/post workout stats (readiness metrics, recovery data) when available.
- **HR MCP** - Read-only, five tools over captured heart-rate sessions: `list_sessions`, `get_session_report`, `get_latest_session_report`, `get_aligned_timeseries` (compact HR buckets, the fallback for reading a session's shape yourself), and `get_vo2_summary` (a planned interval structure matched against detected bouts — **for unguided captures only**; a guided one has its structure recorded, so that tool returns the recorded reading and omits `vo2` entirely). **A capture is named by its session id, never by a clock — no tool accepts a time window** (the analysis contract under §HR); every per-session tool takes that id, with `get_latest_session_report` the one selector that picks its own. The listing carries `guided` on every row plus a `guided_exercises` entry per recorded ride, each per-session tool takes an optional `exercise_key` to choose between two rides in one capture — returning `{needs_exercise_key, guided_exercises}` rather than guessing when several exist and none is named — and every analysis result carries a `structure` block naming its authority. A guided session's analysis window is the ride itself; `get_aligned_timeseries`'s `whole_capture=true` is the one way to see outside it. The server instructions and the tool docstrings together are the analysis LLM's manual for the surface: the instructions state the two-case rule and the never-cross-check rule in full (misalignment with any watch-side activity time is normal and never worth reporting), and each tool restates both in one line beside what its own result says about them, because a tool description is read on its own. **Results are lean by default** — an hour-long session's full form exceeded the MCP tool-result limit, so the standard shapes carry the core the analysis actually reads: the HR curve plus `set_events`, the offset-aligned set-completion markers captured during the workout (present in both the report and the timeseries, cropped with the analysis window, optional identity fields omitted-never-null). The RR-quality detail is opt-in: `include_windows=true` restores the report's per-window DFA array (~85% of its bytes; the quality block's trusted/total counts summarize it), and `include_quality=true` restores the timeseries' full rows (RR coverage, artifact fraction, beat counts — roughly 3× the size); `get_vo2_summary`'s embedded fallback series is always lean. The package contains **no SQL at all** — every read delegates to `hr_analysis.db`, so an MCP report and a `python -m hr_analysis` report of the same session agree by construction, and read-only becomes a *structural* property of the code rather than a promise: the connections are the shared `mode=ro` accessor's, so nothing here can write `hr.db` or create one. Two tests pin that shape — an AST guard asserting no module in the package imports sqlite3 or calls a connection method, and a hash check that the database file is byte-identical after every tool has run. Unlike coach/journal it **starts without its database**: HR history starts empty by design and `hr.db` appears only when the first capture batch is accepted, so absence is reported per call (the same sentence the CLI prints) instead of the server refusing to launch — an existing path that is not a file stays a hard configuration error. The listing's guided-ness comes from **one** guide-events query for the whole page, not one per row. `flags.analysis_window_uncertain` on the report shape is always `false` — a dead field kept for wire compatibility with existing consumers.

**Tool docstring contract.** FastMCP builds a tool's client-visible description from the docstring text above its first structured section, and each `Args:` entry becomes that parameter's schema description; any other section (`Returns:`, `Example:`, `Note:` ...) is dropped, so the model never sees it. Every tool docstring therefore keeps all it has to say above `Args:` (terse lines and flush-left `- ` bullets, the result shape included), ends with `Args:` (omitted for a parameterless tool), has no other section, never puts an indented line directly under a line ending in a colon (the parser can read that as a section, and does once `Args:` is present, cutting the description there), and never annotates a parameter name in parentheses (`limit (int, max 100):`; the parser drops the annotation). `test/test_mcp_tool_descriptions.py` pins it per tool, through the public API, on whatever FastMCP is installed: description equals the docstring minus its trailing `Args:`, nothing follows `Args:`, every `Args:` entry names a real parameter and its whole text is that parameter's schema description, every parameter is described, and every description leads with `WHEN TO USE:`.

**Server instructions contract.** Each server passes a module-level `INSTRUCTIONS` string to `FastMCP(..., instructions=INSTRUCTIONS)`: what the server holds and when to reach for its tools, in the words a model would search for, then the standing rules that hold for every tool on that server (terse lines and flush-left `- ` bullets). The client is Claude Code, which loads MCP tools through tool search: at session start the model gets only the tool names and each server's instructions, and a tool's description arrives only when that one tool is loaded. A standing rule therefore lives in full in the instructions, and a fact about one tool stays on that tool. Claude Code also cuts both, and the model sees only the text before the cut: server instructions at 4,096 characters, a description loaded through tool search at 16,384 (every description at 2,048 before v2.1.295). The contract keeps every server's instructions non-empty and at most 4,096 characters and every tool description at most 2,048, the stricter cut. `test/test_mcp_tool_descriptions.py` pins it: the instructions are read the way a client reads them, from the `InitializeResult` of an in-memory `fastmcp.Client` handshake (`test/mcp_tools.py`); every description's length is checked; and for HR the instructions must carry both standing rules in full while each of the five descriptions carries its one-line form of each. A resource named in the instructions is written exactly as the server lists it, trailing slash included (FastMCP normalizes `file://x` to `file://x/`, and Claude Code's resource reader rejects the bare form), and the same test holds every named `file://` URI to the server's resource listing.

All three run over stdio transport when invoked by Claude Code CLI. They can also be configured for HTTP/SSE transport (default ports 8000 journal, 8002 coach, 8004 HR).

### Analysis Pipeline

The Analysis module bridges the web app with Claude Code CLI:

1. Pre-configured query templates define the prompt and allowed MCP tools
2. `asyncio.create_subprocess_exec` launches `claude -p` with `--verbose --output-format stream-json --model sonnet`
3. The CLI runs in a configurable working directory where MCP servers are configured
4. Output is parsed from the stream-json format; the final result object contains both the response text and execution metadata
5. CLI metadata (`duration_ms`, `duration_api_ms`, `num_turns`, `total_cost_usd`, `mcp_servers`) is stored alongside the report in `analysis.db`
6. The full stream is saved to `.wellness/data/last_stream.jsonl` for debugging
7. Queries time out after 180 seconds by default; a query can register its own `timeout` (the built-in weekly review uses 400s)

Default allowed tools for analysis queries: `mcp__journal-localdb__*`, `mcp__coach-localdb__*`, `mcp__garmy-localdb__*`, `Read`, `Glob`, `Grep`. Individual queries can grant additional tools via `extra_allowed_tools`.

#### Status marker vocabulary

A report body serves judgment as **data**: three neutral tokens, each client rendering them in its own notation — the same split the query `icon` field uses. The built-in query prompts state the tokens as an output contract (`_STATUS_CONTRACT` in `analysis_queries.py`); custom queries in `user_queries.py` should say the same thing if they ask for statuses at all.

| Token | Meaning | PWA renders | Android renders |
|-------|---------|-------------|-----------------|
| `[ok]` | On plan / in range | ✅ | Filled ink dot + mono `OK` |
| `[watch]` | Worth attention, no action yet | 🟡 | Half ink dot + mono `WATCH` |
| `[act]` | Needs action now | 🔴 | Open ink dot + mono `!` + mono `ACT` |

**Read-time normalization.** The coloured emoji in existing reports are the model's own house style — no prompt in this repo ever asked for them — so the tokens are a vocabulary being *created*, and every report written before it existed still has to render. `normalize_status_markers()` rewrites the legacy forms into tokens in the two endpoints that serve a body (`GET /reports/{id}` and `GET /reports/pending`); `GET /reports` projects the body out and is unaffected. The rewrite is **read-time only** — the stored row keeps exactly what the CLI wrote, so nothing is destroyed and the mapping stays revisable — and it doubles as the fallback for a model that ignores the output contract.

What it recognizes: ✅ → `[ok]`, 🟡 and ⚠️ → `[watch]`, 🔴 → `[act]`, each optionally paired (in either order) with the word saying the same thing again — `OK|RED|YELLOW|GREEN|PASS|FAIL`, case-insensitive, word-boundary protected so `OKAY` and `REDACTED` survive. The emoji decides the token; a bare word with no emoji beside it is prose and is left alone. Everything else passes through verbatim: a plain `✓` (the second most common marker in the corpus, and already monochrome — it needs no fix), 🚩/🔼, and the 🟢/❌ that no report has ever contained. Most report bodies carry no marker at all, and pass through untouched.

Both clients keep a **legacy path** regardless, because report bodies are cached on-device (PWA LocalForage, Android `payload_cache`): after a deploy every device keeps serving itself pre-change markdown out of its own cache, which never passes through the server again. The PWA collapses the emoji/word pair to the emoji; Android maps the same pair onto the same status node the tokens produce. An unrecognized token renders as its own literal text on both clients — a reader can still read `[flag]`.

**Accepted tradeoff — code spans.** Normalization (and the PWA's expansion) is raw-text substitution, blind to markdown structure; Android's mapper is AST-aware and deliberately never reads a status out of a code span. A marker-shaped string *quoted as code* in a report therefore renders differently per client (the PWA shows a code-styled emoji, Android the literal token text). Accepted 2026-08-19: the case has never appeared in the corpus, degradation is readable on both clients, and respecting span boundaries server-side would mean parsing markdown on the server for no observed benefit.

### Custom Analysis Queries

Analysis queries are split into two files in `src/modules/`:

- **`analysis_queries.py`** - Generic queries safe for version control (post-workout, pre-workout, weekly review)
- **`user_queries.py`** - Personal queries that may contain sensitive data (gitignored)

User queries are loaded first and merged with the built-in queries. To add custom queries, copy the example file and edit:

```bash
cp src/modules/user_queries.example.py src/modules/user_queries.py
```

Each query is a dict with these fields:

| Field | Required | Description |
|-------|----------|-------------|
| `id` | yes | Unique identifier, used in API calls |
| `label` | yes | Display name shown in the UI |
| `description` | yes | Short description shown below the label |
| `prompt_template` | yes | The prompt sent to Claude Code CLI |
| `icon` | no | Icon name rendered on the query card. Known names: `dumbbell`, `zap`, `calendar`, `heart-pulse`, `trending-up`. Unknown or omitted values fall back to a neutral document glyph. |
| `accepts_location` | no | If `true`, the UI shows a location input field |
| `extra_allowed_tools` | no | Additional tools beyond the defaults (e.g., `["WebSearch", "WebFetch"]`) |
| `timeout` | no | Per-query timeout in seconds (default 180) |

Two template variables are available in `prompt_template`:

- `{arguments}` - Replaced with the user-provided location/arguments, or `"(none)"`
- `{current_time}` - Replaced with the current date and time string

Example custom query:

```python
QUERIES = [
    {
        "id": "migraine_check",
        "label": "Migraine Risk Check",
        "description": "Assess migraine triggers for today or tomorrow",
        "accepts_location": True,
        "extra_allowed_tools": ["WebSearch", "WebFetch"],
        "prompt_template": (
            "Run a migraine trigger check.\n\n"
            "**Arguments:** {arguments}\n"
            "**Current time:** {current_time}\n\n"
            "Use Journal MCP for supplement and symptom data, "
            "Coach MCP for workout schedule, "
            "and WebFetch for barometric pressure from NOAA.\n\n"
            "Evaluate triggers and report risk level."
        ),
    },
]
```

Custom queries appear in the Analysis UI alongside built-in queries. The server must be restarted after adding or modifying queries.

### Assistant Pipeline & CLI Adapters

Assistant executes each conversational turn against the coaching source
workspace `llm_dir` (resolved in order: `ASSISTANT_LLM_DIR` env var >
`ANALYSIS_LLM_DIR` env var > `.llm-dir` file in project root > parent directory
of `wellness/`), using the per-provider subprocess working directory in the
table below (`<data_dir>/agy_workspace` for `agy`; `llm_dir` for `claude` and
`codex`) behind a pluggable three-CLI adapter (`src/modules/assistant_cli.py`):

| Provider | Binary resolution | `action == "message"` invocation (via `assistant_gate.py`) | `action == "apply"` invocation (via `assistant_gate.py`) | Prompt transport |
|---|---|---|---|---|
| `agy` *(default)* | `ASSISTANT_AGY_BIN` > `PATH` > `~/.local/bin/agy` (`HOME=<data_dir>/agy_home`, `cwd=<data_dir>/agy_workspace`) | `agy [--conversation=SID] --output-format=stream-json --settings=<ro_settings_json> [--model=M] --print=<prompt>` (no `--dangerously-skip-permissions`; isolated `agy_home` + `.git`-ceilinged `agy_workspace` generated from `VETTED_MCP_SERVERS`, excluding ambient discovery) | `agy [--conversation=SID] --mode=accept-edits --output-format=stream-json --settings=<apply_settings_json> [--model=M] --print=<prompt>` (same isolated `agy_home` + `agy_workspace`; syncs changed `*.md` plan files back to `llm_dir` iff `cli_succeeded == True`) | `argv` (`--print=<prompt>`, `stdin=DEVNULL`; total composed `--print=...` UTF-8 bytes validated `<= 96 KiB` after `request_dedup` check) |
| `claude` | `ASSISTANT_CLAUDE_BIN` > `PATH` > `~/.local/bin/claude` (`CLAUDECODE=""`) | `claude -p [--resume SID] --verbose --output-format stream-json --strict-mcp-config --mcp-config <data_dir>/assistant_mcp_config.json --settings '{"disableAllHooks":true,"allowManagedHooksOnly":false}' --permission-mode dontAsk --tools "Read,Glob,Grep,Skill" --allowedTools "Read,Glob,Grep,Skill,<vetted_mcp_tools>" [--model M]` | `claude -p [--resume SID] --verbose --output-format stream-json --strict-mcp-config --mcp-config <data_dir>/assistant_mcp_config.json --settings '{"disableAllHooks":true,"allowManagedHooksOnly":false}' --permission-mode acceptEdits --tools "Read,Glob,Grep,Skill,Edit,Write" --allowedTools "Read,Glob,Grep,Skill,Edit,Write,<vetted_mcp_tools>" [--model M]` | `stdin` (UTF-8 bytes + EOF; `cwd=llm_dir`) |
| `codex` | `ASSISTANT_CODEX_BIN` > `PATH` > `~/.local/bin/codex` | Turn 1: `codex exec --json --skip-git-repo-check --ignore-user-config --ignore-rules -c 'web_search="disabled"' -c 'mcp_servers=<vetted_toml>' -c 'sandbox_mode="read-only"' -c 'approval_policy="never"' -C <llm_dir> [-m M] -`; Turn 2+: `codex exec resume --json --skip-git-repo-check --ignore-user-config --ignore-rules -c 'web_search="disabled"' -c 'mcp_servers=<vetted_toml>' -c 'sandbox_mode="read-only"' -c 'approval_policy="never"' [-m M] <sid> -` | Turn 1: `codex exec --json --skip-git-repo-check --ignore-user-config --ignore-rules -c 'web_search="disabled"' -c 'mcp_servers=<vetted_toml>' -c 'sandbox_mode="workspace-write"' -c 'approval_policy="never"' -C <llm_dir> [-m M] -`; Turn 2+: `codex exec resume --json --skip-git-repo-check --ignore-user-config --ignore-rules -c 'web_search="disabled"' -c 'mcp_servers=<vetted_toml>' -c 'sandbox_mode="workspace-write"' -c 'approval_policy="never"' [-m M] <sid> -` | `stdin` (UTF-8 bytes + EOF; `cwd=llm_dir`) |

**Stream & subprocess mechanics (verified against installed CLIs):**
- `subprocess.Popen([sys.executable, "-I", str(GATE_SCRIPT_PATH), ...], start_new_session=True, pass_fds=(gate_r, status_w), close_fds=True)` (with `-I` running `assistant_gate` in isolated mode ignoring `PYTHON*`, `cwd`, and user site-packages while forwarding any CLI `PYTHONPATH` via `WELLNESS_GATE_CLEAN_PYTHONPATH`, child-side `gate_r` and `status_w` closed immediately in the parent after `Popen`, raw `O_NONBLOCK` `stdin` detached immediately while `BufferedWriter` is empty, and all four fds closed after joining `inflight_spawn_future` on failure; `stdout`/`stderr` pipes wrapped in `asyncio` `StreamReader`s with `limit=4 * 1024 * 1024`) pauses `assistant_gate` before CLI launch until `(runner_pgid, runner_birth_id, runner_boot_id)` is independently verified against `proc.pid` and durable on **every** turn, and keeps `proc` unreaped by `asyncio` child watchers until `run_attempt` completes group signalling. Any `(ValueError, asyncio.LimitOverrunError, UnicodeDecodeError)` raised while reading NDJSON frames is caught inside `run_attempt`, terminates the process group, and settles the attempt as `failed` (`"CLI emitted an oversized or invalid stream frame"`). Blank lines and unrecognized event types are ignored; malformed JSON lines are logged (truncated) and skipped unless no valid terminal result event arrives.
- **Enforced `turn_timeout_sec`, joined preflight workers, pipe-independent leader-exit observation (`status_r` / `status_w`), & `cli_succeeded` latch:** workspace path resolution, pre-release gate setup (`inflight_preflight_future = loop.run_in_executor(None, preflight_fn)` raced only via `asyncio.shield` proxy so `inflight_preflight_future` itself is never cancelled), and the entire CLI streaming phase run inside `asyncio.timeout(config.turn_timeout_sec)` (default `360s`; `TimeoutError` before `cli_succeeded` sets `abort_preflight.set()` and settles as `'failed'` — or `'cancelled'` if `state.cancel_requested` — through the normal `finally:` teardown outside the expired timeout scope, which awaits `asyncio.shield(inflight_preflight_future)` until the worker thread returns before releasing the slot). Parent owns `status_r`; `assistant_gate` exclusively owns `status_w` (`close_fds=True` on CLI child launch so neither the CLI nor descendants inherit `status_w`) and writes `{"event": "cli_exit", "cli_returncode": rc}` + closes `status_w` immediately when the direct CLI child exits. `status_r` starts reading alongside the `stdout` parser before `gate_w` release, and **`state.cancel_event.wait()` is raced against preflight and all three streaming waits** (the main `stdout.readline()`/`status_r` loop, the post-terminal-frame `2s` `status_r` wait, and the post-early-exit `250ms` `stdout.readline()` drain): `cli_succeeded = True` is latched **only** when **both** a valid successful terminal result event **and** `cli_returncode == 0` have arrived while `not state.cancel_event.is_set()`, after which `run_attempt` drives subreaper `assistant_gate` (`SIGTERM`, keeping `assistant_gate` alive through its `pidfd` `SIGKILL` drain and `<attempt_id>.drained` publication) → zombie `SIGKILL` sweep → `await asyncio.to_thread(proc.wait)` → `VERIFIED_GONE` + `<attempt_id>.drained` verification before bounded `1s` pipe/stderr joins, `agy` sync-back, and supervised receipt finalization.
- For `stdin`-fed providers (`claude`, `codex`), non-blocking raw-FD `stdin` writing (`loop.add_writer` + raw `os.close(fd)`) and a chunked `stderr` reader (retaining a rolling `16 KiB` tail buffer so unbounded `stderr` never exhausts memory) run as concurrent tasks alongside the `stdout.readline()` loop, catching `(BrokenPipeError, ConnectionResetError, OSError)` on `stdin`.
- **Normalized NDJSON events per provider:**
  - `agy`: `event == "init"` → `conversation_id`; `event == "step_update"` (`step_type == "tool"`, `state == "ACTIVE"`) → `progress_step` from `tool_name` / `tool_info.parameters`; `event == "result"` → requires `result.status == "SUCCESS"` (else raises `RuntimeError(result.error)`), yields `result.response` and `usage` / `duration_seconds` / `num_turns`.
  - `claude`: `session_id` from `type == "system"` (`subtype == "init"`); `progress_step` from `type == "assistant"` `tool_use` content blocks; `type == "result"` → requires `not is_error` (else raises `RuntimeError`), yields `result` and metadata (`duration_ms`, `duration_api_ms`, `num_turns`, `total_cost_usd`, `mcp_servers`).
  - `codex`: `thread_id` from `type == "thread.started"`; `progress_step` from `type == "item.started"` (`mcp_tool_call` / `command_execution`); tracks `item.text` across `type == "item.completed"` (`item.type == "agent_message"`) — taking the final `agent_message` emitted prior to `type == "turn.completed"` (`type in ("turn.failed", "error")` or zero `agent_message` items raises `RuntimeError`).

**Prompt contracts, proposals, retries, and forks:**

1. **Turn-1 `<assistant_contract>` & per-turn clock header:**
   - **Device-local clock on every turn:** Turn 1 embeds `today` (`YYYY-MM-DD`, weekday) and current local time in `<assistant_contract>` from `request.state.client_zone` (`ClientClockMiddleware` via Android's `X-Client-Zone` / `X-Client-Offset-Min`, falling back to server local zone); resumed `action == "message"` turns prepend `<turn_context>Current local time: …</turn_context>` while `action == "apply"` preserves the resolved dates of the open proposal. Instructs the model to pass explicit `YYYY-MM-DD` date bounds to MCP tools (`get_workout_plan`, `get_workout_logs`) rather than relying on server-date defaults. If the client supplied `sync_note`, it is appended to `<turn_context>`.
   - **Uniform propose-before-write & proposal retention:** forbids calling Coach MCP write tools or modifying files in `llm_dir` during `action == "message"` turns (enforced mechanically above). Requires inspecting relevant plans, logs, and `llm_dir` plan/context files (`plans/*.md`) first, stating the exact proposed changes, and ending any response that has concrete writes awaiting confirmation with a blank line followed by unindented `[proposal]` at column 0 on its own final line — **including** when answering a follow-up question or revising options while a proposal remains unapplied, so `open_proposal_message_id` advances to the latest response.
   - **Coaching safety rules:** (a) whole-plan `set_workout_plan` / `ingest_training_program` / `delete_workout_plan` refuse any date with a `workout_session_logs` row, while `move_workout_plan` refuses only **plan-linked** logs (off-plan `extra_zone2` logs do not block moves); (b) on dates with logged sets, **never** rename (`update_exercise(name=...)`), `remove_exercise`, or `remove_block` an exercise that already has logged sets (`remove_exercise`/`remove_block` intentionally remain unguarded in `coach_mcp` per §Editing plans in place above, so preserving logged exercises is an Assistant policy: cap `target_sets` on the partially-completed exercise to completed sets and `add_exercise` a distinct key for remaining sets); (c) workout moves are strictly **single-workout moves** (no multi-day cascades): verify that `from_date` has an unworked scheduled plan (no plan-linked logs) and that `to_date` is free (no scheduled workout plan), proposing a single `move_workout_plan(from_date, to_date)` call (if `to_date` already has a workout plan, report the conflict and ask how to proceed rather than cascading subsequent days; pass `swap=true` only when the user explicitly asks to swap two days); (d) on `Apply`, keep `coach.db` and `llm_dir` markdown plan files (`plans/*.md`) consistent.
   - **Status marker contract:** same `[ok]` / `[watch]` / `[act]` vocabulary as Analysis.
   - **Format block:** the contract ends with a short `Format` block for a reply rendered as Markdown on a phone: the verdict in the first line as one sentence; then `##` sections with short titles, `###` only inside a long section; short bullets, one idea each, with status markers at the start of the line; tables only for numeric comparisons, at most three short columns; no code blocks, no links, no closing summary. It is part of `<assistant_contract>`, so it goes wherever the contract is built: a new Turn 1, a Turn-1 retry and every fork (a forked Apply and a recover fork included). Resumed turns and their retries rely on the session and carry no format instruction of their own.
2. **CommonMark AST `[proposal]` detection & stripping (`markdown-it-py`):** on `completed` turns, the server normalizes `\r\n` / `\r` → `\n`, finds the final non-blank line index `last_idx`, and parses the document with `MarkdownIt("commonmark").parse(norm)` (`markdown-it-py`, pinned at `4.2.0` in `constraints.txt` and added as a direct dependency in `requirements.txt` alongside `assistant`). The trailing `[proposal]` token is accepted and stripped (along with one preceding blank separator line) **iff**:
   1. `lines[last_idx].rstrip(" \t").lower() == "[proposal]"` (unindented column 0),
   2. `last_idx == 0 or lines[last_idx - 1].strip() == ""` (preceded by start-of-document or a blank line), and
   3. The parsed CommonMark token stream contains a **top-level (`level == 0`) `paragraph_open` token whose source line `.map` is `[last_idx, last_idx + 1]`** (and is the final block in the document) — guaranteeing full CommonMark §4/§5 compliance across fenced code blocks, Types 1–7 HTML blocks (including `# Heading\n<x>\n\`\`\`\n\n[proposal]` and `<div>\n\`\`\`\n\n[proposal]`), nested lists, and blockquotes!
   When accepted, `threads.open_proposal_message_id` is set to this assistant `message.id` (`NULL` otherwise). Unit tests cover both positive (`Simple\n\n[proposal]`, `<div>\n\`\`\`\n\n[proposal]`, `# Heading\n<x>\n\`\`\`\n\n[proposal]`, backtick info-string with `` ` ``, tab-suffixed fence closer) and negative (`<!--\n\n[proposal]`, `<script>\n\n[proposal]`, unclosed fence, indented list item `- item\n\n  [proposal]`, blockquote `> quote\n[proposal]`) fixtures.
3. **`Apply` turn (`action == "apply"`):** requires `proposal_message_id == threads.open_proposal_message_id` (`409 stale_proposal` on mismatch), snapshots the full resolved proposal markdown + its turn's date context into `messages.proposal_snapshot_text` (and records `consumed_proposal_id = proposal_message_id`), and clears `open_proposal_message_id = NULL` on admission. Empty `message` sends `"Confirmed: apply the proposed changes to the Coach workout plan and any relevant plan markdown files now, then summarize what was updated."` (`display_text = "Apply proposed changes"`); non-empty `message` appends `"Apply with these adjustments:\n<message>"` (`display_text = "Apply: <message>"`).
4. **Attempt-bound `Retry` (`POST /threads/{id}/retry`):** requires `expected_attempt_id` matching the thread's latest assistant message's `attempt_id` (`409 attempt_mismatch` if another client already retried or advanced the thread), atomically increments `attempt_num`, mints a new `attempt_id` and `started_at`, and resets that assistant row (`status IN ('failed', 'cancelled')`) to `pending`. **Every** retry with `action == "apply"` (using `proposal_snapshot_text` so proposal dates stay frozen even across timezone changes or source-thread deletion!) **or** `ordinal >= 3`, and every retry of a fork's Turn 1 (a Turn 1 whose row has decodable stored `prior_pairs_json`, including `[]`; prompt text alone never marks a fork for this rule), injects the state-inspection guard instructing the CLI to inspect current `coach.db` plans and `llm_dir` files before applying remaining changes. Turn 1 (`ordinal == 1`) re-runs from scratch (`provider_session_id` is `NULL`); Turn 2+ (`ordinal >= 3`) resumes `provider_session_id` with the turn's original `action`. To **revise** rather than re-execute a failed `Apply` on a resumable thread, the user sends a normal read-only `action == "message"` turn (or `fork` with `action == "message"`).
5. **Cross-provider `Fork` (`POST /threads/{id}/fork`):** creates a new thread (`forked_from_id = id`) on the chosen `provider`/`model` across three explicit modes:
   - `action == "recover"`: requires `expected_attempt_id` matching the source thread's latest assistant message (`status IN ('failed', 'cancelled')`, else `409 attempt_mismatch` / `invalid_retry_state`). Copies completed prior pairs + state-inspection guard + the failed turn's original user intent and self-contained `proposal_snapshot_text` (persisted onto the new child's `messages.proposal_snapshot_text` at admission so later deletion of the source thread never breaks child retries!), running with write permissions iff the failed turn had `action == "apply"`.
   - `action == "apply"` (source thread has `open_proposal_message_id == proposal_message_id`): copies completed turns + self-contained `proposal_snapshot_text` onto the child turn + state-inspection guard + the `Apply` instruction (plus optional adjustment `message`), clearing `open_proposal_message_id` on the source thread on admission.
   - `action == "message"`: copies completed turns + state-inspection guard + requires non-blank `message` (continuing or revising on another provider in read-only proposal mode).
   - **Speculative `96 KiB` total argv preparation with `request_dedup`-first precedence:** full `--print=<prompt>` composition and byte measurement run speculatively before `BEGIN IMMEDIATE` (`assistant.json` templates are also validated for NULs and size on load), **deferring** any `404`/`409`/`422` error until `request_dedup` misses as statement 1 inside `BEGIN IMMEDIATE` — so a lost `201` replayed after proposal consumption or source-thread deletion always returns its stored `201` receipt! When `request_dedup` misses, any deferred error is raised immediately, and mutable source-thread state (`open_proposal_message_id`, `expected_attempt_id`, `resumable`, transcript tail) is re-verified inside `BEGIN IMMEDIATE` (recomputing and re-checking the `98,304` UTF-8 byte ceiling if changed). Historical `/fork` context is trimmed newest-first (`proposal_snapshot_text` is treated as mandatory untrimmed payload on `Apply`/`recover` so approved proposal targets are never truncated!); if mandatory content exceeds `98,304` UTF-8 bytes, the endpoint rolls back and returns `422 validation_error` without creating a DB row.

**Configuration & custom starters (`$XDG_CONFIG_HOME/wellness/assistant.json`):**

Per `docs/conventions/web-service.md`, runtime settings and personal starter
overrides live outside the repository in `$XDG_CONFIG_HOME/wellness/assistant.json`
(default `~/.config/wellness/assistant.json`, overridable via
`ASSISTANT_CONFIG_PATH` in tests; absent file uses built-in defaults):

```json
{
  "default_provider": "agy",
  "turn_timeout_sec": 360,
  "external_mcp_servers": {},
  "providers": {
    "agy": {
      "default_model": "gemini-4-carbon-medium"
    },
    "claude": {
      "default_model": "fable",
      "models": ["fable", "opus", "sonnet"]
    },
    "codex": {}
  },
  "starters": []
}
```

**Model lists.** Each provider's list is the first of these that exists:

1. `providers.<id>.models` in `assistant.json`. Writing it pins the list.
2. The list the CLI reports (`src/modules/assistant_models.py`), for Codex and
   agy only:
   - Codex: `codex debug models` prints JSON `{"models": [...]}`. The list is
     the `slug` of every entry with `visibility == "list"`, ordered by
     `priority`.
   - agy: `agy models` prints one `id<TAB>label` line per model. The list is
     every id that starts with `gemini-` and ends in `-medium`, in the CLI's
     order (owner, 2026-12-08: Gemini family only, medium effort only; the
     Anthropic models agy also serves are left out).
3. The built-in fallback: Claude `fable`, `opus`, `sonnet`; agy
   `gemini-4-carbon-medium`; Codex none. An empty list means the provider
   accepts any model name and a thread with no model runs the CLI's own
   default.

The default model is `providers.<id>.default_model` when set, and is put at the
head of a non-empty list that lacks it (an empty list stays empty). Otherwise
it is the built-in default (`fable`, `gemini-4-carbon-medium`) when the list
has it, else the list's first entry, and none when the list is empty. An
explicit `"default_model": null` means no default.

A listing runs the provider's resolved binary with the server's environment
(`HOME` from `ASSISTANT_AGY_SOURCE_HOME` for agy when that is set), stdin
closed, in `/`, and is killed with its process group after 10 seconds or when
the request waiting on it is cancelled. Reported ids are trimmed and
de-duplicated, and an id that is empty, starts with `-` or contains whitespace
or a non-printable character is dropped. A good list is kept in memory for 10
minutes per provider, counted from the end of the listing. A listing that
fails (non-zero exit, timeout, unparsable output, any unexpected error, or no
entry left after the filter) never fails the request: it keeps the last good
list and is tried again no sooner than 60 seconds later. Both listings run
concurrently, and concurrent requests share one run. Both run whether or not
`assistant.json` pins a list; the pin only decides which list is used.

`GET /config`, `POST /threads` and `POST /threads/{id}/fork` use the lists as
above, and a requested model outside a non-empty list is `422
validation_error`. A later turn or a retry of an existing thread runs the
thread's stored provider and model with no list check, so a thread keeps
working after its model leaves the list. The provider's binary must still be
there.

`GET /config` defines `available` as binary existence (`shutil.which` / fallback
path); workspace/auth/MCP errors surface as normal turn failures rather than
startup crashes. Built-in starters (`src/modules/assistant_starters.py`) ship
four generic workflows safe for version control: `move_workout`
(`requires_input: true` — single-workout move verifying `from_date` is unworked
and `to_date` is free, with no multi-day cascades), `edit_plan` (`requires_input: true`),
`workout_feedback` (`requires_input: false` — runs `garmy-localdb`'s synchronous
sync tool when available and explicitly reports the latest `sync_status.synced_at`
timestamp plus any sync failure/cooldown/unconfigured state so stale metrics are
never presented as current; matches `hr-localdb` `list_sessions` by `workout_date`
and disambiguates multi-ride captures via `exercise_key`; queries Coach
plan/logs + Garmin metrics + recent Journal entries), and `progression`
(`requires_input: false` — invokes the workspace's `progression` skill if
present, falling back to Coach history progression analysis when no skill is
installed, and proposes options ending with `[proposal]`). Entries in config
`starters` with matching `id` override built-in starters; new IDs prepend ahead
of built-ins.

## Testing

**Pytest** with `pytest-asyncio` for async test support. Tests are organized by module:

- **Unit tests** (`test/test_*.py`, `test/*/unit/`) — Isolated function and class tests (top-level files plus per-module `unit/` dirs)
- **Integration tests** (`test/integration/`, `test/*/integration/`) — API and cross-component tests with temp databases
- **E2E browser tests** (`test/e2e_browser/`) — Playwright tests that run against a real server with seeded databases, covering navigation, sync, offline behavior, and responsive layout
- **JS unit tests** (`test/js/`) — `node:test` suites for the pure client sync-logic modules; run with `node --test test/js/*.test.js`

### Personal-Data Guard (provenance, not voice)

This repo is **public**, and the app reads several private databases
(`~/.bodyspecy`, `~/.questy`, `~/.garmy`, plus `data/`). The failure mode is not
someone writing a diary entry into the source — it is a **fixture built by
pasting real rows**, which looks like ordinary test data. That happened
(c18008e / 50e98c2: two real DEXA scans verbatim, real lab draw dates), and a
voice-based review waved it through twice.

`bin/scan_personal_data.py` therefore checks *provenance*: it reads the real
databases at runtime, derives tokens too distinctive to be coincidence, and
fails if any appear in the repo.

| Class | Source | Rationale |
|-------|--------|-----------|
| Float ≥3 decimals | DEXA scans, Garmin daily metrics | A literal like `12.345678` cannot collide; matches both rounded **and truncated** spellings, since the real leak pasted a truncation |
| Event date | DEXA scan dates, lab report dates | Small, strongly identifying sets |
| Identity | Quest patient/specimen fields, tracker names | Direct identifiers |
| Free text ≥24 chars | Coach notes, lab notes | Long verbatim strings don't collide |

Contracts worth preserving:
- **Findings never print the matched value** — hook output and CI logs are not
  private. A finding carries class, source column, and a hash.
- **The allowlist stores hashes, not values** (`bin/scan_personal_data.allow`) —
  an allowlist of raw personal strings would be the leak itself. It is for
  generic words that happen to be tracker names ("Migraine" is also a coach
  feature), never for measured values.
- **Absent databases degrade to a skip**, so a fresh clone or another machine
  is not blocked; the gate test is then vacuous by design, not broken.
- Deliberate gaps: values under 3 decimals (they collide with everything), the
  445k-row `timeseries` table (skipped for speed), re-worded text, and
  `fixture-`-prefixed tracker names (the golden generators under
  `android/testdata/golden/` write fixture rows to the dev server, and
  `data/journal.db` *is* that server's store — matching them would flag the
  very fixtures the generator wrote).

Runs in two places: `githooks/pre-commit` scans the staged diff (~0.3s, first
so it fails fast), and `test/test_personal_data_scan.py` re-scans **all** tracked
files in the pre-push gate, so committed content is re-checked and not just
whatever a diff touched. `--rev <sha>` scans any historical tree.

Key testing patterns:
- Each test gets isolated temporary databases via fixtures
- `test_app` fixture creates a FastAPI app with temp DB paths
- `client` fixture wraps it in a `TestClient`
- Analysis tests mock the Claude CLI subprocess
- E2E tests start a real uvicorn server on a dynamic port with seeded journal and coach data
- Cross-module integration tests verify module discovery and coexistence
- **No test run may create a database in the real `data/`.** A session-scoped autouse guard in `test/conftest.py` snapshots `data/*.db` and fails the session if a new file appears (only *new* ones — a live dev server legitimately adds WAL sidecars to existing databases). Every app-construction path must therefore wire every module's DB-path env var, including the two that hand-list them outside the main fixture: `test/e2e_browser/conftest.py` and `test_app_lifecycle`'s subprocess env. Adding HR broke both in one day — each silently resolved the real `data/hr.db` — and the guard exists so the next new module fails loudly instead
- HR analysis tests live under `test/hr/analysis/`, **not** in a test package named `hr_analysis`: the conftest puts `src/` on `sys.path`, so a same-named test package would shadow the real one
