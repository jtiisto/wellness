# Spec: Assistant (`:core:data` + `:feature:assistant`) (v21)

Status: **APPROVED (v21 — Owner sign-off 2026-12-08)**

> **v21 (Owner, 2026-12-08):** Starters open a pop-up sheet (`StarterSheet`) instead of attaching a chip to the composer at the bottom of a scrolling screen, where the change was off-screen. Each starter keeps its own draft. The `NEW_THREAD` composer is free-form only, and the `NEW_THREAD` Inline Submission Strip sits fixed under the header. No wire change; in `:core:data` only `invalidatePendingReplayForNewThread` changes, which now takes the edited draft's owner (§3 rule 2, §4.1, §4.2).

> **v20 (Owner, 2026-12-08):** `coach_mutated` is removed from every DTO. The store requests a Coach sync the first time it observes an attempt as terminal (a thread's latest attempt in a live poll or snapshot, a receipt, or a confirmed stop response), once per attempt id (`syncedAttemptIds`), with no flag, no snackbar and no `[PLAN UPDATED]` mark. The server no longer detects plan changes (`docs/ARCHITECTURE.md`, "Coach plan changes").

> **v19 (Codex Round 18 fold):** (1) Unified the selected-thread refresh trigger onto the single predicate `val sel = selectedThreadId; view == THREAD && sel != null && polledThreadId != sel && sel !in deletedIds` across **all** cross-thread poll adoptions (`observedPollTuple.first != candidateThreadId` — covering both `sel == prevPolledThreadId` and `sel == C != prevPolledThreadId`!), **every** foreground `onStart` check (including when `GET /active` returns idle `null` and `unresolvedAttemptIds.isEmpty()`), and **every** `unresolvedRecoveryJob` receipt settlement (`R18-M1`). (2) Extracted `tryPublishUnpolledThreadSnapshot(snapshot, targetRev, requiredOpenGen)` (fenced per-thread on `polledThreadId != T && T !in deletedIds && (mutatingCountByThread[T] ?: 0) == 0 && (threadRevisionByThread[T] ?: 0L) == targetRev`, **never** coupled to an unrelated thread's `observedPollTuple`!), so `refreshSelectedUnpolledThread(T_sel)` still publishes `T_sel`'s completed transcript even when an unrelated poll `B` finishes and clears while `fetchLiveThread(T_sel)` is in flight (`R18-M2`). (3) Aligned the `201` non-evicting probe and `422` vs network-error replay matrix cells with the detailed rules (`R18-m1..m2`).

## Goal

Native Android client for the multi-turn interactive `Assistant` module (`docs/ARCHITECTURE.md` §§"Assistant: Multi-Turn Interactive Sessions", "Assistant Pipeline & CLI Adapters"). Visual authority: `docs/conventions/logbook-design.md` and `android/specs/logbook-design-system.md`. Markdown authority: `android/specs/shell-modules.md` (`:core:ui` `MarkdownBody`).

---

## API / Interface

### 1. `:core:data` — `assistant/` vertical

**Response DTOs (`AssistantDtos.kt`)** — required wire fields carry **no Kotlin defaults**; omitted optionals are nullable `= null`:

```kotlin
@Serializable
data class AssistantConfigDto(
    @SerialName("default_provider") val defaultProvider: String,
    @SerialName("turn_timeout_sec") val turnTimeoutSec: Int,
    val providers: List<AssistantProviderDto>,
)

@Serializable
data class AssistantProviderDto(
    val id: String,
    val label: String,
    val available: Boolean,
    @SerialName("default_model") val defaultModel: String? = null,
    val models: List<String>,
)

@Serializable
data class AssistantStarterDto(
    val id: String,
    val label: String,
    val description: String,
    val icon: String? = null,
    @SerialName("requires_input") val requiresInput: Boolean,
    val placeholder: String? = null,
)

@Serializable
data class ActiveTurnInfoDto(
    @SerialName("thread_id") val threadId: Long,
    @SerialName("message_id") val messageId: Long,
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("attempt_num") val attemptNum: Int,
    val status: String,
    val action: String,
    @SerialName("started_at") val startedAt: String,
)

@Serializable
data class ActiveTurnEnvelopeDto(val active: ActiveTurnInfoDto? = null)

@Serializable
data class AttemptReceiptDto(
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("thread_id") val threadId: Long,
    @SerialName("message_id") val messageId: Long,
    val status: String,
)

@Serializable
data class ThreadSummaryDto(
    val id: Long,
    val title: String,
    val provider: String,
    val model: String? = null,
    @SerialName("forked_from_id") val forkedFromId: Long? = null,
    val status: String,
    val resumable: Boolean,
    @SerialName("proposal_open") val proposalOpen: Boolean,
    @SerialName("proposal_message_id") val proposalMessageId: Long? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class ThreadDetailDto(
    val id: Long,
    val title: String,
    val provider: String,
    val model: String? = null,
    @SerialName("forked_from_id") val forkedFromId: Long? = null,
    val status: String,
    val resumable: Boolean,
    @SerialName("proposal_open") val proposalOpen: Boolean,
    @SerialName("proposal_message_id") val proposalMessageId: Long? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    val messages: List<AssistantMessageDto>,
)

@Serializable
data class AssistantMessageDto(
    val id: Long,
    val ordinal: Int,
    val role: String,                    // "user" | "assistant"
    val action: String,                  // "message" | "apply"
    @SerialName("display_text") val displayText: String,
    @SerialName("response_markdown") val responseMarkdown: String? = null,
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("attempt_num") val attemptNum: Int,
    val status: String,                  // "completed" | "pending" | "running" | "failed" | "cancelled"
    @SerialName("progress_step") val progressStep: String? = null,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("started_at") val startedAt: String,
    @SerialName("completed_at") val completedAt: String? = null,
)

@Serializable
data class TurnAdmissionResponseDto(
    @SerialName("thread_id") val threadId: Long,
    @SerialName("message_id") val messageId: Long,
    @SerialName("attempt_id") val attemptId: String,
    @SerialName("attempt_num") val attemptNum: Int,
    @SerialName("started_at") val startedAt: String,
    val status: String,
)

@Serializable
data class StopTurnResponseDto(
    val status: String,
    @SerialName("attempt_id") val attemptId: String,
)

@Serializable
data class DismissProposalResponseDto(@SerialName("proposal_open") val proposalOpen: Boolean)

@Serializable
data class DeleteThreadResponseDto(val deleted: Boolean)

enum class TurnStatus {
    PENDING, RUNNING, COMPLETED, FAILED, CANCELLED, UNKNOWN;
    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED
    companion object {
        fun fromWire(raw: String): TurnStatus = when (raw) {
            "pending" -> PENDING
            "running" -> RUNNING
            "completed" -> COMPLETED
            "failed" -> FAILED
            "cancelled" -> CANCELLED
            else -> UNKNOWN
        }
    }
}
```

**Request DTOs (`AssistantDtos.kt`, serialized with shared `explicitNulls = false`):**

```kotlin
@Serializable
data class CreateThreadRequestDto(
    @SerialName("client_request_id") val clientRequestId: String? = null,
    val provider: String? = null,
    val model: String? = null,
    @SerialName("starter_id") val starterId: String? = null,
    @SerialName("sync_note") val syncNote: String? = null,
    val message: String? = null,
)

@Serializable
data class PostMessageRequestDto(
    @SerialName("client_request_id") val clientRequestId: String? = null,
    val action: String? = null,          // "message" | "apply"
    @SerialName("proposal_message_id") val proposalMessageId: Long? = null,
    @SerialName("sync_note") val syncNote: String? = null,
    val message: String? = null,
)

@Serializable
data class StopTurnRequestDto(
    @SerialName("attempt_id") val attemptId: String,
)

@Serializable
data class RetryTurnRequestDto(
    @SerialName("client_request_id") val clientRequestId: String? = null,
    @SerialName("expected_attempt_id") val expectedAttemptId: String,
    @SerialName("sync_note") val syncNote: String? = null,
)

@Serializable
data class ForkThreadRequestDto(
    @SerialName("client_request_id") val clientRequestId: String? = null,
    val provider: String,
    val model: String? = null,
    val action: String,                  // "message" | "apply" | "recover"
    @SerialName("proposal_message_id") val proposalMessageId: Long? = null,
    @SerialName("expected_attempt_id") val expectedAttemptId: String? = null,
    @SerialName("sync_note") val syncNote: String? = null,
    val message: String? = null,
)

@Serializable
data class DismissProposalRequestDto(
    @SerialName("proposal_message_id") val proposalMessageId: Long,
)
```

**Typed HTTP errors (`AssistantHttpException`):**
- Extracts `error_code`, string `detail`, and (when `status == 409 && errorCode == "busy"`) `active_thread_id` / `active_attempt_id`. FastAPI validation-array `422` maps to `errorCode = "schema_validation"`, `detail = "Invalid request"`; `DebugLog` records only HTTP status and `errorCode`.

---

### 2. Pre-Turn Sync Barrier, Repository, & `ServerSessionGate` Dispatch Fence

**`ServerSessionGate` shared dispatch ordering & `ServerSwitcher.quiesce()` (`R3-M7`):**
- `ServerSessionGate` exposes `suspend fun <T> withDispatchTicket(block: suspend () -> T): T` (shares the same `synchronized(lock)` and `open` boolean as `withWriteLease`, tracking an independent `inFlightDispatches` counter with its own `dispatchesDrained` deferred, plus `fun markClosed()` which atomically sets `open = false` under `lock`).
- `ServerSwitcher.quiesce()` runs in strict order:
  1. `gate.markClosed()` (under `lock`: atomically blocks **all** future `withDispatchTicket` and `withWriteLease` acquisitions!).
  2. `stopAssistant()` + `stopShellModules()` (cancels `controlJob`s, interrupting any already-entered Ktor call, and awaits `controlJob.join()` + `gate.awaitDispatchesDrained()`).
  3. `gate.close()` (awaits already-acquired Room write leases).
  4. `schedulers.stop()` → `drains` → `stopAnalysis()` → `backgroundWork.cancelAndAwait()`.
- Every Assistant HTTP mutation (`createThread`, `sendMessage`, `stopTurn`, `retryTurn`, `forkThread`, `dismissProposal`, `deleteThread`) executes its Ktor call inside `session.withDispatchTicket { ... }`:
  - Any mutation reaching `withDispatchTicket` at or after `gate.markClosed()` throws `ServerSessionClosedException` (treated as silent terminal teardown, never retried or surfaced as a snackbar) before touching Ktor.
  - Any mutation that entered `withDispatchTicket` *before* `gate.markClosed()` is cancelled and joined in step 2 before the switch wipes `payload_cache`; if bytes already reached the old server's socket before cancellation, that execution stays isolated in the old server's `assistant.db` (re-discoverable via `/active` or `History` if the user later switches back to that server).

**Concurrent `PreTurnSyncBarrier` (`R3-M6`, across `:core:ble`, `:core:data`, and `:app`):**
- `:core:ble` `HrCaptureController` adds `enum class CaptureStopOutcome { IDLE, RECORDING_ACTIVE, CLOSED, LEFT_OPEN, DISPATCH_FAILED }` and `suspend fun awaitPendingStop(): CaptureStopOutcome` (registered **before** `context.startService(...)` in `:app` `ServiceHrCaptureController`).
- `CoachSyncStore`, `JournalSyncStore`, and `HrSyncStore` expose `suspend fun <T> withQuiescentLock(block: suspend () -> T): T` (plus `awaitIdle()` / `awaitQuiescence()`).
- `SyncScheduler.awaitFlushIfNeededWithLock(withExternalLock)` (and `awaitFlushIfNeeded`): runs pre-flight quiescence and the propagating `hasDirtyData()` probe inside `withExternalLock` (holding the store's sync mutex across the probe), admits the upload flight atomically on `Dispatchers.Main.immediate` via `CoroutineStart.UNDISPATCHED` after `ensureActive()`, and runs admitted uploads detached on `SyncScheduler`'s app-owned `control` scope (so mid-upload `8s` barrier timeout or local `Cancel` never cancels an upload!).
- `PreTurnSyncBarrier.run()`: inside `coroutineScope`, launches **three concurrent `async` branches** (with **no** outer `withTimeoutOrNull` that would discard already-completed siblings!):
  1. Coach: `withTimeoutOrNull(8_000L) { coachScheduler.awaitFlushIfNeededWithLock(coachSyncStore::withQuiescentLock) } ?: BranchResult.TimedOut`
  2. Journal: `withTimeoutOrNull(8_000L) { journalScheduler.awaitFlushIfNeededWithLock(journalSyncStore::withQuiescentLock) } ?: BranchResult.TimedOut`
  3. HR: `withTimeoutOrNull(8_000L) { hrCaptureController.awaitPendingStop() -> hrCaptureStore.awaitQuiescence() -> hrScheduler.awaitFlushIfNeededWithLock(hrSyncStore::withQuiescentLock) -> hrSyncStore.awaitQuiescence() } ?: HrBranchResult.TimedOut`
  Each branch catches non-cancellation `Throwable` explicitly (`catch (ce: CancellationException) { throw ce } catch (t: Throwable) { BranchResult.Failed(t) }`) so caller cancellation (`Local Cancel` during `SyncingPreTurn` or `AssistantStore.stop()`) immediately rethrows `CancellationException` cleanly, while on an `8s` HR timeout the already-completed Coach and Journal `FLUSHED`/`CLEAN` results are retained verbatim and only unfinished/dirty/failed branches are reported in `sync_note` (`<= 1,000` chars).

**`AssistantRepository` & `historyMutex` (`R2-A9`):**
- `fetchLiveThread(id)` (network-only), `fetchAttemptReceipt(attemptId)` (`GET /attempts/{attempt_id}`, network-only), and `openThreadRead(id)` (`Live` or `Cached` on network/`5xx`).
- `PayloadCacheDao` adds `@Query("SELECT key FROM payload_cache WHERE module = :module")` (`listKeys(module: String): List<String>`).
- Under `historyMutex`: `deleteThread` tombstones `deletedIds`, filters `state.history`, rewrites `thread_list` raw `JsonArray`, and deletes `thread_$id`; history refresh filters `deletedIds`, writes `thread_list` under `session.withWriteLease`, and prunes only `key.startsWith("thread_") && key.removePrefix("thread_").all { it.isDigit() } && key.length > 7` outside `fetchedIds union keepIds`.

---

### 3. `AssistantStore` — State Machine, Concurrency, & View-Transition Matrix

```kotlin
enum class AssistantView { NEW_THREAD, THREAD, HISTORY }

sealed interface SubmissionPhase {
    val label: String
    val canCancelLocally: Boolean
    data class SyncingPreTurn(override val label: String) : SubmissionPhase {
        override val canCancelLocally: Boolean = true
    }
    data class Posting(override val label: String) : SubmissionPhase {
        override val canCancelLocally: Boolean = false
    }
}

data class ActiveAttemptStub(
    val threadId: Long,
    val messageId: Long,
    val attemptId: String,
    val attemptNum: Int,
    val action: String,
    val displayText: String,
    val startedAt: String,
)

data class AssistantState(
    val view: AssistantView = AssistantView.NEW_THREAD,
    val selectedThreadId: Long? = null,
    val config: AssistantConfigDto? = null,
    val starters: List<AssistantStarterDto> = emptyList(),
    val selectedProvider: String? = null,
    val selectedModel: String? = null,
    val viewingThread: ThreadDetailDto? = null,
    val viewingIsStaleCache: Boolean = false,
    val activeStub: ActiveAttemptStub? = null,
    val polledThreadId: Long? = null,
    val polledAttemptId: String? = null,
    val submission: SubmissionPhase? = null,
    val history: List<ThreadSummaryDto> = emptyList(),
    val isLoading: Boolean = true,
    val disabledError: String? = null,
    val isStalledPoll: Boolean = false,
)
```

**Concurrency, replay, & settlement rules:**
1. **Command ownership (`commandJob` + `commandInFlight`):** Latched synchronously on `AssistantControlContext` before `PreTurnSyncBarrier`; cleared in `finally` only when `currentCoroutineContext()[Job] === commandJob`. Local `CANCEL` during `SyncingPreTurn` cancels `commandJob` (`submission = null`, draft preserved).
2. **Per-slot `PendingReplaySubmission`, `23h` monotonic expiry, in-flight Discard reservation, & explicit `retryPendingReplay(clientRequestId)`:** Saved before Ktor `POST` in `pendingReplaysBySlot` keyed by command slot (`NewThread`, `ThreadMessage(threadId)`, `ThreadProposal(threadId, proposalMessageId)`, `ThreadRecovery(threadId, expectedAttemptId)`), retaining `clientRequestId`, target, encoded body, `draftRevision`, `stubAction`, conversation `sourceLabel`, monotonic `replayDeadlineMs = elapsedRealtime() + 23h` (shorter than the server's `24h` dedup window), and the original draft owner's `onAccepted` callback. While a replay/launch `POST` is in flight, its `clientRequestId` is reserved on `AssistantControlContext` so a queued `discardPendingReplay(clientRequestId)` cannot remove the fence mid-flight. Cleared on `201`, deterministic `4xx`, or explicit `discardPendingReplay(clientRequestId)`; authoritative deletion of `X` clears in-place `SendMessage(X)` / `RetryTurn(X)` entries while **preserving dispatched `ForkThread(sourceThreadId = X)` entries** within the `23h` window so an already-accepted independent fork `B` can still be resolved via the server's pre-check dedup table. Read-only draft slots (`NewThread`, `ThreadMessage(threadId)`) also invalidate on edits to their own draft/starter/provider (for `NewThread` the own draft is the one the retained command was built from: `starterDrafts[starterId]` for a starter send, `newThreadDraft` for a free-form send; editing any other draft leaves it alone, and the store makes that owner check itself, on its command dispatcher), whereas write-capable and recovery slots (`ThreadProposal`, `ThreadRecovery`) survive unrelated draft edits, `NEW_THREAD` selector changes, and unrelated submissions, and block sending a changed target for that same proposal/attempt until retried or discarded. Once `elapsedRealtime() >= replayDeadlineMs`, neither explicit nor implicit replay POSTs; protected entries remain fenced with `isExpired = true` (`Retry` hidden, directing the user to check `History` before `Discard`). Within the window, re-submitting an unchanged command or tapping `Retry` (`retryPendingReplay(clientRequestId)`) skips `PreTurnSyncBarrier` and fresh-launch UI guards, replays only the retained `encodedBody` + `clientRequestId`, and clears only the original draft owner on `201` iff its `draftRevision` still matches.
3. **Selected thread identity, distinct generation counters, & monotonic `threadRevisionByThread` fence (`R11-M1..M3`, `R12-M1..M4`):**
   - Selecting `THREAD(T)` sets `view = AssistantView.THREAD, selectedThreadId = T, viewingThread = viewingThread?.takeIf { it.id == T }` (`openNewThread` and `openHistory` clear `selectedThreadId = null, viewingThread = null`). All transcript display checks test `view == AssistantView.THREAD && selectedThreadId == T` (never `viewingThread?.id == T`).
   - **Three independent generation counters (never conflated!):**
     - `viewIntentGeneration`: increments on explicit user navigation (`openNewThread`, `openHistory`, `openThread`) and user launch (`startThread`, `forkThread`).
     - `openGeneration`: increments on `openThread`, `openNewThread`, and `openHistory` (scoping in-flight `openThread(id)` reads).
     - `pollGeneration`: increments **only** when installing, replacing, restarting (`RECHECK` / `onStart`), or clearing `(polledThreadId, polledAttemptId, pollJob)` — **never** on `openNewThread`, `openHistory`, or `openThread` navigation (so navigating away leaves the active background `pollJob`'s ownership tuple 100% intact!).
   - `mutatingCountByThread: MutableMap<Long, Int>` (absent key treated as `0`, i.e. `(mutatingCountByThread[T] ?: 0) == 0`) tracks in-flight local mutations (`sendMessage`, `stopTurn`, `retryTurn`, `dismissProposal`, `deleteThread`, and `forkThread(apply)`'s source thread), while **`threadRevisionByThread: MutableMap<Long, Long>`** (absent key = `0L`) increments monotonically on **every** local mutation enter & `finally` exit on `T`, **every** poll adoption on `T`, **every** poll snapshot publication on `T`, and **every** newly-terminal receipt settlement for `T`.
   - For untargeted `GET /active` (`initialize` / `onStart` / `unresolvedRecoveryJob`), the caller captures `observedPollTuple = Triple(polledThreadId, polledAttemptId, pollGeneration)` **and** an immutable map copy `revSnapshotAtStart: Map<Long, Long> = threadRevisionByThread.toMap()` **before** suspending (`targetRev = revSnapshotAtStart[T] ?: 0L`). For `Launch 409 busy (T_b, A_b)` (`R12-M1`), handling runs **after** the failed command's `finally` exits `mutatingCountByThread`, registering `registerAcceptedAttempt(T_b, A_b, messageId = null)` and capturing a **fresh** post-mutation `(observedPollTuple, revAtBusyRefresh = threadRevisionByThread[T_b] ?: 0L)` before fetching `T_b` so a same-thread `409 busy` never conflicts with its own mutation count or revision bump!
4. **Unified poll-adoption (`tryAdoptLiveAttempt`), snapshot publication, live-poll stall/recovery, & `409 stop_in_progress` (`R12-M1..M5`):**
   - `data class AcceptedAttemptRef(val threadId: Long, val attemptId: String, val messageId: Long? = null)` and `data class ReconcileResult(val bumpedThreadId: Long? = null, val revDelta: Long = 0L)`; `unresolvedAttemptIds` is `acceptedAttempts.keys - terminalObservedAttemptIds`.
   - **`reconcileAttemptById(attemptId): ReconcileResult` (receipt-only, exact `revDelta`):** queries `GET /attempts/{attempt_id}`; if terminal **and** `terminalObservedAttemptIds.add(attemptId)` is `true`, increments `threadRevisionByThread[receipt.threadId]` by `1L` (triggering `coachScheduler.requestSync()` iff `syncedAttemptIds.add(attemptId)`) and returns `ReconcileResult(receipt.threadId, 1L)`; otherwise (non-terminal, already in `terminalObservedAttemptIds`, or error) returns `ReconcileResult(null, 0L)`!
   - **`tryAdoptLiveAttempt(candidateThreadId, candidateAttemptId, stubOrNull, liveSnapshotOrNull, observedPollTuple, targetRev, canNavigate, capturedIntentGen, capturedOpenGen: Long? = null)` (`R12-M2`):**
     - Always calls `registerAcceptedAttempt(candidateThreadId, candidateAttemptId)` first.
     - Requires `Triple(polledThreadId, polledAttemptId, pollGeneration) == observedPollTuple` and `candidateThreadId !in deletedIds && (mutatingCountByThread[candidateThreadId] ?: 0) == 0 && (threadRevisionByThread[candidateThreadId] ?: 0L) == targetRev` after the caller's fetch; if `B = observedPollTuple.second` was non-null and `B != candidateAttemptId`, awaits `val res = reconcileAttemptById(B)` (`val expectedRev = targetRev + if (res.bumpedThreadId == candidateThreadId) res.revDelta else 0L`) and **re-verifies `Triple(polledThreadId, polledAttemptId, pollGeneration) == observedPollTuple`** plus `candidateThreadId !in deletedIds && (mutatingCountByThread[candidateThreadId] ?: 0) == 0 && (threadRevisionByThread[candidateThreadId] ?: 0L) == expectedRev`! If any check fails, replacement aborts without touching the newer poll `C`.
     - When the fence holds at commit time: captures `val prevPolledThreadId = observedPollTuple.first`, increments `pollGeneration` and `threadRevisionByThread[candidateThreadId]`, sets `pollStartedAtMs = elapsedRealtime()`, `isStalledPoll = false`, installs `(candidateThreadId, candidateAttemptId)` + `activeStub` + `pollJob`, navigates to `THREAD(candidateThreadId)` (`selectedThreadId = candidateThreadId`) iff `canNavigate && viewIntentGeneration == capturedIntentGen` at commit time, and publishes `liveSnapshotOrNull` to `viewingThread` (`viewingIsStaleCache = false`) iff `liveSnapshotOrNull != null && view == THREAD && selectedThreadId == candidateThreadId && (capturedOpenGen == null || openGeneration == capturedOpenGen)`. **Cross-thread selected-transcript refresh (`R17-M3`, `R18-M1`):** whenever `prevPolledThreadId != candidateThreadId` **and** after commit `val sel = selectedThreadId; view == THREAD && sel != null && polledThreadId != sel && sel !in deletedIds` holds (covering both `sel == prevPolledThreadId` and `sel == C` when the poll moved `A -> B` while `C` remained selected!), immediately launches `refreshSelectedUnpolledThread(sel)`!
   - **`tryPublishUnpolledThreadSnapshot(snapshot, targetRev, requiredOpenGen: Long? = null)` & `refreshSelectedUnpolledThread(id)` (per-thread fence independent of unrelated polls on other threads, `R18-M1..M2`):**
     - **`tryPublishUnpolledThreadSnapshot`:** evaluated synchronously on `AssistantControlContext` for `T = snapshot.id` when `TurnStatus.fromWire(snapshot.status).isTerminal`, requiring `(requiredOpenGen == null || openGeneration == requiredOpenGen) && polledThreadId != T && T !in deletedIds && (mutatingCountByThread[T] ?: 0) == 0 && (threadRevisionByThread[T] ?: 0L) == targetRev` (**never** checking `observedPollTuple`, so an unrelated poll `B` on `T_b != T` starting or settling mid-fetch never rejects `T`'s terminal publication!). **Step 1 (non-suspending commit):** increments `val committedRev = (threadRevisionByThread[T] ?: 0L) + 1L` (`threadRevisionByThread[T] = committedRev`), synchronously marks any latest assistant `latest.attemptId` in `terminalObservedAttemptIds` (triggering `coachScheduler.requestSync()` iff `syncedAttemptIds.add(latest.attemptId)`), and sets `viewingThread = snapshot, viewingIsStaleCache = false` iff `view == THREAD && selectedThreadId == T`. **Step 2 (serialized Room persistence):** under `historyMutex` + `session.withWriteLease`, rechecks `polledThreadId != T && T !in deletedIds && (mutatingCountByThread[T] ?: 0) == 0 && (threadRevisionByThread[T] ?: 0L) == committedRev` and upserts `thread_$T` in `payload_cache`.
     - **`refreshSelectedUnpolledThread(id)`:** exits immediately if `!(view == THREAD && selectedThreadId == id && polledThreadId != id && id !in deletedIds)`; otherwise captures `(observedPollTuple = Triple(polledThreadId, polledAttemptId, pollGeneration), revAtStart = threadRevisionByThread[id] ?: 0L)` and calls `fetchLiveThread(id)`:
       - **Terminal:** calls `tryPublishUnpolledThreadSnapshot(snapshot, revAtStart)` (so `B` settling on `T_b != id` while `fetchLiveThread(id)` was suspended never drops `id`'s terminal snapshot!);
       - **Non-terminal:** calls `tryAdoptLiveAttempt(id, latest.attemptId, ..., liveSnapshotOrNull = snapshot, observedPollTuple, revAtStart, canNavigate = false, capturedIntentGen = viewIntentGeneration)` (retrying immediately with `(null, null, pollGeneration)` if an unrelated poll `B != id` cleared to `null` mid-fetch!), and whenever `polledThreadId != id` (**including `null`**), applies the per-thread-fenced `viewingThread = snapshot, viewingIsStaleCache = false` update (`polledThreadId != id && id !in deletedIds && (mutatingCountByThread[id] ?: 0) == 0 && (threadRevisionByThread[id] ?: 0L) == revAtStart && view == THREAD && selectedThreadId == id`);
       - **Typed `404 thread_not_found`:** delegates to `handleAuthoritativeThreadDeleted(threadId = id)`;
       - **One-shot same-thread revision retry:** if rejected due to a same-thread `threadRevisionByThread[id]` bump (e.g. `id`'s receipt settled mid-fetch) while `view == THREAD && selectedThreadId == id && polledThreadId != id && id !in deletedIds`, re-runs `refreshSelectedUnpolledThread(id)` once under the updated revision!
   - **`tryPublishSnapshot(snapshot, observedPollTuple, targetRev, selectIfIntentMatchesGen: Long? = null, clearPollIfMatchesTuple: Boolean = false)` (non-suspending publication + optional poll release first, serialized Room cache write second, `R14-M3`, `R15-M1`):**
     - Evaluated **synchronously on `AssistantControlContext` before any suspending call**: for `T = snapshot.id`, requires `Triple(polledThreadId, polledAttemptId, pollGeneration) == observedPollTuple` **and** `T !in deletedIds && (mutatingCountByThread[T] ?: 0) == 0 && (threadRevisionByThread[T] ?: 0L) == targetRev` (returning `false` without mutating state or poll ownership if the fence fails).
     - **Step 1 (single synchronous, non-suspending state + poll-release commit):** increments `val committedRev = (threadRevisionByThread[T] ?: 0L) + 1L` (`threadRevisionByThread[T] = committedRev`); when `TurnStatus.fromWire(snapshot.status).isTerminal`, synchronously marks any latest assistant `latest.attemptId` in `terminalObservedAttemptIds` (triggering `coachScheduler.requestSync()` iff `syncedAttemptIds.add(latest.attemptId)`); **if `clearPollIfMatchesTuple` is `true`, increments `++pollGeneration` and clears `pollJob = null, polledThreadId = null, polledAttemptId = null` (clearing `activeStub` iff its `attemptId` matches `observedPollTuple.second` or `latest?.attemptId`) right inside this same non-suspending Step-1 commit**; updates `MutableStateFlow` in **one** synchronous call (optional `selectThread(T)` iff `selectIfIntentMatchesGen != null && viewIntentGeneration == selectIfIntentMatchesGen`, `viewingThread = snapshot, viewingIsStaleCache = false` iff `view == THREAD && selectedThreadId == T`, and cleared poll/stub fields when `clearPollIfMatchesTuple`); and starts `unresolvedRecoveryJob` immediately if `polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()`.
     - **Step 2 (serialized Room persistence — touches zero poll-ownership fields!):** when `TurnStatus.fromWire(snapshot.status).isTerminal`, acquires `historyMutex` + `session.withWriteLease`, **rechecks** `T !in deletedIds && (mutatingCountByThread[T] ?: 0) == 0 && (threadRevisionByThread[T] ?: 0L) == committedRev`, and upserts `thread_$T` in `payload_cache` (refreshing history if `view == HISTORY`, and never touching `polledThreadId` / `polledAttemptId` / `pollGeneration` / `pollJob` after resuming so a newer poll `C` started during Step 2 can **never** be cleared!).
   - **`handleAuthoritativeThreadDeleted(threadId = X, expectedPollTupleToClear: Triple<Long?, String?, Long>? = null, attemptIdToReconcile: String? = null)` (exhaustive typed `404 thread_not_found` handler across ALL thread-addressed mutations and ALL `GET /threads/{X}` detail reads, `R14-M5`, `R15-M2`, `R16-M3`):**
     - Invoked whenever **any** thread-addressed HTTP mutation on `X` (`sendMessage(X)`, `stopTurn(X, reqAttemptId)`, `retryTurn(X, expectedAttemptId)`, `forkThread(sourceThreadId = X, ...)`, `dismissProposal(X)`, or `deleteThread(X)`, **after** its `finally` exits `mutatingCountByThread[X]`) **or any** `GET /threads/{X}` detail fetch (`openThread(X)`, poll tick on `T_p`, `GET /active` fetch of `T_a`, `onTurnAccepted` probe of `admission.threadId`, `Launch 409 busy` refresh of `T_b`, `Launch 409` conflict refresh of `T_v`, or `stopTurn` refresh of `T_s`) returns typed `404 thread_not_found`:
     1. Immediately adds `deletedIds.add(X)`; in the **same synchronous commit**, checks `val shouldClearPoll = (expectedPollTupleToClear != null && Triple(polledThreadId, polledAttemptId, pollGeneration) == expectedPollTupleToClear) || polledThreadId == X`. If `shouldClearPoll`, captures `val releasedPollAttemptId = polledAttemptId` (ensuring `registerAcceptedAttempt(X, releasedPollAttemptId)` so its receipt is retained for reconciliation!), increments `++pollGeneration`, clears `pollJob = null, polledThreadId = null, polledAttemptId = null`, and clears `activeStub` **iff `activeStub?.threadId == X || activeStub?.attemptId in setOfNotNull(attemptIdToReconcile, releasedPollAttemptId)`** (leaving any unrelated active poll `B` on `T_b != X` and `B`'s `activeStub` 100% untouched!). Even when `!shouldClearPoll`, clears `activeStub` synchronously if `activeStub?.threadId == X`, and redirects `THREAD -> NEW_THREAD` (`selectedThreadId = null, viewingThread = null`) immediately if `view == THREAD && selectedThreadId == X`.
     2. Under `historyMutex` + `session.withWriteLease`, deletes `thread_$X` from `payload_cache` and filters `X` out of `state.history` and cached `thread_list` (refreshing history if `view == HISTORY`).
     3. Reconciles receipts via `reconcileAttemptById` for each id in `setOfNotNull(attemptIdToReconcile, releasedPollAttemptId)`, and starts `unresolvedRecoveryJob` if `polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()`.
     4. Posts `"Conversation was deleted"` and re-checks **`view == THREAD && selectedThreadId == X` at commit time** (in case `X` was reselected while `historyMutex` or `reconcileAttemptById` was suspending!), navigating `THREAD -> NEW_THREAD` (`selectedThreadId = null, viewingThread = null`).
   - **On `openThread(id)` (decoupled from unrelated background polls + fresh-tuple adoption on cleared `U` + shared `404` handler, `R14-M3..M5`, `R15-M2`):**
     - If `id in deletedIds`, posts `"Conversation was deleted"` and (if `view == THREAD && selectedThreadId == id`) redirects `-> NEW_THREAD` (`selectedThreadId = null, viewingThread = null`) without selecting `id`.
     - Otherwise synchronously increments `viewIntentGeneration` (`capturedIntentGen`) and `openGeneration` (`capturedOpenGen`), sets `view = THREAD, selectedThreadId = id, viewingThread = viewingThread?.takeIf { it.id == id }`. If `polledThreadId == id`, the active poll owns live updates on `id`; otherwise captures `(observedPollTuple, revAtStart = threadRevisionByThread[id] ?: 0L)` and calls `openThreadRead(id)`:
       - **`Live` non-terminal (`R14-M4`):** calls `tryAdoptLiveAttempt(id, latest.attemptId, ..., liveSnapshotOrNull = snapshot, observedPollTuple, revAtStart, canNavigate = false, capturedIntentGen, capturedOpenGen = capturedOpenGen)`. If that rejected **only** because an unrelated poll `U != id` cleared to `polledThreadId == null` mid-fetch while `openGeneration == capturedOpenGen && id !in deletedIds && (mutatingCountByThread[id] ?: 0) == 0 && (threadRevisionByThread[id] ?: 0L) == revAtStart`, it immediately retries `tryAdoptLiveAttempt` with the current `(null, null, pollGeneration)` tuple so `id` **is** adopted for live polling! And whenever `polledThreadId != id` (**including `null`**!), the per-thread fallback (`openGeneration == capturedOpenGen && polledThreadId != id && id !in deletedIds && (mutatingCountByThread[id] ?: 0) == 0 && (threadRevisionByThread[id] ?: 0L) == revAtStart && view == THREAD && selectedThreadId == id`) synchronously sets `viewingThread = snapshot, viewingIsStaleCache = false` (and schedules a fresh `openThreadRead(id)` if `polledThreadId == null` so the live transcript keeps updating).
       - **`Live` terminal or `Cached` (`R14-M3`, `R18-M2`):** on `Live` terminal, delegates to `tryPublishUnpolledThreadSnapshot(snapshot, revAtStart, requiredOpenGen = capturedOpenGen)`; on `Cached`, requires `openGeneration == capturedOpenGen && polledThreadId != id && id !in deletedIds && (mutatingCountByThread[id] ?: 0) == 0 && (threadRevisionByThread[id] ?: 0L) == revAtStart` and synchronously commits `viewingThread = snapshot, viewingIsStaleCache = true` iff `view == THREAD && selectedThreadId == id`.
       - **Unified one-shot revision retry (covers BOTH `Live` and `Cached`):** after handling any `Live` or `Cached` result above, if publication was rejected due to a same-thread `threadRevisionByThread[id]` change while `openGeneration == capturedOpenGen && view == THREAD && selectedThreadId == id && viewingThread == null && polledThreadId != id && id !in deletedIds`, `openThread(id)` immediately re-runs `openThreadRead(id)` once under the updated `(Triple(polledThreadId, polledAttemptId, pollGeneration), threadRevisionByThread[id] ?: 0L)`!
       - **Direct `404 thread_not_found` on `openThread(id)` (`R14-M5`, `R15-M2`):** delegates to `handleAuthoritativeThreadDeleted(threadId = id)`.
   - **On `Launch 409 busy (T_b, A_b)` (`R12-M1`, `R13-M3`, `R14-M3`, `R15-M2`):** after the failed command's `finally` decrements `mutatingCountByThread`, calls `registerAcceptedAttempt(T_b, A_b, messageId = null)`, posts `"Another turn is already in progress"`, captures fresh `(observedPollTuple, revAtBusyRefresh = threadRevisionByThread[T_b] ?: 0L)`, and runs `fetchLiveThread(T_b)`:
     - **Non-terminal:** delegates to `tryAdoptLiveAttempt(T_b, latest.attemptId, ..., liveSnapshotOrNull = snapshot, observedPollTuple, revAtBusyRefresh, canNavigate = true, launchGen)`.
     - **Already terminal (`R14-M3` — single non-suspending selection + transcript commit):** awaits `val res = reconcileAttemptById(A_b)` (`val expectedRev = revAtBusyRefresh + if (res.bumpedThreadId == T_b) res.revDelta else 0L`), and calls `tryPublishSnapshot(snapshot, observedPollTuple, expectedRev, selectIfIntentMatchesGen = launchGen)`.
     - **Typed `404 thread_not_found` (`R15-M2`):** delegates to `handleAuthoritativeThreadDeleted(threadId = T_b, attemptIdToReconcile = A_b)`.
   - **On `stopTurn(threadId = T_s, attemptId = reqAttemptId)` (`200`, typed `404`, or unconfirmed `409 stop_in_progress`, `R11-M1`, `R12-M5`, `R13-M2`, `R15-M2`, `R16-M3`):**
     - **`200`:** runs `POST /threads/{T_s}/stop` inside `mutatingCountByThread[T_s]`, consumes the confirmed `StopTurnResponseDto` outcome, reconciles `reqAttemptId`, clears poll (`++pollGeneration`, `polledThreadId = null`, `polledAttemptId = null`) **iff `polledAttemptId == reqAttemptId`**, clears `activeStub` **iff `activeStub?.attemptId == reqAttemptId`**, and **releases `mutatingCountByThread[T_s]`**. Then captures `(observedPollTuple, revAtRefreshStart = threadRevisionByThread[T_s] ?: 0L)` and fetches `T_s`: non-terminal → `tryAdoptLiveAttempt(..., observedPollTuple, revAtRefreshStart, canNavigate = false)`; terminal → `tryPublishUnpolledThreadSnapshot(snapshot, revAtRefreshStart)` when `polledThreadId != T_s` (else `tryPublishSnapshot(snapshot, observedPollTuple, revAtRefreshStart)`); typed `404 thread_not_found` → `handleAuthoritativeThreadDeleted(threadId = T_s)` (plus history refresh if `view == HISTORY`, and `unresolvedRecoveryJob` if `polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()`).
     - **Direct `POST /threads/{T_s}/stop` typed `404 thread_not_found` (`R16-M3`):** after `finally` releases `mutatingCountByThread[T_s]`, delegates to `handleAuthoritativeThreadDeleted(threadId = T_s, attemptIdToReconcile = reqAttemptId)`.
     - **`409 stop_in_progress` (`R13-M2` — treated as unconfirmed stop across all poll states):** because `/stop` may time out before acquiring `coordinator.lock` or while finalization is still running, `AssistantStore` calls `registerAcceptedAttempt(T_s, reqAttemptId)`, posts `"Stop not yet confirmed — rechecking turn status…"` (keeping `STOP` available while non-terminal!), and **after** releasing `mutatingCountByThread[T_s]`:
       - if `polledAttemptId == reqAttemptId`: clears `isStalledPoll = false`, resets `pollStartedAtMs = elapsedRealtime()`, increments `pollGeneration`, and restarts `pollJob` immediately at tick 0;
       - else if `polledAttemptId == null`: starts `unresolvedRecoveryJob` immediately (`GET /active` + `reconcileAttemptById(reqAttemptId)` + fenced refresh of `T_s` if selected, routing typed `404 thread_not_found` through `handleAuthoritativeThreadDeleted(T_s)`);
       - else (`polledAttemptId != reqAttemptId`): runs `reconcileAttemptById(reqAttemptId)` + fenced `fetchLiveThread(T_s)` (routing typed `404 thread_not_found` through `handleAuthoritativeThreadDeleted(T_s)`) so `reqAttemptId` is checked even when another poll `B` owns `polledAttemptId`!
   - **On `onTurnAccepted(admission, canNavigate: Boolean, capturedIntentGen: Long)` & `unresolvedRecoveryJob` (`R15-M2`, `R17-M2..M3`):**
     1. Calls `registerAcceptedAttempt(admission.threadId, admission.attemptId, admission.messageId)`.
     2. **Tombstone guard before any optimistic install or navigation (`R17-M2`):** **if `admission.threadId in deletedIds`**, skips poll/stub installation and navigation completely (preserving any unrelated active poll `B`!) and delegates immediately to `handleAuthoritativeThreadDeleted(threadId = admission.threadId, attemptIdToReconcile = admission.attemptId)` (reconciling `admission.attemptId`'s historical receipt and redirecting `-> NEW_THREAD` if `view == THREAD && selectedThreadId == admission.threadId`).
     3. **Else if `polledAttemptId == null || polledAttemptId == admission.attemptId`:** increments `pollGeneration` and `threadRevisionByThread[admission.threadId]`, sets `pollStartedAtMs = elapsedRealtime()`, `isStalledPoll = false`, navigates to `THREAD(admission.threadId)` (`selectedThreadId = admission.threadId`) iff `canNavigate && viewIntentGeneration == capturedIntentGen`, installs `activeStub`, and starts tick-0 live `pollJob`.
     4. **Else (`B = polledAttemptId`, `B != admission.attemptId`, is active):** captures `(observedPollTuple, targetRev = threadRevisionByThread[admission.threadId] ?: 0L)` and runs `fetchLiveThread(admission.threadId)`:
        - Live (`!TurnStatus.fromWire(latest.status).isTerminal && latest.attemptId == admission.attemptId`) → `tryAdoptLiveAttempt(..., liveSnapshotOrNull = snapshot, observedPollTuple, targetRev, canNavigate, capturedIntentGen)`.
        - Terminal/superseded → `val res = reconcileAttemptById(admission.attemptId)`, then `tryPublishSnapshot(snapshot, observedPollTuple, targetRev + if (res.bumpedThreadId == admission.threadId) res.revDelta else 0L)`.
        - **Typed `404 thread_not_found` (`R15-M2`):** delegates to `handleAuthoritativeThreadDeleted(threadId = admission.threadId, attemptIdToReconcile = admission.attemptId)` — tombstoning `admission.threadId`, purging cache/history, settling `admission.attemptId`'s receipt, redirecting `THREAD -> NEW_THREAD` if `view == THREAD && selectedThreadId == admission.threadId`, and leaving unrelated active poll `B` (`polledThreadId != admission.threadId`) untouched!
        - Transient error → retries (`1s`, `2s`, up to 3 attempts while `polledAttemptId != null && admission.attemptId in unresolvedAttemptIds`); once `polledAttemptId == null`, `unresolvedRecoveryJob` takes over immediately!
     5. **Single-flight `unresolvedRecoveryJob` & foreground `onStart` recovery (`R17-M3`, `R18-M1..M2`):**
        - **On foreground `onStart`:** queries `GET /active` (`tryAdoptLiveAttempt` if non-null; if `polledAttemptId != null` remains owned by `T_p`, restarts `pollJob` at tick 0 via `++pollGeneration`; if `polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()`, runs `unresolvedRecoveryJob`), and **unconditionally** evaluates `val sel = selectedThreadId; if (view == THREAD && sel != null && polledThreadId != sel && sel !in deletedIds) refreshSelectedUnpolledThread(sel)` — including when `GET /active` returns idle `null` and `unresolvedAttemptIds.isEmpty()`, and regardless of whether `viewingThread` was `null`, stale, or `running`!
        - **Single-flight `unresolvedRecoveryJob`:** whenever foregrounded and `polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()`, loops (`0s`, `1s`, `2s`, `4s` capped backoff up to `(config?.turnTimeoutSec ?: 360) * 1_000L + 15_000L`) querying `GET /active` (`tryAdoptLiveAttempt`) + `reconcileAttemptById` for each id in `unresolvedAttemptIds`, running `refreshSelectedUnpolledThread(sel)` whenever `val sel = selectedThreadId; view == THREAD && sel != null && polledThreadId != sel && sel !in deletedIds`, and setting `isStalledPoll = true` (`RECHECK`) if errors exhaust the ceiling while `unresolvedAttemptIds.isNotEmpty()`.
   - **Live `pollJob` cadence, stalled-poll ceiling, `UNKNOWN`, & `RECHECK` (`R12-M5`, `R15-M1..M2`):**
     - Polls `fetchLiveThread(T_p)` every `1_000ms` (with `1s -> 2s -> 4s` capped backoff on transport/`5xx` errors). `TurnStatus.UNKNOWN` is treated as non-terminal (never cached as terminal and never clears `pollJob`).
     - **Monotonic stalled-poll ceiling:** `pollDeadlineMs = pollStartedAtMs + (config?.turnTimeoutSec ?: 360) * 1_000L + 15_000L`. If continuous transport/`5xx` errors, `TurnStatus.UNKNOWN`, or non-terminal `pending`/`running` reaches `elapsedRealtime() >= pollDeadlineMs`, `pollJob` sets `isStalledPoll = true` and exits its loop **while keeping `(polledThreadId, polledAttemptId)` installed** so `STOP(polledAttemptId)` and `RECHECK` remain available!
     - **`recheckActivePoll()` (`RECHECK` action):** clears `isStalledPoll = false`; if `polledAttemptId != null`, increments `pollGeneration`, resets `pollStartedAtMs = elapsedRealtime()`, and restarts `pollJob` immediately at tick 0 on `(polledThreadId, polledAttemptId)` (whose tick 0 settles via `/attempts/{id}` if the turn finished or was superseded/deleted while stalled!); else if `unresolvedAttemptIds.isNotEmpty()`, restarts `unresolvedRecoveryJob` immediately.
     - **Poll tick `(T_p, A_p, gen, revAtFetch, intentGenAtFetch)` transitions (`R15-M1`, `R16-M2`):**
       - Matching `A_p`: **iff `(polledThreadId, polledAttemptId, pollGeneration) == (T_p, A_p, gen)`**: (a) `T_p in deletedIds` → increment `pollGeneration` + clear `(pollJob, polledThreadId, polledAttemptId)` + clear `activeStub` iff `activeStub?.attemptId == A_p` (and redirect if `view == THREAD && selectedThreadId == T_p`); (b) `(mutatingCountByThread[T_p] ?: 0) > 0 || (threadRevisionByThread[T_p] ?: 0L) != revAtFetch` → drop stale snapshot & schedule fresh tick; (c) non-terminal → update `activeStub` + `viewingThread` (`selectedThreadId == T_p`); (d) terminal → call `tryPublishSnapshot(snapshot, (T_p, A_p, gen), revAtFetch, clearPollIfMatchesTuple = true)`, which performs transcript publication, revision advance, terminal attempt observation, and fenced poll + `activeStub` release (`++pollGeneration`, clearing `pollJob`, `polledThreadId`, `polledAttemptId`, and matching `activeStub`, plus `unresolvedRecoveryJob` wakeup) in **one single non-suspending Step-1 commit** before Step 2's Room cache write!
       - `404 thread_not_found`: delegates to `handleAuthoritativeThreadDeleted(threadId = T_p, expectedPollTupleToClear = Triple(T_p, A_p, gen), attemptIdToReconcile = A_p)` (`R13-M5`, `R15-M2`, `R16-M3`).
       - Superseding `latest.attemptId != A_p` (`R16-M2` — `activeStub` cleanup strictly inside the `(T_p, A_p, gen)` generation fence!): `val res = reconcileAttemptById(A_p)` (`val expectedRev = revAtFetch + if (res.bumpedThreadId == T_p) res.revDelta else 0L`); **after resume, first verifies `Triple(polledThreadId, polledAttemptId, pollGeneration) == Triple(T_p, A_p, gen)`** (if a newer generation — including a same-attempt `RECHECK` or `onStart` restart! — took over while `reconcileAttemptById(A_p)` was suspending, returns immediately without touching `activeStub` or `pollJob`!). **When `(polledThreadId, polledAttemptId, pollGeneration) == (T_p, A_p, gen)` holds**: (a) `T_p in deletedIds` → increment `pollGeneration` + clear `(pollJob, polledThreadId, polledAttemptId)` + clear `activeStub` iff `activeStub?.attemptId == A_p`; (b) `(mutatingCountByThread[T_p] ?: 0) > 0 || (threadRevisionByThread[T_p] ?: 0L) != expectedRev` → drop stale snapshot & schedule fresh tick (keeping `activeStub` until the fresh tick resolves); (c) `!TurnStatus.fromWire(latest.status).isTerminal` → atomically adopt `latest` (`++pollGeneration`, `pollStartedAtMs = elapsedRealtime()`, `registerAcceptedAttempt`, `polledAttemptId = latest.attemptId`, replace `activeStub`, `++threadRevisionByThread[T_p]`, `viewingThread = snapshot` iff `view == THREAD && selectedThreadId == T_p`); (d) terminal `latest` → call `tryPublishSnapshot(snapshot, (T_p, A_p, gen), expectedRev, clearPollIfMatchesTuple = true)` (clearing `activeStub` + poll together inside Step 1's single non-suspending commit before Step 2's Room cache write).

**Total View-Transition Matrix:**

| Event \ current view | `NEW_THREAD` | `THREAD` (`selected = T_v`) | `HISTORY` |
|---|---|---|---|
| `initialize` (`/config` 404) | stay, render `disabledError` | stay, render `disabledError` | stay, render `disabledError` |
| `initialize` finds `GET /active` = `T_a` (pre-request `revSnapshotAtStart`) | `tryAdoptLiveAttempt(T_a, ..., revSnapshotAtStart[T_a], canNavigate = true, capturedIntentGen)` (→ `THREAD(T_a)` iff adopted & `viewIntentGeneration == capturedIntentGen` at commit; `handleAuthoritativeThreadDeleted(T_a, attemptIdToReconcile = A_a)` on `404`; else stay) | `tryAdoptLiveAttempt(T_a, ..., canNavigate = false, capturedIntentGen)` (stay; runs `refreshSelectedUnpolledThread(T_v)` whenever `polledThreadId != T_v && T_v !in deletedIds` after cross-thread adoption; `handleAuthoritativeThreadDeleted` on `404`) | `tryAdoptLiveAttempt(T_a, ..., canNavigate = false, capturedIntentGen)` (stay; `handleAuthoritativeThreadDeleted` on `404`) |
| `startThread` / `forkThread` (`201`, captured `launchGen`) | `onTurnAccepted(admission, canNavigate = true, launchGen)` (short-circuits to `handleAuthoritativeThreadDeleted` without poll/nav if `admission.threadId in deletedIds`; else → `THREAD(new)` (`selectedThreadId = new`) iff adopted & `viewIntentGeneration == launchGen` at commit; if `B` active, runs non-evicting probe with `1s`/`2s` retries + `handleAuthoritativeThreadDeleted` on `404`, handing off to `unresolvedRecoveryJob` once poll slot clears; typed `404` on `forkThread(source)` routes `source` to `handleAuthoritativeThreadDeleted`) | `onTurnAccepted(admission, canNavigate = true, launchGen)` (same) | `onTurnAccepted(admission, canNavigate = true, launchGen)` (same) |
| `sendMessage` / `retryTurn` on `T_t` (`201` or typed `404`, captured `launchGen`) | `201`: `onTurnAccepted(admission, canNavigate = false, launchGen)` (short-circuits to `handleAuthoritativeThreadDeleted` if `T_t in deletedIds`; else stay; if `B` active, runs non-evicting probe with `1s`/`2s` retries + `handleAuthoritativeThreadDeleted` on `404`, handing off to `unresolvedRecoveryJob` once poll slot clears). Direct `POST` `404`: `handleAuthoritativeThreadDeleted(T_t)` | same (`201` updates stub iff adopted & `selectedThreadId == T_t`; `handleAuthoritativeThreadDeleted` redirects `-> NEW_THREAD` if `T_t` tombstoned/deleted while `selectedThreadId == T_t`) | same |
| Launch `409` `busy` (`T_b`, `A_b`, `launchGen`) | **after** exiting command's `mutatingCountByThread`: register `A_b`, capture fresh `(observedPollTuple, revAtBusyRefresh)`, fetch `T_b` → `tryAdoptLiveAttempt(..., canNavigate = true, launchGen)` if live, `tryPublishSnapshot(..., selectIfIntentMatchesGen = launchGen)` if terminal, or `handleAuthoritativeThreadDeleted(T_b, attemptIdToReconcile = A_b)` on `404` + event | same | same |
| Launch `409` (`stale_proposal` / `attempt_mismatch` / `unresumable_thread` / `invalid_retry_state` / `thread_active`) | stay + preserve draft + clear replay + event | stay + preserve draft + clear replay + event + fenced live-refresh `T_v` (`tryAdoptLiveAttempt` if live, `tryPublishUnpolledThreadSnapshot` / `tryPublishSnapshot` if terminal, `handleAuthoritativeThreadDeleted(T_v)` on `404`!) | stay + clear replay + event |
| Launch deterministic `422` (`validation_error` / `schema_validation`) | stay + preserve draft + **clear `PendingReplaySubmission`** + event | stay + preserve draft + **clear `PendingReplaySubmission`** + event | stay + **clear `PendingReplaySubmission`** + event |
| Launch transport / timeout / `5xx` error | stay + preserve draft + **retain `PendingReplaySubmission`** + event | stay + preserve draft + **retain `PendingReplaySubmission`** + event | stay + **retain `PendingReplaySubmission`** + event |
| Local `Cancel` during `SyncingPreTurn` | stay, `submission = null`, preserve draft | stay, `submission = null`, preserve draft | stay, `submission = null` |
| Live poll tick on `T_p` (matching `attemptId`, non-terminal) | stay, update `activeStub` | update `viewingThread` iff `selectedThreadId == T_p` | stay |
| Live poll tick on `T_p` (matching `attemptId`, terminal) | stay; `tryPublishSnapshot(..., clearPollIfMatchesTuple = true)` (Step 1 synchronously publishes + clears poll & stub before Step 2 Room write!); Coach sync once per attempt | same (updates `viewingThread` iff `selectedThreadId == T_p` in Step 1) | same + refresh history |
| Live poll tick on `(T_p, A_p, gen, rev)` (`latest.attemptId != A_p`) | reconcile `A_p`; **after resume, iff `(polledThreadId, polledAttemptId, pollGeneration) == (T_p, A_p, gen)`** (no-op on both poll and `activeStub` if `gen` changed!): (a) `T_p in deletedIds` → clear poll + matching `activeStub`; (b) mutated/rev-mismatch → drop & schedule fresh tick; (c) `latest` non-terminal → adopt `latest` (replace `activeStub`); (d) `latest` terminal → `tryPublishSnapshot(..., clearPollIfMatchesTuple = true)` (Step 1 synchronously publishes + clears poll & stub before Step 2 Room write!) | same (in (c)/(d) updates `viewingThread` **iff `selectedThreadId == T_p`**; none in (a)/(b) or tuple mismatch) | same + refresh history |
| Poll `404` `thread_not_found` on `(T_p, A_p, gen)` | `handleAuthoritativeThreadDeleted(T_p, expectedPollTupleToClear = (T_p, A_p, gen), attemptIdToReconcile = A_p)` (synchronous tombstone + poll/stub clear + purge + reconcile + event) | same + → `NEW_THREAD` (`selectedThreadId = null`) **whenever `selectedThreadId == T_p` at commit** (covering mid-reconcile reselection too!) | same + refresh history |
| Poll unclassified `404` | stop poll + recheck `/config` (`disabledError`) | stop poll + recheck `/config` (`disabledError`) | stop poll + recheck `/config` (`disabledError`) |
| `stopTurn(T_s, reqAttemptId)` (`200`, typed `404`, or `409 stop_in_progress`) | `200`: consume `StopTurnResponseDto` + reconcile `reqAttemptId`; clear poll **iff `polledAttemptId == reqAttemptId`** (stub **iff `activeStub?.attemptId == reqAttemptId`**); release mutation count, capture `(observedPollTuple, revAtRefreshStart)`, refresh `T_s`: `tryAdoptLiveAttempt` if non-terminal, `tryPublishUnpolledThreadSnapshot` (when `polledThreadId != T_s`) / `tryPublishSnapshot` if terminal, `handleAuthoritativeThreadDeleted(T_s)` on `404`. Direct `POST` `404`: `handleAuthoritativeThreadDeleted(T_s, attemptIdToReconcile = reqAttemptId)`. `409 stop_in_progress`: unconfirmed stop — register `reqAttemptId`, restart tick-0 poll (if `polledAttemptId == reqAttemptId`) / `unresolvedRecoveryJob` (if `null`) / `reconcileAttemptById` + refresh (if `!= reqAttemptId`, `handleAuthoritativeThreadDeleted(T_s)` on `404`) + event | same (updates `viewingThread` iff `selectedThreadId == T_s` and fence holds; redirects `-> NEW_THREAD` on `404` when `selectedThreadId == T_s`) | same + refresh history |
| `dismissProposal(T_v)` (`200` or typed `404`) | n/a | `200`: stay on `THREAD(T_v)`, `proposalOpen = false`, **preserve draft**; typed `404`: `handleAuthoritativeThreadDeleted(T_v)` (→ `NEW_THREAD`) | n/a |
| `openThread(id)` (`Live`, `Cached`, or `404`) | short-circuit if `id in deletedIds`; else set `view = THREAD, selectedThreadId = id` (`++openGeneration`, `++viewIntentGeneration`); if `polledThreadId != id`, read fenced by per-thread `(capturedOpenGen, revAtStart)`: `Live` non-terminal adopts poll (retrying with fresh `(null, null, pollGeneration)` if unrelated `U` cleared mid-read, with `polledThreadId != id` fallback); `Live` terminal / `Cached` commits synchronously before Room write; **unified one-shot revision retry applies to both `Live` and `Cached`**; on `404 thread_not_found`, `handleAuthoritativeThreadDeleted(id)` (→ `NEW_THREAD` **whenever `selectedThreadId == id` at commit**) | same (keeps unrelated background poll untouched on `Cached` / `Live` terminal / `404`; replaces via reconciled `tryAdoptLiveAttempt` iff `id` is `Live` non-terminal) | same (keeps unrelated background poll untouched on `Cached` / `Live` terminal / `404`; replaces via reconciled `tryAdoptLiveAttempt` iff `id` is `Live` non-terminal) |
| `openNewThread` / `openHistory` | → target (`selectedThreadId = null`, `++openGeneration`, `++viewIntentGeneration`; **`pollGeneration` and `pollJob` untouched!**) | → target (`selectedThreadId = null`, `pollGeneration` and `pollJob` untouched!) | → target (`selectedThreadId = null`, `pollGeneration` and `pollJob` untouched!) |
| `deleteThread(id)` (`200` or typed `404`) | `200`: stay (tombstoned + purged); typed `404`: `handleAuthoritativeThreadDeleted(id)` | `200` or typed `404`: → `NEW_THREAD` (`selectedThreadId = null`) iff `selectedThreadId == id`, else stay | `200` or typed `404`: stay (filtered + tombstoned) |
| Stalled poll / `unresolvedRecoveryJob` ceiling (`RECHECK`) | re-enable `NEW` + show `RECHECK` | show `RECHECK` (plus `STOP(polledAttemptId)` if `polledAttemptId != null`) | show `RECHECK` |
| Background (`onStop`) / Foreground (`onStart`) | pause / resume poll (`GET /active` + `/attempts/{id}` + `unresolvedRecoveryJob` when `polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()`) | same + unconditional `refreshSelectedUnpolledThread(T_v)` whenever `polledThreadId != T_v && T_v !in deletedIds` (including idle `/active = null` and cross-thread replacement!) | same |

---

### 4. `:feature:assistant` — Complete Logbook UI Contract

All surfaces draw on `LogbookTheme.palette.paper` with 1dp `rule` / `ruleStrong` hairlines, Inter prose, IBM Plex Mono numerals/eyebrows, Barlow Condensed caps headings, `<= 2dp` corners, `>= 48dp` touch targets, and zero chat bubbles or nested cards.

1. **IME-stable compact layout & draft ownership:**
   - `isCompactWindow = LocalConfiguration.current.screenHeightDp < 480` (window container height **excluding** `WindowInsets.ime`, so opening/closing the soft keyboard in portrait never unmounts a focused inline `WellnessDenseField`).
   - `AssistantViewModel` owns `newThreadDraft` (free-form), `starterDrafts: Map<String, DraftState>` (one per starter id) and `threadDrafts: Map<Long, DraftState(text, revision)>`. `201` clears the submitted draft, and only that one, iff `current.revision == submittedRevision`; `Cancel` (`dismissProposal`), dialog `BACK`/Back, pre-sync local `Cancel`, `422`, `409`, and network errors preserve draft text.

2. **`NEW_THREAD` view:**
   - **Header:** `ASSISTANT` heading + `HISTORY` action (always enabled, even while a turn runs). When `polledThreadId != null`, a hairline `"TURN RUNNING — VIEW"` banner jumping to `THREAD(polledThreadId)` is the first item of the scrolling content.
   - **Provider & model strip:** available providers from `config.providers` (`AGY` · `CLAUDE` · `CODEX`; unavailable providers in `inkFaint`, non-selectable; empty `availableProviders` shows `"No AI CLI binary available on server"`).
   - **Starter list:** hairline-separated rows (`Move workout`, `Edit plan`, `Workout feedback`, `Progression` + custom starters). Each row is a plain button with no selected state, tagged `DETAILS` when `requiresInput` and `OPTIONAL NOTE` otherwise (TalkBack: "requires details" / "optional note"). Tapping one opens the **`StarterSheet`** for that starter (`openStarterId`); a tap is ignored while launch controls are disabled (rule below).
   - **`StarterSheet`** (Logbook modal sheet, same chrome as `ContinueThreadSheet`):
     - Starter label (`section`), its description, a mono meta line naming the provider and model selected on `NEW_THREAD` (`CLAUDE · FABLE`; provider only when the model is `null`), a `WellnessDenseField` bound to `starterDrafts[starterId]`, `BACK` and `SEND`.
     - `requiresInput == false` (`Workout feedback`, `Progression`): the field is optional and `SEND` is enabled when it is blank (starter → `SEND` is two taps). `requiresInput == true` (`Move workout`, `Edit plan`): `SEND` requires `message.isNotBlank()`.
     - `SEND` closes the sheet, then a fresh send runs `PreTurnSyncBarrier` → `POST /threads` with `starter_id` and the trimmed text (omitted when blank); an unchanged resend of a retained command replays it instead (§3 rule 2). `SEND` and `BACK` carry the rendered sheet's starter id and are ignored when another sheet has replaced it. Progress, local `CANCEL` and errors show on `NEW_THREAD` behind it (strip and snackbar), as for the fork sheets.
     - `201` clears that starter's draft iff its revision still equals the submitted one (§4.1). `BACK`, swipe-dismiss, local `CANCEL`, `422`, `409` and network errors keep it, and reopening the starter restores it. A starter send never touches `newThreadDraft`.
     - The sheet closes itself when its starter is no longer in `starters`, when the view leaves `NEW_THREAD`, or when launch controls become disabled.
   - **Composer:** free-form only. `SEND` requires `message.isNotBlank()` and never sends `starter_id`.
   - **Inline Submission Strip (shared verbatim with `THREAD` when `submission != null`):** on `NEW_THREAD` it is rendered directly under the header, outside the scrolling content, so it is visible wherever the screen is scrolled. While it shows, starter rows, provider/model selectors, text editing and `SEND` are disabled:
     - `SubmissionPhase.SyncingPreTurn`: `"Syncing latest workout data…"` + active **`CANCEL`** button (`canCancelLocally == true`; cancels `commandJob` locally with zero HTTP call and zero confirmation dialog, keeping `NEW_THREAD` and preserving the submitted draft).
     - `SubmissionPhase.Posting`: `"Submitting…"` with **`CANCEL`** disabled (`canCancelLocally == false` during the HTTP round-trip).
   - Launch controls (starter rows, composer `SEND`, sheet `SEND`) share one gate, `canLaunchNewThread(state)`: they disable while `isLoading`, while `disabledError != null`, while `submission != null || (polledThreadId != null && !isStalledPoll) || availableProviders.isEmpty()`, and while the selected provider is not one the server reports available.

3. **`THREAD` view (Logbook transcript):**
   - **Header & top bar:** Screen-level `AssistantHeader` renders the single `New` / `History` `InkTabRow` above `ThreadView` (staying enabled while a turn runs). Below it, `ThreadHeaderBar` renders the thread title + mono `meta` (`AGY · GEMINI-4-CARBON-HIGH`, plus `FORKED` if `forkedFromId != null`; pre-tick-0 stubs carry the accepted turn/fork's `(provider, model)` on `ActiveAttemptStub`) + `CONTINUE ON…` (enabled when `canLaunchTurnFromThread(state)` — i.e., `isIdleTerminalThread(state)` **and** `!(polledThreadId != null && !isStalledPoll)` — and `availableProviders.isNotEmpty()`). When `isStalledPoll` is true and no displayed running row already renders `RECHECK`, `ThreadView` renders the stalled `RECHECK` banner at the top of the view.
     - **Idle `CONTINUE ON…` (`ContinueThreadSheet`, `fork(action = "message")`):** opens a Logbook modal sheet with target `Provider` + `Model` selectors (restoring any retained lost-`201` `ReplayTarget.ForkThread` target for that action, or defaulting to the first available provider other than `viewingThread.provider`, falling back to `viewingThread.provider` if only one is available), a required `WellnessDenseField` (`message`, bound to `threadDrafts[threadId]`), `CONTINUE` (enabled when `message.isNotBlank()`), and `BACK`. Confirming runs `PreTurnSyncBarrier` → `POST /threads/{id}/fork` (`action = "message"`, `message = text.trim()`, `syncNote`) and routes the `201` through `onTurnAccepted` (navigating to `THREAD(newThreadId)` iff `onTurnAccepted` adopts `newThreadId` under its poll/live-probe rules **and** `viewIntentGeneration` still matches launch at commit time).
   - **Compact Pending-Requests Strip & Sheet:** Whenever `pendingReplays.isNotEmpty() && submission == null`, `AssistantScreen` renders a single `48dp` hairline summary row (`"1 UNCONFIRMED REQUEST — REVIEW"` / `"<N> UNCONFIRMED REQUESTS — REVIEW"`) opening a bounded, vertically scrollable `PendingReplaysSheet` where each entry identifies its conversation `sourceLabel` in prose and in its `Retry` / `Discard` accessibility descriptions (without crowding out the transcript or `STOP` in `< 480dp` landscape).
   - **Turn rows (`LazyColumn` anchored via JVM-tested `TranscriptScrollTracker.runPendingScroll` once per thread opening and once per newly admitted local attempt once that attempt's row is visible in the transcript — marking the anchor handled only after `scrollToItem` completes — while preserving manual reading position across cached-to-live expansions and routine poll updates; running rows carry unified `run-<attemptId>` keys across optimistic `201` stubs and live snapshots):**
     - **User turn:** `YOU · HH:MM` (`eyebrow`, plus `APPLY` tag when `action == "apply"`), `displayText` in `body` `ink`.
     - **Completed assistant turn:** `ASSISTANT · HH:MM` (`eyebrow`), body rendered via `:core:ui` `MarkdownBody`.
     - **Active submission / running row:**
       - `SubmissionPhase.SyncingPreTurn` / `SubmissionPhase.Posting`: renders the exact shared **Inline Submission Strip** (`"Syncing latest workout data…"` + local **`CANCEL`**, then `"Submitting…"` with `CANCEL` disabled).
       - Server `pending` / `running`: static `1dp` top-and-bottom Logbook hairlines (no infinite animations) + discrete `1s` elapsed clock from `startedAt` + `progressStep` + **`STOP`** button (`RecoverOnProvider` and `retryLatestTurn` capture `sourceAction` from the confirmed source row and retain `stubAction` across replays — defaulting to `"apply"` when unknown — so recovering a failed `Apply` carries `action = "apply"` even across navigation before dispatch; an open Stop dialog upgrades to the partial-write warning if a live snapshot reveals `action == "apply"`, keeps the upgraded dialog open if a stale read-only confirmation fires, and rechecks `acknowledgedAction` on `AssistantStore`'s control dispatcher). Tapping `STOP` opens a Logbook confirmation `AlertDialog` bound to `(threadId, attemptId, action)`:
         - `action == "apply"`: `"Stop applying changes?"` / `"Stopping while changes are being written may leave your workout plan or plan files partially updated."` (`Keep running` / `Stop turn`).
         - `action == "message"`: `"Stop current turn?"` / `"The assistant will stop generating this response."` (`Keep running` / `Stop turn`).
     - **Failed / cancelled assistant turn (`status in {"failed", "cancelled"}`):** monochrome `!` / `CANCELLED` eyebrow + `errorMessage`. Recovery buttons render **only** when `msg.id == viewingThread.messages.lastOrNull()?.id` (strictly on the latest row of the thread, never on historical superseded failed rows!), `canLaunchTurnFromThread(state)` (`!viewingIsStaleCache`, terminal thread, `submission == null`, and no healthy active poll on any thread):
       - **`RETRY`** (intentionally shown in UI only when `msg.status == "failed"`, `canUseThreadProvider(config, viewingThread.provider)`, and `msg.ordinal < 3 || viewingThread.resumable` — user-stopped `cancelled` turns offer `CONTINUE ON…` rather than in-place `RETRY`, even though server `/retry` accepts both; labeled `RETRY APPLY` when `msg.action == "apply"`, sending `expected_attempt_id = msg.attemptId`),
       - **`CONTINUE ON…`** (shown when `msg.status in {"failed", "cancelled"}` and `availableProviders.isNotEmpty()`, opening provider/model picker — restoring any retained lost-`201` `ReplayTarget.ForkThread` target — and sending `fork(action = "recover", expected_attempt_id = msg.attemptId)`).
       - When `viewingThread.resumable == false` or `viewingIsStaleCache == true`, the bottom `Send` composer is hidden so the user cannot hit `409 unresumable_thread` (when `resumable == true`, the bottom `Send` composer stays available so the user can type a read-only revision prompt after a failed `Apply`!).
   - **Adaptive Proposal & Reply Composer (`isIdleTerminalThread(state)` — launch controls additionally gated by `canLaunchTurns = !(polledThreadId != null && !isStalledPoll)`, while `CANCEL` = `dismissProposal` stays enabled whenever `isIdleTerminalThread(state)`):**
     - **Every proposal callback carries the rendered `(threadId, proposalMessageId)`** (and modal/stop/delete confirmations carry the rendered modal/attempt/thread identity), rejecting stale taps if a background refresh published a newer proposal or attempt before recomposition, and revalidating known preconditions on `AssistantStore`'s control dispatcher before starting sync and before fresh POSTs (while keeping exact-body `PendingReplaySubmission` replays eligible).
     - **Proposal-bound cross-provider apply (`APPLY ON…` → `ApplyOnProviderSheet`, `fork(action = "apply")`):** available whenever `viewingThread.proposalOpen == true` (even if the current thread's provider later hit quota!), capturing `(threadId, capturedProposalId = viewingThread.proposalMessageId!!)` at sheet-open time (auto-closing if `viewingThread.proposalMessageId != capturedProposalId`), restoring any retained lost-`201` fork target (preserving non-default models across same-provider taps), offering target `Provider` + `Model` selectors + optional adjustment `WellnessDenseField` (`message`, bound to `threadDrafts[threadId]`) + `APPLY` + `BACK`, posting `fork(action = "apply", proposalMessageId = capturedProposalId, message = note.ifBlank { null }, syncNote)`, synchronously fencing the consumed `(sourceId, capturedProposalId)` across `viewingThread`, `history`, pre-admission `GET /threads` responses, and `payload_cache` upon `201`, refreshing the unpolled source thread snapshot even when unselected while preserving the new fork's poll, and routing `201` through `onTurnAccepted`.
     - **`proposalOpen == true`, `!isCompactWindow` (`screenHeightDp >= 480`):**
       - Inline `WellnessDenseField` (`NAKED` skin, bound to `threadDrafts[threadId]`, placeholder `"Optional note for Apply, or type a reply…"`, shown when `viewingThread.resumable`, enabled when `canLaunchTurns`)
       - `[APPLY]` (sends `action = "apply"`, `proposal_message_id = renderedProposalMessageId`, `message = draft.ifBlank { null }` — **1 tap** when blank!, shown when `viewingThread.resumable`, enabled when `canLaunchTurns`) · `[APPLY ON…]` (opens `ApplyOnProviderSheet`, enabled when `canLaunchTurns && availableProviders.isNotEmpty()`) · `[SEND]` (shown when `viewingThread.resumable`, enabled when `canLaunchTurns && draft.isNotBlank()`, sends read-only `action = "message"`) · `[CANCEL]` (sends `dismissProposal(renderedProposalMessageId)`, keeps draft).
     - **`proposalOpen == true`, `isCompactWindow` (`screenHeightDp < 480`):**
       - Compact strip `[APPLY…]  [APPLY ON…]  [REPLY…]  [CANCEL]` (`APPLY…` captures `(threadId, renderedProposalMessageId)` at open, auto-closes if `viewingThread.proposalMessageId` changes, and offers optional `WellnessDenseField` + `APPLY` + `BACK`; `APPLY ON…` opens `ApplyOnProviderSheet`; `REPLY…` opens reply dialog with `SEND` + `BACK` when `resumable`; `CANCEL` calls `dismissProposal`).
     - **`proposalOpen == false`, `viewingThread.resumable`, `!isCompactWindow`:** inline `WellnessDenseField` + `[SEND]` (enabled when `canLaunchTurns && draft.isNotBlank()`).
     - **`proposalOpen == false`, `viewingThread.resumable`, `isCompactWindow`:** compact `[REPLY…]` strip (enabled when `canLaunchTurns`) opening reply dialog.

4. **`HISTORY` view:**
   - Hairline-separated rows with distinct sibling `Role.Button` open and title-labelled delete (`"Delete conversation, <title>"`) accessibility targets: title, mono timestamp, `PROVIDER` tag, status mark (`Completed` / `PENDING` / `RUNNING` / `Cancelled` / `Failed`), and `✕` delete button (gated by shared `canDeleteHistoryThread(state, row.id)` hiding `pending`/`running` and any locally polled/stubbed thread, confirmed via `AlertDialog` and revalidated on the store control dispatcher).

---

## Dependencies

- Touch points across modules: `:core:ble` (`HrCaptureController`), `:core:data` (`ServerSessionGate`, `SyncScheduler`, `CoachSyncStore`, `JournalSyncStore`, `PayloadCacheDao`, `assistant/*`), `:core:ui` (`MarkdownBody`), `:feature:assistant`, and `:app` (`ServiceHrCaptureController`, `HrCaptureService`, `WellnessBoot`, `ServerSwitcher`, `AppModule`, `WellnessApp`).

---

## Tests

| Suite | Cases |
|---|---|
| `:core:data` `AssistantGoldenFixtureTest` | Shared `../test/assistant/golden/` fixtures pinning **all 13 endpoints**, all 6 request DTOs (including `expected_attempt_id`), all response DTOs, and **every** error shape (`thread_not_found`, `starter_not_found`, `attempt_not_found`, `busy`, `stale_proposal`, `unresumable_thread`, `invalid_retry_state`, `attempt_mismatch`, `stop_in_progress`, `request_id_conflict`, `thread_active`, `validation_error`, schema `422` array, and bare unmounted `404`). |
| `:core:data` `PreTurnSyncBarrierTest` | Coach, Journal, and HR (`awaitPendingStop -> awaitQuiescence -> awaitFlushIfNeeded`) run concurrently so a `9s` stalled HR stop still retains Coach & Journal `FLUSHED` outcomes within `8s` and marks only HR timed out; caller cancellation (`Local Cancel`) rethrows `CancellationException` cleanly while app-owned flights survive waiter cancellation; external `ForceSync` flight awaited; `withDispatchTicket` + `gate.markClosed()` paused at dispatch boundary blocks post-close Ktor entry. |
| `:core:data` `AssistantRepositoryTest` | `fetchLiveThread` & `fetchAttemptReceipt` never read cache; numeric `thread_<digits>` prune spares `thread_list`/`config`/`starters`/`ui_prefs`; raw `JsonArray` delete filter and consumed-proposal fence (`markProposalConsumedInCache`, `currentConsumedProposals`, and single-write `cacheAcceptedTerminalThread` sanitization) preserve `proposal_open: false`, newer proposal IDs, and unknown fields; `historyWithProvenance` distinguishes live `200` vs offline/superseded fallbacks; `historyMutex` serializes list commit + prune + delete. |
| `:core:data` `AssistantStoreTest` | Complete view-transition matrix (including delayed `201` after `viewIntentGeneration` navigation, `openNewThread`/`openHistory` keeping `pollGeneration` intact, `stopTurn` completing after navigating away + direct `stopTurn` `404`, `409 stop_in_progress` resuming poll, `409 stale_proposal` refresh `404`, `openThread` while unrelated poll `U` settles + direct `openThread` `404`, same-thread `409 busy` after mutation exit, and local `Cancel` in `NEW_THREAD`); **replayed/delayed immutable `201` arriving after `admission.threadId` is tombstoned in `deletedIds` reconciles the receipt without installing a poll/stub or navigating to the deleted thread**; **foreground `onStart` / cross-thread replacement (`A -> B` both when `A` is selected and when `C` is selected, plus idle `/active = null`) refreshes `selectedThreadId` via `tryPublishUnpolledThreadSnapshot` — including when unrelated poll `B` finishes and clears while `refreshSelectedUnpolledThread(A)` is suspended!**; **superseded poll tick suspended in `reconcileAttemptById(A_p)` across a same-attempt `RECHECK`/`onStart` restart never clears the new generation's `activeStub`**; **delayed typed `404` on `X` while a newer attempt `P_x` is polled on `X` clears `P_x`'s poll + `activeStub` together, reconciles `P_x`'s receipt, and redirects if `selectedThreadId == X` while preserving any unrelated poll `B`**; **terminal poll `A` suspended in Step-2 Room write while newer poll `C` starts never clears `C` (`clearPollIfMatchesTuple` releases `A` in Step 1)**; **delayed `201` probe for `A` returning typed `404 thread_not_found` while `B` is polled routes through `handleAuthoritativeThreadDeleted` (tombstoning `A` and redirecting if `selectedThreadId == A` while keeping `B` intact)**; **newer live poll `B` adopted before historical `A`'s replayed `201` arrives (reconciles `A` without evicting `B`)**; **same-thread poll `C` both adopted and settled while `openThread` / post-`stopTurn` refresh is suspended (`threadRevisionByThread` blocks stale overwrite)**; **`201` for `A` while `B` is polled + transient probe error + `B` settling + `unresolvedRecoveryJob` retry exhaustion -> `isStalledPoll = true` -> `RECHECK` recovery**; superseded poll suspending in `reconcileAttemptById` uses exact `revDelta` (`0L` vs `1L`) and `threadRevisionByThread` fence; `PendingReplaySubmission` lost-`201` replay (cleared on `422`, retained on `5xx`/timeout); `mutatingCountByThread` overlapping-GET fence; `thisJob === commandJob` local-cancel owner check; live-poll deadline across continuous `5xx`/`UNKNOWN` + `RECHECK` restart. |
| `:feature:assistant` `AssistantUiLogicTest` & `AssistantViewModelTest` | JVM unit and `AssistantViewModel` <-> `AssistantStore` integration tests covering `AssistantFormat.elapsedClockFlow` virtual-time ticker, `!isCompactWindow` >= 480dp vs `isCompactWindow` < 480dp `ComposerMode`, healthy-poll thread-launch gating, `TranscriptScrollTracker.runPendingScroll` (initial open, cached-to-live expansion preserving manual scroll position, direct failed-to-running `Retry`, intermediate state with admitted ID before row render, and retry after cancelled scroll) + unified `run-<attemptId>` keys, latest-row-only failed `Retry` / `Continue on…` + Turn-2+ `resumable` gating, rendered `(threadId, proposalMessageId)` callback fencing, per-slot lost-`201` retention across unrelated edits/submissions + same-provider tap model preservation + blocked changed recovery target + `23h` monotonic replay expiry + in-flight `Discard` reservation + conversation-identified replay labels + `ForkThread` replay survival across source deletion, explicit `retryPendingReplay(clientRequestId)` for lost `sendMessage(apply)` and `fork(apply)` across consumed proposals, thread switches, and unrelated healthy polls, captured `sourceAction` across pre-dispatch navigation + pre-tick-0 read-only `StopConfirmationState` keeping the upgraded partial-write dialog open across both live publication and the queued control-dispatcher gap, unselected source refresh on `fork(apply)` with fork tick-0 blocked + synchronous local invalidation + pre-admission `History` consumed-proposal fencing, live `History` contradicting `knownFactsByThread` during `PreTurnSyncBarrier`, rejected delayed running source GET preserving terminal delete eligibility, `NEW_THREAD` `SyncingPreTurn` local `Cancel`, `draftRevision` preservation across late `201` edits, and the `StarterSheet` flow: open refused while launch controls are disabled, the `POST /threads` body per starter type (required and optional input, blank text omitted), `201` clearing only the submitted starter's draft, drafts kept on `BACK`, local `Cancel` and errors, lost-`201` resend reusing the request id, and a free-form send that never carries `starter_id`. |
| Headless `wellness_test` emulator manual device gate | Composed Logbook layouts, 6-tab `ScrollableNavigationBar` & single-node merged accessibility (`uiautomator dump` at `1.0x` and `1.3x` font scale), portrait IME focus stability on `WellnessDenseField`, `< 480dp` landscape `CompactApply` dialog preserving draft text through `Apply`, one-line `ASSISTANT` label in the 5-tab `StandardNavigationBar` at `360dp` width and `1.3x` font scale, live `NEW_THREAD` starter -> `StarterSheet` -> `SEND` -> pinned sync strip -> failure -> `RETRY` -> stepped elapsed clock + `STOP` + progress step -> `MarkdownBody` + `ProposalComposer` -> `History` -> `Back`, and clean `adb logcat -b crash -d` (recorded runs logged in local `plans/` review logs). |

---

## Open Questions

None.
