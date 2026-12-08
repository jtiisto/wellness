# Spec: Server-Driven Navigation Shell & Shared Markdown (v3.2)

Status: **APPROVED (v3.2 — Owner sign-off 2026-12-06; v3.1–v3.2 Codex M2 Round 1–2 folds)**

> **v3 (Codex Round 2 fold):** (1) `ShellModulesApi` calls `GET /api/modules?client=android` (server's legacy default `GET /api/modules` omits `"pwa": False` entries so pre-deploy cached PWA bundles never see `assistant`). (2) `hydrateBlocking()` fail-safe on timeout: `CachedModulesRead` distinguishes `Hit(ids)`, `AbsentOrCorrupt` (`first launch` → seeds `COMPILED_DEFAULT_MODULE_IDS`), and `null` (`2s` disk timeout → seeds `emptyList()` → `[TOOLS_DESTINATION]` until async recovery so a disabled tab can never flash on Frame 1). (3) **Graph start & backstack reconciliation:** `reconcileNavigation` updates `navController.graph.setStartDestination(destinations.first().route)`, purges saved stacks and live entries for disabled routes, and redirects `currentDestination` if disabled while preserving an enabled active tab. (4) `ScrollableNavigationBar` pins explicit single-node `clearAndSetSemantics` (`contentDescription = destination.label`, `selected`, `Role.Tab`, `CollectionItemInfo`), `CollectionInfo` on the `Row`, and layout/font-scale-aware `BringIntoViewRequester`.

> **v3.1 (Codex M2 Round 1 fold, `M2-01..08`):** (1) `CachedModulesRead` adds `ReadFailed` (transient DAO/SQLite read error) alongside `Hit` and `AbsentOrCorrupt`, and `ShellModulesStore` exposes `state: StateFlow<ShellModulesState>` (`ids: List<String>`, `isAuthoritative: Boolean`). (2) `refresh()` runs bounded async cache retry concurrently with live HTTP fetch. (3) `NavHost` uses a controller-scoped `remember(navController) { navController.createGraph(...) }` with `rememberUpdatedState` inside composable bodies, `reconcileNavigation` / `navigateToTopLevelTab` give every saved tab exclusive 1-to-1 single-tab ownership (`popBackStack(tab, inclusive = true, saveState = true)`), and both `StandardNavigationBar` and `ScrollableNavigationBar` expose single merged `Role.Tab` accessibility nodes.

> **v3.2 (Codex M2 Round 2 fold, `M2-R2-01..04`):** (1) `ShellModulesRepository` splits `fetchLivePayload()` (network + JSON decode only) from `persistCachedPayload(rawJson)` (leased Room `upsert`), so `ShellModulesStore` publishes validated live module IDs **before** awaiting bounded Room persistence — a wedged Room connection never blocks live HTTP recovery. (2) While `!shellState.isAuthoritative` (boot timeout / `ReadFailed`), `WellnessApp` retains `rememberNavController()` untouched and renders a selected `[Tools]` bar + standalone `ToolsScreen` directly so Frame 1 is never blank and tapping `Tools` during the fallback never overwrites the controller's restored active tab before authoritative recovery. (3) `reconcileNavigation` and `navigateToTopLevelTab` verify exact ordered live leaf shape (`[newStart]` via `currentRoute == newStart && previousRoute == null`, or `[newStart, targetRoute]` via `currentRoute == targetRoute && previousRoute == newStart` with no extra live routes) and peel any entries restored by legacy-alias `clearBackStack(disabledRoute)` calls before seating `[newStart]` / `[newStart, targetRoute]`.

## Goal

1. Replace the hardcoded destination list in `WellnessApp.kt` with a **server-driven tab bar** backed by `GET /api/modules?client=android`, cached in Room (`payload_cache`), with zero cold-start network stall:
   - `<= 5` total tabs (e.g. prod with `WELLNESS_DISABLED_MODULES=analysis` → `Journal · Coach · Trends · Assistant · Tools`): stock Material 3 `NavigationBar` with `selectionUnderline`.
   - `> 5` total tabs (e.g. dev with all 5 server tabs + `Tools` = 6): horizontally scrollable Logbook tab bar.
2. Lift the tested CommonMark + GFM-tables + `[ok]`/`[watch]`/`[act]` Markdown render model and Compose renderer (including heading helpers, non-composable `buildMarkdownAnnotatedString`, and nullable `parseMarkdown(String?)`) from `:feature:analysis` into `:core:ui` (`dev.jtiisto.wellness.core.ui.markdown`).

Wire authority: `docs/ARCHITECTURE.md` §§"The Two Clients", "Assistant". Visual & accessibility authority: `docs/conventions/logbook-design.md`, `docs/conventions/android.md`, and `android/specs/logbook-design-system.md`.

---

## API / Interface

### 1. `:core:ui` — Shared Markdown (`dev.jtiisto.wellness.core.ui.markdown`)

Lifted from `:feature:analysis/markdown/{ReportModel.kt, AnalysisMarkdown.kt}` and `:feature:analysis/ui/ReportBody.kt`:
- `MarkdownBlock`, `MarkdownInline`, `StatusLevel` (`OK`, `WATCH`, `ACT`).
- `parseMarkdown(source: String?): List<MarkdownBlock>` — returns `emptyList()` on `null`/blank; CommonMark 0.24.0 + GFM tables AST walker; raw HTML stays inert text (no WebView); recognizes `[ok]`/`[watch]`/`[act]` wire tokens plus legacy emoji+word pairs outside code spans.
- `@Composable fun MarkdownBody(blocks: List<MarkdownBlock>, modifier: Modifier = Modifier)` + pure JVM-testable `buildMarkdownAnnotatedString`.
- `:feature:analysis` delegates directly to `:core:ui`; `android/specs/analysis.md` carries a v2.3 note recording the move. The pass-through `ReportBody` wrapper left behind by the lift was deleted on 2026-12-08 (analysis.md v2.4); `ReportViewScreen` calls `MarkdownBody`.

### 2. `:core:data` — `shell/` vertical

```kotlin
@Serializable
data class EnabledModuleDto(
    val id: String,
    val name: String,
    val icon: String,
    val color: String,
)

sealed interface CachedModulesRead {
    data class Hit(val ids: List<String>) : CachedModulesRead
    data object AbsentOrCorrupt : CachedModulesRead
    data object ReadFailed : CachedModulesRead
}

data class FetchedModulesPayload(
    val ids: List<String>,
    val rawJson: String,
)

data class ShellModulesState(
    val ids: List<String>,
    val isAuthoritative: Boolean,
)
```

**`ShellModulesApi`**:
- `suspend fun modules(): String` (`GET /api/modules?client=android`, `Cache-Control: no-store`, `Pragma: no-cache`).

**`ShellModulesRepository`** (`payload_cache` module `"shell"`, key `"enabled_modules"`, **no Room migration**):
- `suspend fun readCachedIds(): CachedModulesRead`: reads `payload_cache("shell", "enabled_modules")`, decodes `List<EnabledModuleDto>`, returns `Hit(ids)`, `AbsentOrCorrupt` (absent row or corrupt JSON, logged via `DebugLog`), or `ReadFailed` (transient DAO/SQLite read error, logged via `DebugLog`, never throwing).
- `suspend fun fetchLivePayload(): FetchedModulesPayload`: calls `api.modules()`, decodes `List<EnabledModuleDto>` **before** returning, and returns `(ids, rawJson)` without waiting on Room.
- `suspend fun persistCachedPayload(rawJson: String)`: writes `rawJson` to `payload_cache("shell", "enabled_modules")` inside `session.withWriteLease { ... }` (logging failures via `DebugLog`).
- `suspend fun fetchLiveIds(): List<String>`: convenience wrapper calling `fetchLivePayload()` then `persistCachedPayload()`.

**`ShellModulesStore`** (Koin singleton):
- `COMPILED_DEFAULT_MODULE_IDS`: `listOf("journal", "coach", "analysis", "trends")` in Milestone 2; becomes `listOf("journal", "coach", "analysis", "trends", "assistant")` in Milestone 4 when `:feature:assistant` is added (matching `src/config.py`'s `MODULES` order).
- `fun hydrateBlocking()` (called in `bootWellness` after `ServerBootstrap.resolveBlocking()` succeeds, before first composition): runs `runBlocking { withTimeoutOrNull(2_000L) { withContext(Dispatchers.IO) { repository.readCachedIds() } } }`:
   - `Hit(ids)` → `ShellModulesState(ids, isAuthoritative = true)` (if `!hasLiveCommit`).
   - `AbsentOrCorrupt` (fresh install / corrupt cache) → `ShellModulesState(COMPILED_DEFAULT_MODULE_IDS, isAuthoritative = true)` (if `!hasLiveCommit`).
   - `null` (`2s` disk timeout) or `ReadFailed` → `ShellModulesState(emptyList(), isAuthoritative = false)` (`[TOOLS_DESTINATION]` fallback without flashing disabled tabs or purging restored stacks before recovery).
- `fun start()`: registers `ProcessLifecycleOwner` `onStart` observer and launches single-flight `refresh()` on `ShellControlContext` + `SupervisorJob`. `refresh()` runs bounded async cache retry (if still unresolved) concurrently with `fetchLivePayload()`, commits live `ShellModulesState(live.ids, isAuthoritative = true)` + `hasLiveCommit = true` **immediately** upon HTTP validation, and then persists `live.rawJson` under bounded timeout + `session.withWriteLease`.
- `suspend fun stopAndJoin()`: sets `@Volatile stopped = true` and `controlJob.cancelAndJoin()`. Wired into `ServerSwitcher.quiesce()` right after `gate.markClosed()` and `stopAssistant()` (which is a default `{}` no-op in Milestone 2 and binds `AssistantStore::stopAndJoin` in Milestone 3).

### 3. `:app` — `WellnessApp.kt` Navigation & Stack Reconciliation

- `COMPILED_FEATURE_DESTINATIONS`: maps compiled screens (`journal`, `coach`, `analysis`, `trends` in Milestone 2; adds `assistant` in Milestone 4).
- Pure `resolveDestinations(serverIds: List<String>, compiled: Map<String, TopLevelDestination>): List<TopLevelDestination>`: filters `serverIds` to `compiled.keys` in server order, deduplicates, and appends `TOOLS_DESTINATION`.

---

## Behavior

1. **Unresolved startup fallback vs authoritative graph/backstack reconciliation:**
   - `WellnessApp` remembers `navController` and a stable controller-scoped `navGraph` (`remember(navController) { navController.createGraph(...) }` reading `currentEnabledRoutes` via `rememberUpdatedState` so `NavGraph` is never rebuilt on module updates).
   - While `!shellState.isAuthoritative`: renders a selected `[Tools]` bottom bar and standalone `ToolsScreen(snackbarHostState)` without mounting `NavHost` or mutating `navController`, so Frame 1 is never blank, disabled tabs never flash, and restored navigation stacks remain intact until authoritative resolution.
   - Once `shellState.isAuthoritative == true`, `NavHost` mounts and `reconcileNavigation(navController, destinations)` enforces exact single-owner stack shape:
     1. Captures `newStart = destinations.first().route`, `priorCurrent = currentRoute`, `priorWasEnabled = priorCurrent != null && priorCurrent in enabledRoutes`, and `targetRoute = if (priorWasEnabled) priorCurrent else newStart`.
     2. Updates `graph.setStartDestination(newStart)` whenever `startDestinationRoute != newStart`.
     3. On the first authoritative reconciliation of a `NavController` (`!normalizedOnce`), runs a full one-time normalization pass (peeling any restored duplicate live entries, consuming and re-keying any legacy `null` or aliased `backStackMap` entries across both enabled and disabled routes, and seating `[newStart]` or `[newStart, targetRoute]` with a `restoreState = false` fallback if a legacy `null` key pushed nothing). On subsequent reconciliations (`normalizedOnce == true`), if the live stack already matches `[newStart]` or `[newStart, targetRoute]`, runs `clearBackStack(disabledRoute)` for non-live disabled routes and keeps the live stack in place unless shape changed; otherwise peels live entries one tab at a time (`popBackStack(top, inclusive = true, saveState = top in enabledRoutes)`), purges disabled routes, and seats `[newStart]` / `[newStart, targetRoute]`.
   - Top-level tab taps (`navigateToTopLevelTab`) short-circuit re-taps on `currentRoute == route`, verify `startRoute` is the sole base leaf (`previousRoute == null` when at `startRoute`), peel any outgoing non-start tab with `popBackStack(top, inclusive = true, saveState = true)`, and restore `route` on top of `startRoute`.
2. **Layout & TalkBack accessibility (`<= 5` vs `> 5`):**
   - `destinations.size <= 5`: stock M3 `NavigationBar` + `NavigationBarItem` + `Modifier.selectionUnderline`, decorative `Icon(contentDescription = null)`, cleared child `Text` semantics (`clearAndSetSemantics {}`), a single-line label (`maxLines = 1`, `softWrap = false`, `TextAutoSize.StepBased` from the `eyebrow` size down to a floor of `7.dp.toSp()` (capped at the `eyebrow` size) in `0.25sp` steps, so a long label such as `ASSISTANT` shrinks within those bounds instead of wrapping; a label still too wide for its item at the floor clips. The floor is a physical size so that it does not grow with the system font scale: measured on the `wellness_test` emulator, 2026-12-08, 5 tabs at `360dp` and `1.3x`, each item is `65.6dp` wide (M3 spaces items `8dp` apart), the eyebrow's `1.36sp` letter spacing does not shrink with the size, `ASSISTANT` fits only at `7.3sp` or less, and an `8sp` floor clipped its last letter), and item `contentDescription = destination.label` + `CollectionItemInfo(0, 1, index, 1)` merged onto M3's `Role.Tab` selectable node.
   - `destinations.size > 5`: `ScrollableNavigationBar`:
     - Inline `Row(Modifier.fillMaxWidth().background(palette.paper).topRule(palette.rule).navigationBarsPadding().semantics { collectionInfo = CollectionInfo(rowCount = 1, columnCount = destinations.size) }.selectableGroup().horizontalScroll(scrollState))`.
     - Each route-keyed item (`index`, `destination`): `minWidth = 76.dp`, `minHeight = 56.dp`, `BringIntoViewRequester` triggered on `(selected, layoutGeometry, fontScale, screenWidthDp)` post-placement, and **one single merged TalkBack node** via `Modifier.selectable(selected = selected, role = Role.Tab, onClick = ...).clearAndSetSemantics { contentDescription = destination.label; this.selected = selected; role = Role.Tab; collectionItemInfo = CollectionItemInfo(0, 1, index, 1) }`.

---

## Dependencies

- Requires: `:core:data` (`PayloadCacheDao`, `ServerSessionGate`, `HttpClient`), `:core:ui` (`LogbookTheme`, `org.commonmark:commonmark:0.24.0` + `commonmark-ext-gfm-tables:0.24.0`).
- Depended on by: `:feature:analysis`, `:feature:assistant`, `:app`.

---

## Tests

| Suite | Cases |
|---|---|
| `:core:ui` `MarkdownParserTest` | All existing `AnalysisMarkdownTest` vectors + nullable/blank input + heading helper parity + pure `buildMarkdownAnnotatedString`. |
| `:core:data` `ShellModulesRepositoryTest` | Calls `/api/modules?client=android`; caches under `ServerSessionGate`; `Hit` vs `AbsentOrCorrupt` vs `ReadFailed`; closed `ServerSessionGate` refuses late cache write. |
| `:core:data` `ShellModulesStoreTest` | `Hit`, `AbsentOrCorrupt`, `ReadFailed`, and `2s` timeout states; wedged Room read AND wedged Room `upsert` never block live HTTP publication; offline post-timeout cache recovery; `hasLiveCommit` monotonic guard; `stopAndJoin`. |
| `:app` `ShellNavigationLogicTest` | `resolveDestinations`; consecutive module updates; legacy-alias `backStackMap` restoration during `clearBackStack`; reordered enabled modules (`[Journal, Coach]` → `Coach` first) & extra middle entries; process-recreation saved stacks. |

---

## Open Questions

None.
