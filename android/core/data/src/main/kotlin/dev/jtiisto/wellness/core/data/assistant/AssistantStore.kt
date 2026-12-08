package dev.jtiisto.wellness.core.data.assistant

import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.jtiisto.wellness.core.data.network.isNetworkError
import dev.jtiisto.wellness.core.data.sync.DebugLog
import dev.jtiisto.wellness.core.data.sync.ServerSessionClosedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

enum class AssistantView {
    NEW_THREAD,
    THREAD,
    HISTORY,
}

sealed interface SubmissionPhase {
    val label: String
    val canCancelLocally: Boolean

    data class SyncingPreTurn(
        override val label: String = "Syncing latest workout data…",
    ) : SubmissionPhase {
        override val canCancelLocally: Boolean = true
    }

    data class Posting(
        override val label: String = "Submitting…",
    ) : SubmissionPhase {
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
    val provider: String? = null,
    val model: String? = null,
)

data class PendingReplayInfo(
    val clientRequestId: String,
    val target: ReplayTarget,
    val draftRevision: Long,
    val stubAction: String,
    val sourceLabel: String = "",
    val replayDeadlineMs: Long = Long.MAX_VALUE,
    val isExpired: Boolean = false,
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
    val pendingReplays: List<PendingReplayInfo> = emptyList(),
    val lastAdmittedAttemptByThread: Map<Long, String> = emptyMap(),
    val history: List<ThreadSummaryDto> = emptyList(),
    val isLoading: Boolean = true,
    val disabledError: String? = null,
    val isStalledPoll: Boolean = false,
) {
    val pendingReplayInfo: PendingReplayInfo?
        get() = pendingReplays.lastOrNull()

    val pendingReplayTarget: ReplayTarget?
        get() = pendingReplayInfo?.target
}

/** Logical target of an idempotent `client_request_id` submission replay (`specs/assistant.md` §3.2). */
sealed interface ReplayTarget {
    data class CreateThread(
        val provider: String?,
        val model: String?,
        val starterId: String?,
        val message: String?,
    ) : ReplayTarget

    data class SendMessage(
        val threadId: Long,
        val action: String,
        val proposalMessageId: Long?,
        val message: String?,
    ) : ReplayTarget

    data class RetryTurn(
        val threadId: Long,
        val expectedAttemptId: String,
    ) : ReplayTarget

    data class ForkThread(
        val sourceThreadId: Long,
        val provider: String,
        val model: String?,
        val action: String,
        val proposalMessageId: Long?,
        val expectedAttemptId: String?,
        val message: String?,
    ) : ReplayTarget
}

data class PendingReplaySubmission(
    val clientRequestId: String,
    val target: ReplayTarget,
    val encodedBody: String,
    val draftRevision: Long,
    val stubAction: String = AssistantStore.ACTION_MESSAGE,
    val stubDisplayText: String = "",
    val stubProvider: String? = null,
    val stubModel: String? = null,
    val sourceLabel: String = "",
    val replayDeadlineMs: Long = Long.MAX_VALUE,
    val mutatedThreadId: Long? = null,
    val sourceThreadFor404: Long? = null,
    val canNavigateOn201: Boolean = false,
    val onAccepted: (Long) -> Unit = {},
) {
    val isWriteCapable: Boolean
        get() = stubAction == AssistantStore.ACTION_APPLY ||
            (target as? ReplayTarget.SendMessage)?.action == AssistantStore.ACTION_APPLY ||
            (target as? ReplayTarget.ForkThread)?.action == AssistantStore.ACTION_APPLY

    fun isExpiredAt(nowMs: Long): Boolean = nowMs >= replayDeadlineMs

    fun toInfo(nowMs: Long = 0L): PendingReplayInfo = PendingReplayInfo(
        clientRequestId = clientRequestId,
        target = target,
        draftRevision = draftRevision,
        stubAction = stubAction,
        sourceLabel = sourceLabel,
        replayDeadlineMs = replayDeadlineMs,
        isExpired = isExpiredAt(nowMs),
    )
}

private sealed interface ReplaySlotKey {
    data object NewThread : ReplaySlotKey
    data class ThreadMessage(val threadId: Long) : ReplaySlotKey
    data class ThreadProposal(val threadId: Long, val proposalMessageId: Long?) : ReplaySlotKey
    data class ThreadRecovery(val threadId: Long, val expectedAttemptId: String?) : ReplaySlotKey
}

private data class KnownThreadFacts(
    val provider: String,
    val status: String,
    val resumable: Boolean,
    val proposalOpen: Boolean,
    val proposalMessageId: Long?,
    val latestAssistantOrdinal: Int?,
    val latestAssistantAttemptId: String?,
    val latestAssistantStatus: String?,
    val latestAssistantAction: String?,
    val observedAtSeq: Long,
)

data class AcceptedAttemptRef(
    val threadId: Long,
    val attemptId: String,
    val messageId: Long? = null,
)

data class ReconcileResult(
    val bumpedThreadId: Long? = null,
    val revDelta: Long = 0L,
)

/**
 * Single-threaded state machine, pre-turn sync coordinator, idempotent replay
 * buffer, and live poll / receipt recovery engine for the Assistant module
 * (`specs/assistant.md` v19 §3).
 */
class AssistantStore(
    private val repository: AssistantRepository,
    private val barrier: PreTurnSyncBarrier,
    private val events: AssistantEvents,
    private val debugLog: DebugLog,
    private val requestCoachSync: () -> Unit = {},
    scope: CoroutineScope,
    private val controlContext: CoroutineContext,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val newClientRequestId: () -> String = { UUID.randomUUID().toString() },
    private val observeLifecycle: (onStart: () -> Unit, onStop: () -> Unit) -> Unit = ::registerProcessLifecycle,
) {
    private val controlJob = SupervisorJob(scope.coroutineContext[Job])
    private val control = scope + controlContext + controlJob

    @Volatile
    private var stopped = false

    private val _state = MutableStateFlow(AssistantState())
    val state: StateFlow<AssistantState> = _state.asStateFlow()

    private val lifecycleRegistered = AtomicBoolean(false)

    // Confined strictly to [controlContext]:
    private var initDeferred: Deferred<Unit>? = null
    private var initTransientFailure = false
    private var isForeground = false
    private var lifecycleGeneration = 0L
    private var foregroundRecoveryJob: Job? = null

    // Three distinct generation counters — never conflated!
    private var viewIntentGeneration = 0L
    private var openGeneration = 0L
    private var pollGeneration = 0L
    private var historyLoadSeq = 0L
    private var highestPublishedHistorySeq = 0L
    private var factObservationSeq = 0L

    private var polledThreadId: Long? = null
    private var polledAttemptId: String? = null
    private var pollJob: Job? = null
    private var pollStartedAtMs: Long = 0L
    private var latestPolledSnapshot: ThreadDetailDto? = null

    private var commandInFlight = false
    private var commandJob: Job? = null
    private var inFlightReplayRequestId: String? = null
    private val pendingReplaysBySlot = linkedMapOf<ReplaySlotKey, PendingReplaySubmission>()
    private val pendingLocalAdmissionByThread = mutableMapOf<Long, String>()
    private var unresolvedRecoveryJob: Job? = null

    private val mutatingCountByThread = mutableMapOf<Long, Int>()
    private val threadRevisionByThread = mutableMapOf<Long, Long>()
    private val deletedIds = mutableSetOf<Long>()
    private val knownFactsByThread = mutableMapOf<Long, KnownThreadFacts>()
    private val consumedProposalIdsByThread = mutableMapOf<Long, MutableSet<Long>>()
    private val acceptedAttempts = linkedMapOf<String, AcceptedAttemptRef>()
    private val terminalObservedAttemptIds = mutableSetOf<String>()
    private val syncedAttemptIds = mutableSetOf<String>()

    private val unresolvedAttemptIds: Set<String>
        get() = acceptedAttempts.keys - terminalObservedAttemptIds

    /** Read latest pending replay snapshot on [controlContext] for diagnostic and unit-test assertions. */
    internal suspend fun awaitPendingReplay(): PendingReplaySubmission? =
        withContext(controlContext) { pendingReplaysBySlot.values.lastOrNull() }

    /** Read all retained pending replays on [controlContext]. */
    internal suspend fun awaitPendingReplays(): List<PendingReplaySubmission> =
        withContext(controlContext) { pendingReplaysBySlot.values.toList() }

    fun start() {
        if (stopped || !lifecycleRegistered.compareAndSet(false, true)) return
        observeLifecycle(
            { if (!stopped) onForeground() },
            { if (!stopped) onBackground() },
        )
    }

    suspend fun stopAndJoin() {
        stopped = true
        controlJob.cancelAndJoin()
    }

    suspend fun initialize() {
        if (stopped) return
        val deferred = withContext(controlContext) {
            initDeferred ?: control.async { runInitialize() }.also { initDeferred = it }
        }
        deferred.await()
    }

    fun onForeground() {
        if (stopped) return
        control.launch {
            if (stopped) return@launch
            isForeground = true
            val fgGen = ++lifecycleGeneration
            foregroundRecoveryJob?.cancel()
            foregroundRecoveryJob = null

            val init = initDeferred
            if (init == null) return@launch
            if (!init.isCompleted) {
                foregroundRecoveryJob = control.launch {
                    init.join()
                    if (!stopped && isForeground && lifecycleGeneration == fgGen) {
                        if (initTransientFailure) {
                            retryInitialize(fgGen)
                        } else {
                            runForegroundRecovery(fgGen)
                        }
                    }
                }
                return@launch
            }

            if (initTransientFailure) {
                foregroundRecoveryJob = control.launch {
                    retryInitialize(fgGen)
                }
                return@launch
            }

            foregroundRecoveryJob = control.launch {
                runForegroundRecovery(fgGen)
            }
        }
    }

    fun onBackground() {
        if (stopped) return
        control.launch {
            isForeground = false
            lifecycleGeneration += 1
            foregroundRecoveryJob?.cancel()
            foregroundRecoveryJob = null
            pollJob?.cancel()
            pollJob = null
            unresolvedRecoveryJob?.cancel()
            unresolvedRecoveryJob = null
        }
    }

    // ---- Provider / model & replay invalidation ----------------------------

    private fun slotKeyForTarget(target: ReplayTarget): ReplaySlotKey = when (target) {
        is ReplayTarget.CreateThread -> ReplaySlotKey.NewThread
        is ReplayTarget.SendMessage -> if (target.action == ACTION_APPLY) {
            ReplaySlotKey.ThreadProposal(target.threadId, target.proposalMessageId)
        } else {
            ReplaySlotKey.ThreadMessage(target.threadId)
        }
        is ReplayTarget.RetryTurn -> ReplaySlotKey.ThreadRecovery(target.threadId, target.expectedAttemptId)
        is ReplayTarget.ForkThread -> when (target.action) {
            ACTION_APPLY -> ReplaySlotKey.ThreadProposal(target.sourceThreadId, target.proposalMessageId)
            ACTION_RECOVER -> ReplaySlotKey.ThreadRecovery(target.sourceThreadId, target.expectedAttemptId)
            else -> ReplaySlotKey.ThreadMessage(target.sourceThreadId)
        }
    }

    private fun isProtectedAmbiguousSlot(slot: ReplaySlotKey, existing: PendingReplaySubmission): Boolean =
        existing.isWriteCapable || slot is ReplaySlotKey.ThreadRecovery || slot is ReplaySlotKey.ThreadProposal

    private fun threadLabelOrFallback(threadId: Long): String {
        val viewingTitle = _state.value.viewingThread
            ?.takeIf { it.id == threadId }
            ?.title
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (viewingTitle != null) return viewingTitle
        val historyTitle = _state.value.history
            .firstOrNull { it.id == threadId }
            ?.title
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return historyTitle ?: "Conversation #$threadId"
    }

    private fun resolveSourceLabelForTarget(target: ReplayTarget, displayTextFallback: String): String =
        when (target) {
            is ReplayTarget.CreateThread -> {
                val starterLabel = target.starterId?.let { id ->
                    _state.value.starters.firstOrNull { it.id == id }?.label
                }?.trim()?.takeIf { it.isNotEmpty() }
                val promptSnippet = target.message?.trim()?.takeIf { it.isNotEmpty() }?.take(36)
                starterLabel ?: promptSnippet ?: displayTextFallback.ifBlank { "New conversation" }
            }
            is ReplayTarget.SendMessage -> threadLabelOrFallback(target.threadId)
            is ReplayTarget.RetryTurn -> threadLabelOrFallback(target.threadId)
            is ReplayTarget.ForkThread -> threadLabelOrFallback(target.sourceThreadId)
        }

    private fun syncPendingReplaysToState() {
        val now = elapsedRealtime()
        val nextList = pendingReplaysBySlot.values.map { it.toInfo(now) }
        if (_state.value.pendingReplays != nextList) {
            _state.update { it.copy(pendingReplays = nextList) }
        }
    }

    private fun putPendingReplay(slot: ReplaySlotKey, next: PendingReplaySubmission) {
        pendingReplaysBySlot.remove(slot)
        pendingReplaysBySlot[slot] = next
        syncPendingReplaysToState()
    }

    private fun removePendingReplay(slot: ReplaySlotKey) {
        if (pendingReplaysBySlot.remove(slot) != null) {
            syncPendingReplaysToState()
        }
    }

    /**
     * Authoritative source-thread deletion removes only in-place (`SendMessage`,
     * `RetryTurn`) replays targeting [threadId], preserving any dispatched
     * [ReplayTarget.ForkThread] entry because the server's dedup table resolves
     * an already-accepted independent fork before checking source existence (`M4-R3-07`).
     */
    private fun removePendingReplaysForDeletedThread(threadId: Long) {
        val changed = pendingReplaysBySlot.entries.removeAll { (_, submission) ->
            submission.clientRequestId != inFlightReplayRequestId &&
                when (val t = submission.target) {
                    is ReplayTarget.SendMessage -> t.threadId == threadId
                    is ReplayTarget.RetryTurn -> t.threadId == threadId
                    is ReplayTarget.CreateThread,
                    is ReplayTarget.ForkThread,
                    -> false
                }
        }
        if (changed) {
            syncPendingReplaysToState()
        }
    }

    private fun clearAllPendingReplays() {
        val changed = pendingReplaysBySlot.entries.removeAll { (_, sub) ->
            sub.clientRequestId != inFlightReplayRequestId
        }
        if (changed) {
            syncPendingReplaysToState()
        }
    }

    fun invalidatePendingReplay() {
        if (stopped) return
        control.launch {
            clearAllPendingReplays()
        }
    }

    /**
     * Scoped replay invalidation for an edit to one `NEW_THREAD` draft
     * (`specs/assistant.md` §3 rule 2): clears the [ReplaySlotKey.NewThread]
     * replay only when it is a non-write-capable [ReplayTarget.CreateThread] built
     * from the edited draft, i.e. its `starterId` equals [starterId] (`null` =
     * the free-form `newThreadDraft`). Editing any other starter's draft, or the
     * free-form draft while a starter command is retained (and vice versa), keeps
     * the retained `client_request_id`. Never touches an existing thread's replay.
     */
    fun invalidatePendingReplayForNewThread(starterId: String?) {
        if (stopped) return
        control.launch {
            val cur = pendingReplaysBySlot[ReplaySlotKey.NewThread] ?: return@launch
            val target = cur.target as? ReplayTarget.CreateThread ?: return@launch
            if (target.starterId != starterId) return@launch
            if (!cur.isWriteCapable) {
                removePendingReplay(ReplaySlotKey.NewThread)
            }
        }
    }

    /**
     * Scoped replay invalidation for edits to [threadId]'s draft: clears only a
     * non-write-capable draft-bearing replay in [ReplaySlotKey.ThreadMessage],
     * preserving write-capable replays, recoveries, and any other thread's or
     * `NEW_THREAD`'s retained replay.
     */
    fun invalidatePendingReplayForThreadDraft(threadId: Long) {
        if (stopped) return
        control.launch {
            val slot = ReplaySlotKey.ThreadMessage(threadId)
            val cur = pendingReplaysBySlot[slot] ?: return@launch
            if (!cur.isWriteCapable) {
                removePendingReplay(slot)
            }
        }
    }

    fun discardPendingReplay(clientRequestId: String) {
        if (stopped) return
        control.launch {
            if (inFlightReplayRequestId == clientRequestId) return@launch
            val matchedKey = pendingReplaysBySlot.entries
                .firstOrNull { it.value.clientRequestId == clientRequestId }
                ?.key ?: return@launch
            removePendingReplay(matchedKey)
        }
    }

    /**
     * Explicit retry of a retained ambiguous submission keyed by [clientRequestId]:
     * sends ONLY the retained `encodedBody` without re-running `PreTurnSyncBarrier`
     * or fresh-launch UI guards (provided the monotonic replay window has not expired),
     * and clears only the original draft owner on `201` iff its revision still matches.
     */
    fun retryPendingReplay(clientRequestId: String) {
        if (stopped) return
        control.launch {
            if (stopped || commandInFlight) return@launch
            val retained = pendingReplaysBySlot.values
                .firstOrNull { it.clientRequestId == clientRequestId } ?: return@launch
            if (retained.isExpiredAt(elapsedRealtime())) {
                syncPendingReplaysToState()
                events.post(
                    AssistantEvent.ErrorNotice(
                        "Replay window expired — check History before discarding.",
                    ),
                )
                return@launch
            }
            if (retained.canNavigateOn201) {
                viewIntentGeneration += 1
            }
            val launchGen = viewIntentGeneration
            launchTurnCommand(
                target = retained.target,
                draftRevision = retained.draftRevision,
                mutatedThreadId = retained.mutatedThreadId,
                sourceThreadFor404 = retained.sourceThreadFor404,
                canNavigateOn201 = retained.canNavigateOn201,
                launchGen = launchGen,
                stubAction = retained.stubAction,
                stubDisplayText = retained.stubDisplayText,
                stubProvider = retained.stubProvider,
                stubModel = retained.stubModel,
                validateKnownState = false,
                forceExactReplayId = clientRequestId,
                encodeRequest = { _, _ -> retained.encodedBody },
                dispatchRaw = { body -> dispatchRawForTarget(retained.target, body) },
                onAccepted = retained.onAccepted,
            )
        }
    }

    private suspend fun dispatchRawForTarget(target: ReplayTarget, encodedBody: String): TurnAdmissionResponseDto =
        when (target) {
            is ReplayTarget.CreateThread -> repository.createThreadRaw(encodedBody)
            is ReplayTarget.SendMessage -> repository.sendMessageRaw(target.threadId, encodedBody)
            is ReplayTarget.RetryTurn -> repository.retryTurnRaw(target.threadId, encodedBody)
            is ReplayTarget.ForkThread -> repository.forkThreadRaw(target.sourceThreadId, encodedBody)
        }

    fun selectProvider(providerId: String) {
        if (stopped) return
        control.launch {
            val cfg = _state.value.config
            val provider = cfg?.providers?.firstOrNull { it.id == providerId }
            if (provider != null && !provider.available) return@launch
            if (_state.value.selectedProvider == providerId) return@launch
            val nextModel = resolveModelForProvider(provider, preferredModel = null)
            val curReplay = pendingReplaysBySlot[ReplaySlotKey.NewThread]
            if (curReplay != null && !curReplay.isWriteCapable) {
                removePendingReplay(ReplaySlotKey.NewThread)
            }
            _state.update {
                it.copy(selectedProvider = providerId, selectedModel = nextModel)
            }
            persistUiPrefsAsync(providerId, nextModel)
        }
    }

    fun selectModel(modelId: String?) {
        if (stopped) return
        control.launch {
            if (_state.value.selectedModel == modelId) return@launch
            val curReplay = pendingReplaysBySlot[ReplaySlotKey.NewThread]
            if (curReplay != null && !curReplay.isWriteCapable) {
                removePendingReplay(ReplaySlotKey.NewThread)
            }
            _state.update { it.copy(selectedModel = modelId) }
            persistUiPrefsAsync(_state.value.selectedProvider, modelId)
        }
    }

    // ---- View navigation (never touches pollGeneration or pollJob!) --------

    fun openNewThread() {
        if (stopped) return
        control.launch {
            viewIntentGeneration += 1
            openGeneration += 1
            _state.update {
                it.copy(
                    view = AssistantView.NEW_THREAD,
                    selectedThreadId = null,
                    viewingThread = null,
                    viewingIsStaleCache = false,
                )
            }
        }
    }

    fun openHistory() {
        if (stopped) return
        control.launch {
            viewIntentGeneration += 1
            openGeneration += 1
            _state.update {
                it.copy(
                    view = AssistantView.HISTORY,
                    selectedThreadId = null,
                    viewingThread = null,
                    viewingIsStaleCache = false,
                )
            }
            loadHistory()
        }
    }

    fun openThread(id: Long) {
        if (stopped) return
        control.launch {
            if (id in deletedIds) {
                events.post(AssistantEvent.ThreadDeletedRemotely)
                _state.update { cur ->
                    val redirect = cur.view == AssistantView.THREAD && cur.selectedThreadId == id
                    cur.copy(
                        view = if (redirect) AssistantView.NEW_THREAD else cur.view,
                        selectedThreadId = if (redirect) null else cur.selectedThreadId,
                        viewingThread = if (redirect || cur.viewingThread?.id == id) null else cur.viewingThread,
                        viewingIsStaleCache = if (redirect || cur.viewingThread?.id == id) false else cur.viewingIsStaleCache,
                    )
                }
                return@launch
            }

            viewIntentGeneration += 1
            openGeneration += 1
            val capturedIntentGen = viewIntentGeneration
            val capturedOpenGen = openGeneration

            val polledSnapshotForTarget = if (polledThreadId == id) {
                latestPolledSnapshot?.takeIf { it.id == id }
            } else {
                null
            }
            _state.update { cur ->
                val keepViewing = cur.viewingThread?.takeIf { it.id == id } ?: polledSnapshotForTarget
                cur.copy(
                    view = AssistantView.THREAD,
                    selectedThreadId = id,
                    viewingThread = keepViewing,
                    viewingIsStaleCache = if (cur.viewingThread?.id == id) cur.viewingIsStaleCache else false,
                )
            }

            if (polledThreadId == id) {
                // Active poll owns live updates for `id`; never mutate `pollGeneration` or cancel `pollJob` on navigation.
                return@launch
            }

            executeOpenThreadRead(
                id = id,
                capturedIntentGen = capturedIntentGen,
                capturedOpenGen = capturedOpenGen,
                allowRevisionRetry = true,
            )
        }
    }

    private suspend fun executeOpenThreadRead(
        id: Long,
        capturedIntentGen: Long,
        capturedOpenGen: Long,
        allowRevisionRetry: Boolean,
    ) {
        val observedTuple = currentPollTuple()
        val revAtStart = threadRevision(id)
        val fetchFactSeq = ++factObservationSeq

        val readResult = try {
            repository.openThreadRead(id)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if (stopped) return
            val http = error as? AssistantHttpException
            if (http?.isAuthoritativeThreadNotFound == true) {
                handleAuthoritativeThreadDeleted(threadId = id)
                return
            }
            if (openGeneration != capturedOpenGen) return
            events.post(
                if (isNetworkError(error)) {
                    AssistantEvent.ThreadUnavailableOffline
                } else {
                    AssistantEvent.ErrorNotice(describeError(error))
                },
            )
            return
        }

        if (stopped || openGeneration != capturedOpenGen) return

        var rejectedByRevision = false
        when (readResult) {
            is OpenThreadReadResult.Live -> {
                val snapshot = sanitizeDetailConsumedProposals(readResult.detail)
                val isTerminal = TurnStatus.fromWire(snapshot.status).isTerminal
                if (!isTerminal) {
                    val latest = snapshot.messages.lastOrNull { it.role == "assistant" }
                    val candidateAttemptId = latest?.attemptId?.takeIf { it.isNotBlank() }
                    var adopted = false
                    if (candidateAttemptId != null) {
                        val stub = stubFromThread(snapshot, latest)
                        adopted = tryAdoptLiveAttempt(
                            candidateThreadId = id,
                            candidateAttemptId = candidateAttemptId,
                            stubOrNull = stub,
                            liveSnapshotOrNull = snapshot,
                            observedPollTuple = observedTuple,
                            targetRev = revAtStart,
                            canNavigate = false,
                            capturedIntentGen = capturedIntentGen,
                            capturedOpenGen = capturedOpenGen,
                        )
                        // R14-M4: If rejected only because an unrelated poll U != id cleared to null mid-fetch,
                        // retry immediately with the fresh (null, null, pollGeneration) tuple!
                        if (!adopted &&
                            observedTuple.first != null &&
                            observedTuple.first != id &&
                            polledThreadId == null &&
                            openGeneration == capturedOpenGen &&
                            isThreadCleanAtRev(id, revAtStart)
                        ) {
                            adopted = tryAdoptLiveAttempt(
                                candidateThreadId = id,
                                candidateAttemptId = candidateAttemptId,
                                stubOrNull = stub,
                                liveSnapshotOrNull = snapshot,
                                observedPollTuple = currentPollTuple(),
                                targetRev = revAtStart,
                                canNavigate = false,
                                capturedIntentGen = capturedIntentGen,
                                capturedOpenGen = capturedOpenGen,
                            )
                        }
                    }
                    if (!adopted && polledThreadId != id) {
                        if (openGeneration == capturedOpenGen && isThreadCleanAtRev(id, revAtStart)) {
                            bumpRevision(id)
                            recordKnownLiveThreadFacts(snapshot, fetchFactSeq)
                            _state.update { cur ->
                                val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == id
                                cur.copy(
                                    viewingThread = if (show) snapshot else cur.viewingThread,
                                    viewingIsStaleCache = if (show) false else cur.viewingIsStaleCache,
                                )
                            }
                            if (polledThreadId == null && isForeground) {
                                control.launch {
                                    delay(POLL_INTERVAL_MS)
                                    if (!stopped &&
                                        openGeneration == capturedOpenGen &&
                                        _state.value.view == AssistantView.THREAD &&
                                        _state.value.selectedThreadId == id &&
                                        polledThreadId == null
                                    ) {
                                        executeOpenThreadRead(id, capturedIntentGen, capturedOpenGen, allowRevisionRetry = false)
                                    }
                                }
                            }
                        } else if (threadRevision(id) != revAtStart) {
                            rejectedByRevision = true
                        }
                    }
                } else {
                    val published = tryPublishUnpolledThreadSnapshot(
                        snapshot = snapshot,
                        rawJson = readResult.raw,
                        targetRev = revAtStart,
                        requiredOpenGen = capturedOpenGen,
                    )
                    if (!published && threadRevision(id) != revAtStart) {
                        rejectedByRevision = true
                    }
                }
            }

            is OpenThreadReadResult.Cached -> {
                if (openGeneration == capturedOpenGen &&
                    polledThreadId != id &&
                    isThreadCleanAtRev(id, revAtStart)
                ) {
                    val cleanCached = sanitizeDetailConsumedProposals(readResult.detail)
                    _state.update { cur ->
                        val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == id
                        cur.copy(
                            viewingThread = if (show) cleanCached else cur.viewingThread,
                            viewingIsStaleCache = if (show) true else cur.viewingIsStaleCache,
                        )
                    }
                } else if (threadRevision(id) != revAtStart) {
                    rejectedByRevision = true
                }
            }
        }

        // Unified one-shot revision retry (covers BOTH Live and Cached):
        if (allowRevisionRetry &&
            rejectedByRevision &&
            openGeneration == capturedOpenGen &&
            _state.value.view == AssistantView.THREAD &&
            _state.value.selectedThreadId == id &&
            _state.value.viewingThread == null &&
            polledThreadId != id &&
            id !in deletedIds
        ) {
            executeOpenThreadRead(
                id = id,
                capturedIntentGen = capturedIntentGen,
                capturedOpenGen = capturedOpenGen,
                allowRevisionRetry = false,
            )
        }
    }

    // ---- Pre-turn commands (startThread, sendMessage, retryTurn, forkThread) ----

    fun cancelSubmissionLocally() {
        if (stopped) return
        control.launch {
            if (_state.value.submission?.canCancelLocally != true) return@launch
            val job = commandJob
            commandJob = null
            commandInFlight = false
            _state.update { it.copy(submission = null) }
            job?.cancel()
        }
    }

    fun startThread(
        message: String?,
        starterId: String? = null,
        providerOverride: String? = null,
        modelOverride: String? = null,
        draftRevision: Long = 0L,
        validateKnownState: Boolean = false,
        onAccepted: (Long) -> Unit = {},
    ) {
        if (stopped) return
        control.launch {
            if (stopped || commandInFlight) return@launch
            viewIntentGeneration += 1
            val launchGen = viewIntentGeneration
            val provider = providerOverride ?: _state.value.selectedProvider
            val model = if (providerOverride != null) modelOverride else (modelOverride ?: _state.value.selectedModel)
            val normalizedMessage = message?.trim()?.takeIf { it.isNotEmpty() }
            val target = ReplayTarget.CreateThread(
                provider = provider,
                model = model,
                starterId = starterId,
                message = normalizedMessage,
            )
            val displayText = normalizedMessage
                ?: _state.value.starters.firstOrNull { it.id == starterId }?.label
                ?: "New conversation"

            launchTurnCommand(
                target = target,
                draftRevision = draftRevision,
                mutatedThreadId = null,
                canNavigateOn201 = true,
                launchGen = launchGen,
                stubAction = ACTION_MESSAGE,
                stubDisplayText = displayText,
                stubProvider = provider,
                stubModel = model,
                validateKnownState = validateKnownState,
                encodeRequest = { reqId, syncNote ->
                    repository.encodeCreateThread(
                        CreateThreadRequestDto(
                            clientRequestId = reqId,
                            provider = provider,
                            model = model,
                            starterId = starterId,
                            syncNote = syncNote,
                            message = normalizedMessage,
                        ),
                    )
                },
                dispatchRaw = { body -> repository.createThreadRaw(body) },
                onAccepted = onAccepted,
            )
        }
    }

    fun sendMessage(
        threadId: Long,
        message: String?,
        action: String = ACTION_MESSAGE,
        proposalMessageId: Long? = null,
        draftRevision: Long = 0L,
        validateKnownState: Boolean = false,
        onAccepted: (Long) -> Unit = {},
    ) {
        if (stopped) return
        control.launch {
            if (stopped || commandInFlight) return@launch
            val launchGen = viewIntentGeneration
            val normalizedMessage = message?.trim()?.takeIf { it.isNotEmpty() }
            val target = ReplayTarget.SendMessage(
                threadId = threadId,
                action = action,
                proposalMessageId = proposalMessageId,
                message = normalizedMessage,
            )
            val displayText = normalizedMessage ?: if (action == ACTION_APPLY) "Apply proposed changes" else ""
            val currentViewing = _state.value.viewingThread?.takeIf { it.id == threadId }

            launchTurnCommand(
                target = target,
                draftRevision = draftRevision,
                mutatedThreadId = threadId,
                canNavigateOn201 = false,
                launchGen = launchGen,
                stubAction = action,
                stubDisplayText = displayText,
                stubProvider = currentViewing?.provider,
                stubModel = currentViewing?.model,
                validateKnownState = validateKnownState,
                encodeRequest = { reqId, syncNote ->
                    repository.encodePostMessage(
                        PostMessageRequestDto(
                            clientRequestId = reqId,
                            action = action,
                            proposalMessageId = proposalMessageId,
                            syncNote = syncNote,
                            message = normalizedMessage,
                        ),
                    )
                },
                dispatchRaw = { body -> repository.sendMessageRaw(threadId, body) },
                onAccepted = onAccepted,
            )
        }
    }

    fun retryTurn(
        threadId: Long,
        expectedAttemptId: String,
        knownSourceAction: String? = null,
        validateKnownState: Boolean = false,
    ) {
        if (stopped) return
        control.launch {
            if (stopped || commandInFlight) return@launch
            val launchGen = viewIntentGeneration
            val target = ReplayTarget.RetryTurn(
                threadId = threadId,
                expectedAttemptId = expectedAttemptId,
            )
            val currentViewing = _state.value.viewingThread?.takeIf { it.id == threadId }
            val stubAction = resolveRecoveredAttemptAction(
                threadId = threadId,
                expectedAttemptId = expectedAttemptId,
                knownSourceAction = knownSourceAction,
            )

            launchTurnCommand(
                target = target,
                draftRevision = 0L,
                mutatedThreadId = threadId,
                canNavigateOn201 = false,
                launchGen = launchGen,
                stubAction = stubAction,
                stubDisplayText = "Retrying turn…",
                stubProvider = currentViewing?.provider,
                stubModel = currentViewing?.model,
                validateKnownState = validateKnownState,
                encodeRequest = { reqId, syncNote ->
                    repository.encodeRetryTurn(
                        RetryTurnRequestDto(
                            clientRequestId = reqId,
                            expectedAttemptId = expectedAttemptId,
                            syncNote = syncNote,
                        ),
                    )
                },
                dispatchRaw = { body -> repository.retryTurnRaw(threadId, body) },
                onAccepted = {},
            )
        }
    }

    fun forkThread(
        sourceThreadId: Long,
        provider: String,
        model: String? = null,
        action: String,
        proposalMessageId: Long? = null,
        expectedAttemptId: String? = null,
        knownSourceAction: String? = null,
        message: String? = null,
        draftRevision: Long = 0L,
        validateKnownState: Boolean = false,
        onAccepted: (Long) -> Unit = {},
    ) {
        if (stopped) return
        control.launch {
            if (stopped || commandInFlight) return@launch
            viewIntentGeneration += 1
            val launchGen = viewIntentGeneration
            val normalizedMessage = message?.trim()?.takeIf { it.isNotEmpty() }
            val target = ReplayTarget.ForkThread(
                sourceThreadId = sourceThreadId,
                provider = provider,
                model = model,
                action = action,
                proposalMessageId = proposalMessageId,
                expectedAttemptId = expectedAttemptId,
                message = normalizedMessage,
            )
            val stubAction = when (action) {
                ACTION_APPLY -> ACTION_APPLY
                ACTION_RECOVER -> resolveRecoveredAttemptAction(
                    threadId = sourceThreadId,
                    expectedAttemptId = expectedAttemptId,
                    knownSourceAction = knownSourceAction,
                )
                else -> ACTION_MESSAGE
            }
            val displayText = normalizedMessage ?: when (action) {
                ACTION_APPLY -> "Apply proposed changes"
                ACTION_RECOVER -> "Recover failed turn"
                else -> "Continue conversation"
            }

            launchTurnCommand(
                target = target,
                draftRevision = draftRevision,
                mutatedThreadId = if (action == ACTION_APPLY) sourceThreadId else null,
                sourceThreadFor404 = sourceThreadId,
                canNavigateOn201 = true,
                launchGen = launchGen,
                stubAction = stubAction,
                stubDisplayText = displayText,
                stubProvider = provider,
                stubModel = model,
                validateKnownState = validateKnownState,
                encodeRequest = { reqId, syncNote ->
                    repository.encodeForkThread(
                        ForkThreadRequestDto(
                            clientRequestId = reqId,
                            provider = provider,
                            model = model,
                            action = action,
                            proposalMessageId = proposalMessageId,
                            expectedAttemptId = expectedAttemptId,
                            syncNote = syncNote,
                            message = normalizedMessage,
                        ),
                    )
                },
                dispatchRaw = { body -> repository.forkThreadRaw(sourceThreadId, body) },
                onAccepted = onAccepted,
            )
        }
    }

    private fun resolveRecoveredAttemptAction(
        threadId: Long,
        expectedAttemptId: String?,
        knownSourceAction: String?,
    ): String {
        if (knownSourceAction == ACTION_APPLY || knownSourceAction == ACTION_MESSAGE) {
            return knownSourceAction
        }
        val liveMatch = _state.value.viewingThread
            ?.takeIf { it.id == threadId && !_state.value.viewingIsStaleCache }
            ?.messages
            ?.lastOrNull { it.attemptId == expectedAttemptId }
        if (liveMatch != null) {
            return if (liveMatch.action == ACTION_APPLY) ACTION_APPLY else ACTION_MESSAGE
        }
        val cachedFactsAction = knownFactsByThread[threadId]
            ?.takeIf { expectedAttemptId != null && it.latestAssistantAttemptId == expectedAttemptId }
            ?.latestAssistantAction
        if (cachedFactsAction == ACTION_APPLY || cachedFactsAction == ACTION_MESSAGE) {
            return cachedFactsAction
        }
        // Fail safe to the partial-write warning when the source action is unknown (`M4-R2-03`).
        return ACTION_APPLY
    }

    private fun sanitizeDetailConsumedProposals(detail: ThreadDetailDto): ThreadDetailDto {
        val consumed = consumedProposalIdsByThread[detail.id] ?: return detail
        val propId = detail.proposalMessageId ?: return detail
        return if (propId in consumed) {
            detail.copy(proposalOpen = false, proposalMessageId = null)
        } else {
            detail
        }
    }

    private fun recordKnownLiveThreadFacts(
        snapshot: ThreadDetailDto,
        observedAtSeq: Long = ++factObservationSeq,
    ) {
        val clean = sanitizeDetailConsumedProposals(snapshot)
        val existing = knownFactsByThread[clean.id]
        if (existing != null && observedAtSeq < existing.observedAtSeq) return
        val tail = clean.messages.lastOrNull { it.role == "assistant" }
        knownFactsByThread[clean.id] = KnownThreadFacts(
            provider = clean.provider,
            status = clean.status,
            resumable = clean.resumable,
            proposalOpen = clean.proposalOpen && clean.proposalMessageId != null,
            proposalMessageId = clean.proposalMessageId,
            latestAssistantOrdinal = tail?.ordinal,
            latestAssistantAttemptId = tail?.attemptId,
            latestAssistantStatus = tail?.status,
            latestAssistantAction = tail?.action,
            observedAtSeq = observedAtSeq,
        )
    }

    private fun reconcileKnownFactsWithLiveHistory(
        liveRows: List<ThreadSummaryDto>,
        historyFactSeq: Long,
    ) {
        val byId = liveRows.associateBy { it.id }
        for ((threadId, existing) in knownFactsByThread.toMap()) {
            if (historyFactSeq <= existing.observedAtSeq) continue
            val row = byId[threadId]
            if (row == null) {
                if (polledThreadId != threadId) {
                    knownFactsByThread.remove(threadId)
                }
                continue
            }
            val effectivePropId = row.proposalMessageId
                ?.takeUnless { consumedProposalIdsByThread[threadId]?.contains(it) == true }
            val effectivePropOpen = row.proposalOpen && effectivePropId != null
            val summaryContradicts = row.status != existing.status ||
                row.resumable != existing.resumable ||
                effectivePropOpen != existing.proposalOpen ||
                effectivePropId != existing.proposalMessageId
            if (summaryContradicts) {
                val keepAttemptFacts = row.status == existing.status
                knownFactsByThread[threadId] = existing.copy(
                    provider = row.provider,
                    status = row.status,
                    resumable = row.resumable,
                    proposalOpen = effectivePropOpen,
                    proposalMessageId = effectivePropId,
                    latestAssistantAttemptId = existing.latestAssistantAttemptId.takeIf { keepAttemptFacts },
                    latestAssistantStatus = existing.latestAssistantStatus.takeIf { keepAttemptFacts },
                    latestAssistantAction = existing.latestAssistantAction.takeIf { keepAttemptFacts },
                    observedAtSeq = historyFactSeq,
                )
            }
        }
    }

    private fun currentLiveOrKnownFacts(threadId: Long): KnownThreadFacts? {
        knownFactsByThread[threadId]?.let { return it }
        val cur = _state.value
        val vt = cur.viewingThread?.takeIf { it.id == threadId && !cur.viewingIsStaleCache }
        if (vt != null) {
            recordKnownLiveThreadFacts(vt)
        }
        return knownFactsByThread[threadId]
    }

    private fun isProviderUsableForKnownState(config: AssistantConfigDto?, providerId: String?): Boolean {
        if (providerId == null) return false
        if (config == null) return true
        return config.providers.firstOrNull { it.id == providerId }?.available ?: true
    }

    private fun isFreshKnownStateValidOnControl(target: ReplayTarget): Boolean {
        val cur = _state.value
        if (polledThreadId != null && !cur.isStalledPoll) return false
        val slot = slotKeyForTarget(target)
        val slotExisting = pendingReplaysBySlot[slot]
        if (slotExisting != null && isProtectedAmbiguousSlot(slot, slotExisting)) return false

        return when (target) {
            is ReplayTarget.CreateThread -> {
                val cfg = cur.config
                if (cfg != null) {
                    target.provider != null &&
                        cfg.providers.firstOrNull { it.id == target.provider }?.available == true
                } else {
                    true
                }
            }
            is ReplayTarget.SendMessage -> {
                if (target.threadId in deletedIds || mutatingCount(target.threadId) > 0) return false
                if (polledThreadId == target.threadId || cur.activeStub?.threadId == target.threadId) return false
                val facts = currentLiveOrKnownFacts(target.threadId) ?: return false
                if (!TurnStatus.fromWire(facts.status).isTerminal || !facts.resumable) return false
                if (!isProviderUsableForKnownState(cur.config, facts.provider)) return false
                if (target.action == ACTION_APPLY &&
                    (!facts.proposalOpen || facts.proposalMessageId != target.proposalMessageId)
                ) {
                    return false
                }
                true
            }
            is ReplayTarget.RetryTurn -> {
                if (target.threadId in deletedIds || mutatingCount(target.threadId) > 0) return false
                if (polledThreadId == target.threadId || cur.activeStub?.threadId == target.threadId) return false
                val facts = currentLiveOrKnownFacts(target.threadId) ?: return false
                if (!TurnStatus.fromWire(facts.status).isTerminal) return false
                if (!isProviderUsableForKnownState(cur.config, facts.provider)) return false
                if (facts.latestAssistantAttemptId != target.expectedAttemptId ||
                    facts.latestAssistantStatus != "failed"
                ) {
                    return false
                }
                if ((facts.latestAssistantOrdinal ?: 0) >= 3 && !facts.resumable) return false
                true
            }
            is ReplayTarget.ForkThread -> {
                if (target.sourceThreadId in deletedIds || mutatingCount(target.sourceThreadId) > 0) return false
                if (polledThreadId == target.sourceThreadId || cur.activeStub?.threadId == target.sourceThreadId) {
                    return false
                }
                val cfg = cur.config
                if (cfg != null && cfg.providers.firstOrNull { it.id == target.provider }?.available != true) {
                    return false
                }
                val facts = currentLiveOrKnownFacts(target.sourceThreadId) ?: return false
                if (!TurnStatus.fromWire(facts.status).isTerminal) return false
                if (target.action == ACTION_APPLY &&
                    (!facts.proposalOpen || facts.proposalMessageId != target.proposalMessageId)
                ) {
                    return false
                }
                if (target.action == ACTION_RECOVER &&
                    (facts.latestAssistantAttemptId != target.expectedAttemptId ||
                        (facts.latestAssistantStatus != "failed" && facts.latestAssistantStatus != "cancelled"))
                ) {
                    return false
                }
                true
            }
        }
    }

    private fun markConsumedProposalOnThread(threadId: Long, consumedProposalId: Long?) {
        if (consumedProposalId == null) return
        consumedProposalIdsByThread.getOrPut(threadId) { mutableSetOf() }.add(consumedProposalId)
        knownFactsByThread[threadId]?.let { existing ->
            if (existing.proposalMessageId == consumedProposalId) {
                knownFactsByThread[threadId] = existing.copy(
                    proposalOpen = false,
                    proposalMessageId = null,
                )
            }
        }
        bumpRevision(threadId)
        _state.update { cur ->
            val updatedViewing = cur.viewingThread?.let { vt ->
                if (vt.id == threadId && vt.proposalMessageId == consumedProposalId) {
                    vt.copy(proposalOpen = false, proposalMessageId = null)
                } else {
                    vt
                }
            }
            val updatedHistory = cur.history.map { row ->
                if (row.id == threadId &&
                    (row.proposalMessageId == null || row.proposalMessageId == consumedProposalId)
                ) {
                    row.copy(proposalOpen = false, proposalMessageId = null)
                } else {
                    row
                }
            }
            cur.copy(
                viewingThread = updatedViewing,
                history = updatedHistory,
            )
        }
        control.launch {
            repository.markProposalConsumedInCache(threadId, consumedProposalId)
        }
    }

    private fun launchTurnCommand(
        target: ReplayTarget,
        draftRevision: Long,
        mutatedThreadId: Long?,
        sourceThreadFor404: Long? = mutatedThreadId,
        canNavigateOn201: Boolean,
        launchGen: Long,
        stubAction: String,
        stubDisplayText: String,
        stubProvider: String? = null,
        stubModel: String? = null,
        validateKnownState: Boolean = false,
        forceExactReplayId: String? = null,
        encodeRequest: (clientRequestId: String, syncNote: String?) -> String,
        dispatchRaw: suspend (encodedJsonBody: String) -> TurnAdmissionResponseDto,
        onAccepted: (Long) -> Unit,
    ) {
        commandInFlight = true
        val job = control.launch {
            val myJob = currentCoroutineContext()[Job]
            var enteredMutation = false
            var deferredFailure: Throwable? = null
            var activeSlot: ReplaySlotKey = slotKeyForTarget(target)
            var dispatchedSubmission: PendingReplaySubmission? = null
            try {
                try {
                    val nowAtStart = elapsedRealtime()
                    val matchedEntry: Pair<ReplaySlotKey, PendingReplaySubmission>? = if (forceExactReplayId != null) {
                        pendingReplaysBySlot.entries
                            .firstOrNull { it.value.clientRequestId == forceExactReplayId }
                            ?.let { it.key to it.value }
                    } else {
                        val slotCandidate = pendingReplaysBySlot[activeSlot]
                        if (slotCandidate != null &&
                            slotCandidate.target == target &&
                            slotCandidate.draftRevision == draftRevision
                        ) {
                            activeSlot to slotCandidate
                        } else {
                            null
                        }
                    }
                    if (forceExactReplayId != null && matchedEntry == null) {
                        return@launch
                    }

                    val candidateSub = matchedEntry?.second
                    if (candidateSub != null && candidateSub.isExpiredAt(nowAtStart)) {
                        val candidateSlot = matchedEntry.first
                        if (forceExactReplayId != null || isProtectedAmbiguousSlot(candidateSlot, candidateSub)) {
                            syncPendingReplaysToState()
                            events.post(
                                AssistantEvent.ErrorNotice(
                                    "Replay window expired — check History before discarding.",
                                ),
                            )
                            return@launch
                        }
                        // Unprotected read-only replay expired: drop stale ID and run fresh launch!
                        removePendingReplay(candidateSlot)
                    }

                    val usableMatch = matchedEntry?.takeUnless { it.second.isExpiredAt(nowAtStart) }
                    if (usableMatch != null) {
                        activeSlot = usableMatch.first
                    } else {
                        val conflictingSlotReplay = pendingReplaysBySlot[activeSlot]
                        if (conflictingSlotReplay != null && isProtectedAmbiguousSlot(activeSlot, conflictingSlotReplay)) {
                            syncPendingReplaysToState()
                            events.post(
                                AssistantEvent.ErrorNotice(
                                    if (conflictingSlotReplay.isExpiredAt(nowAtStart)) {
                                        "Replay window expired — check History before discarding."
                                    } else {
                                        "Unconfirmed submission pending — retry or discard it before changing target."
                                    },
                                ),
                            )
                            return@launch
                        }
                    }
                    val existingReplay = usableMatch?.second

                    val effectiveDraftRevision = existingReplay?.draftRevision ?: draftRevision
                    val effectiveOnAccepted = existingReplay?.onAccepted ?: onAccepted
                    val effectiveStubAction = existingReplay?.stubAction ?: stubAction
                    val effectiveStubDisplayText = existingReplay?.stubDisplayText?.ifEmpty { stubDisplayText }
                        ?: stubDisplayText
                    val effectiveStubProvider = existingReplay?.stubProvider ?: stubProvider
                    val effectiveStubModel = existingReplay?.stubModel ?: stubModel

                    val encodedBody = if (existingReplay != null) {
                        dispatchedSubmission = existingReplay
                        inFlightReplayRequestId = existingReplay.clientRequestId
                        existingReplay.encodedBody
                    } else {
                        if (validateKnownState && !isFreshKnownStateValidOnControl(target)) {
                            return@launch
                        }
                        removePendingReplay(activeSlot)
                        val capturedSourceLabel = resolveSourceLabelForTarget(target, effectiveStubDisplayText)
                        _state.update { it.copy(submission = SubmissionPhase.SyncingPreTurn()) }
                        val syncNote = barrier.run()
                        val postBarrierConflict = pendingReplaysBySlot[activeSlot]
                        if (postBarrierConflict != null && isProtectedAmbiguousSlot(activeSlot, postBarrierConflict)) {
                            return@launch
                        }
                        if (validateKnownState && !isFreshKnownStateValidOnControl(target)) {
                            return@launch
                        }
                        val reqId = newClientRequestId()
                        val encoded = encodeRequest(reqId, syncNote)
                        val createdSubmission = PendingReplaySubmission(
                            clientRequestId = reqId,
                            target = target,
                            encodedBody = encoded,
                            draftRevision = draftRevision,
                            stubAction = effectiveStubAction,
                            stubDisplayText = effectiveStubDisplayText,
                            stubProvider = effectiveStubProvider,
                            stubModel = effectiveStubModel,
                            sourceLabel = capturedSourceLabel,
                            replayDeadlineMs = elapsedRealtime() + REPLAY_MAX_AGE_MS,
                            mutatedThreadId = mutatedThreadId,
                            sourceThreadFor404 = sourceThreadFor404,
                            canNavigateOn201 = canNavigateOn201,
                            onAccepted = onAccepted,
                        )
                        dispatchedSubmission = createdSubmission
                        inFlightReplayRequestId = reqId
                        putPendingReplay(activeSlot, createdSubmission)
                        encoded
                    }

                    _state.update { it.copy(submission = SubmissionPhase.Posting()) }
                    if (mutatedThreadId != null) {
                        enterThreadMutation(mutatedThreadId)
                        enteredMutation = true
                    }

                    val admission: TurnAdmissionResponseDto? = try {
                        dispatchRaw(encodedBody)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: ServerSessionClosedException) {
                        // Silent terminal teardown during server switch.
                        return@launch
                    } catch (error: Throwable) {
                        deferredFailure = error
                        null
                    }

                    if (admission != null) {
                        // Clear mutation count BEFORE handling admission so revision checks see count == 0.
                        if (enteredMutation && mutatedThreadId != null) {
                            exitThreadMutation(mutatedThreadId)
                            enteredMutation = false
                        }
                        removePendingReplay(activeSlot)
                        if (target is ReplayTarget.SendMessage && target.action == ACTION_APPLY) {
                            markConsumedProposalOnThread(
                                threadId = target.threadId,
                                consumedProposalId = target.proposalMessageId,
                            )
                        } else if (target is ReplayTarget.ForkThread && target.action == ACTION_APPLY) {
                            markConsumedProposalOnThread(
                                threadId = target.sourceThreadId,
                                consumedProposalId = target.proposalMessageId,
                            )
                        }
                        effectiveOnAccepted(effectiveDraftRevision)
                        onTurnAccepted(
                            admission = admission,
                            stubAction = effectiveStubAction,
                            stubDisplayText = effectiveStubDisplayText,
                            stubProvider = effectiveStubProvider,
                            stubModel = effectiveStubModel,
                            canNavigate = canNavigateOn201,
                            capturedIntentGen = launchGen,
                        )
                        if (target is ReplayTarget.ForkThread &&
                            target.action == ACTION_APPLY &&
                            target.sourceThreadId !in deletedIds &&
                            polledThreadId != target.sourceThreadId
                        ) {
                            control.launch {
                                refreshUnpolledThreadSnapshot(target.sourceThreadId)
                            }
                        }
                    }
                } finally {
                    if (enteredMutation && mutatedThreadId != null) {
                        exitThreadMutation(mutatedThreadId)
                    }
                    if (myJob != null && myJob === commandJob) {
                        commandJob = null
                        commandInFlight = false
                        _state.update { it.copy(submission = null) }
                    }
                }

                // Handle HTTP/network failure AFTER `finally` has exited `mutatingCountByThread`
                // so same-thread `409 busy` and `409` conflict refreshes never collide with our own mutation count!
                val failure = deferredFailure
                if (failure != null && !stopped) {
                    handleLaunchFailure(
                        error = failure,
                        slot = activeSlot,
                        dispatchedSubmission = dispatchedSubmission,
                        sourceThreadFor404 = sourceThreadFor404,
                        launchGen = launchGen,
                    )
                }
            } finally {
                val finishedId = dispatchedSubmission?.clientRequestId
                if (finishedId != null && inFlightReplayRequestId == finishedId) {
                    inFlightReplayRequestId = null
                }
            }
        }
        commandJob = job
    }

    private suspend fun handleLaunchFailure(
        error: Throwable,
        slot: ReplaySlotKey,
        dispatchedSubmission: PendingReplaySubmission?,
        sourceThreadFor404: Long?,
        launchGen: Long,
    ) {
        val http = error as? AssistantHttpException
        if (http != null) {
            if (http.isAuthoritativeThreadNotFound && sourceThreadFor404 != null) {
                removePendingReplay(slot)
                if (inFlightReplayRequestId == dispatchedSubmission?.clientRequestId) {
                    inFlightReplayRequestId = null
                }
                handleAuthoritativeThreadDeleted(threadId = sourceThreadFor404)
                return
            }
            if (http.status == HTTP_CONFLICT && http.errorCode == AssistantHttpException.ERROR_BUSY) {
                removePendingReplay(slot)
                handleBusyLaunchConflict(http, launchGen)
                return
            }
            if (http.status in 400..499) {
                // Deterministic 4xx (including 422 validation_error / schema_validation and 409 conflicts)
                // ALWAYS clears this slot's PendingReplaySubmission while preserving user draft and other slots!
                removePendingReplay(slot)
                events.post(AssistantEvent.ErrorNotice(describeError(http)))
                if (http.status == HTTP_CONFLICT) {
                    val selected = _state.value.selectedThreadId
                    if (_state.value.view == AssistantView.THREAD && selected != null && selected !in deletedIds) {
                        refreshConflictThread(selected, launchGen)
                    }
                }
                return
            }
        }

        // Transport / timeout / 5xx: RETAIN `pendingReplaysBySlot[slot]` for idempotent client_request_id replay!
        if (dispatchedSubmission != null && pendingReplaysBySlot[slot] == null) {
            val targetDeleted = when (val t = dispatchedSubmission.target) {
                is ReplayTarget.SendMessage -> t.threadId in deletedIds
                is ReplayTarget.RetryTurn -> t.threadId in deletedIds
                is ReplayTarget.CreateThread,
                is ReplayTarget.ForkThread,
                -> false
            }
            if (!targetDeleted) {
                putPendingReplay(slot, dispatchedSubmission)
            }
        }
        events.post(
            if (isNetworkError(error)) {
                AssistantEvent.OfflineActionUnavailable
            } else {
                AssistantEvent.ErrorNotice(describeError(error))
            },
        )
    }

    private suspend fun handleBusyLaunchConflict(
        busy: AssistantHttpException,
        launchGen: Long,
    ) {
        val busyThreadId = busy.activeThreadId
        val busyAttemptId = busy.activeAttemptId
        events.post(AssistantEvent.AdoptedBusyTurn)
        if (busyThreadId == null || busyAttemptId.isNullOrBlank()) return

        registerAcceptedAttempt(busyThreadId, busyAttemptId, messageId = null)
        if (busyThreadId in deletedIds) {
            handleAuthoritativeThreadDeleted(
                threadId = busyThreadId,
                attemptIdToReconcile = busyAttemptId,
            )
            return
        }

        val observedTuple = currentPollTuple()
        val revAtBusyRefresh = threadRevision(busyThreadId)
        val fetched = try {
            repository.fetchLiveThread(busyThreadId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if (stopped) return
            if ((error as? AssistantHttpException)?.isAuthoritativeThreadNotFound == true) {
                handleAuthoritativeThreadDeleted(
                    threadId = busyThreadId,
                    attemptIdToReconcile = busyAttemptId,
                )
            } else if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
                ensureUnresolvedRecoveryRunning()
            }
            return
        }

        val snapshot = fetched.detail
        val isTerminal = TurnStatus.fromWire(snapshot.status).isTerminal
        if (!isTerminal) {
            val latest = snapshot.messages.lastOrNull { it.role == "assistant" }
            val candidateAttempt = latest?.attemptId?.takeIf { it.isNotBlank() } ?: busyAttemptId
            tryAdoptLiveAttempt(
                candidateThreadId = busyThreadId,
                candidateAttemptId = candidateAttempt,
                stubOrNull = stubFromThread(snapshot, latest),
                liveSnapshotOrNull = snapshot,
                observedPollTuple = observedTuple,
                targetRev = revAtBusyRefresh,
                canNavigate = true,
                capturedIntentGen = launchGen,
            )
        } else {
            val res = reconcileAttemptById(busyAttemptId)
            val expectedRev = revAtBusyRefresh + if (res.bumpedThreadId == busyThreadId) res.revDelta else 0L
            tryPublishSnapshot(
                snapshot = snapshot,
                rawJson = fetched.raw,
                observedPollTuple = observedTuple,
                targetRev = expectedRev,
                selectIfIntentMatchesGen = launchGen,
            )
        }

        if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
            ensureUnresolvedRecoveryRunning()
        }
    }

    private suspend fun refreshConflictThread(threadId: Long, launchGen: Long) {
        val observedTuple = currentPollTuple()
        val revAtStart = threadRevision(threadId)
        val fetched = try {
            repository.fetchLiveThread(threadId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if ((error as? AssistantHttpException)?.isAuthoritativeThreadNotFound == true) {
                handleAuthoritativeThreadDeleted(threadId = threadId)
            }
            return
        }
        val snapshot = fetched.detail
        if (!TurnStatus.fromWire(snapshot.status).isTerminal) {
            val latest = snapshot.messages.lastOrNull { it.role == "assistant" }
            val aid = latest?.attemptId?.takeIf { it.isNotBlank() } ?: return
            tryAdoptLiveAttempt(
                candidateThreadId = threadId,
                candidateAttemptId = aid,
                stubOrNull = stubFromThread(snapshot, latest),
                liveSnapshotOrNull = snapshot,
                observedPollTuple = observedTuple,
                targetRev = revAtStart,
                canNavigate = false,
                capturedIntentGen = launchGen,
            )
        } else if (polledThreadId != threadId) {
            tryPublishUnpolledThreadSnapshot(
                snapshot = snapshot,
                rawJson = fetched.raw,
                targetRev = revAtStart,
            )
        } else {
            tryPublishSnapshot(
                snapshot = snapshot,
                rawJson = fetched.raw,
                observedPollTuple = observedTuple,
                targetRev = revAtStart,
            )
        }
    }

    // ---- Non-launch mutations: stopTurn, dismissProposal, deleteThread -----

    fun stopTurn(
        threadId: Long,
        attemptId: String,
        validateKnownState: Boolean = false,
        acknowledgedAction: String? = null,
        onControlDecision: (acceptedToDispatch: Boolean, upgradedAction: String?) -> Unit = { _, _ -> },
    ) {
        if (stopped) return
        control.launch {
            if (stopped) return@launch
            if (validateKnownState) {
                val cur = _state.value
                val liveTailMatch = if (!cur.viewingIsStaleCache && cur.viewingThread?.id == threadId) {
                    cur.viewingThread.messages.lastOrNull()?.takeIf { tail ->
                        tail.attemptId == attemptId && !TurnStatus.fromWire(tail.status).isTerminal
                    }
                } else {
                    null
                }
                val polledSnapshotMatch = latestPolledSnapshot
                    ?.takeIf { it.id == threadId }
                    ?.messages
                    ?.lastOrNull()
                    ?.takeIf { tail ->
                        tail.attemptId == attemptId && !TurnStatus.fromWire(tail.status).isTerminal
                    }
                val stillActive = polledAttemptId == attemptId ||
                    cur.activeStub?.attemptId == attemptId ||
                    attemptId in unresolvedAttemptIds ||
                    liveTailMatch != null
                if (!stillActive) {
                    onControlDecision(false, null)
                    return@launch
                }

                if (acknowledgedAction != null && acknowledgedAction != ACTION_APPLY) {
                    val stubIsApply = cur.activeStub
                        ?.takeIf { it.attemptId == attemptId }
                        ?.action == ACTION_APPLY
                    val liveIsApply = liveTailMatch?.action == ACTION_APPLY ||
                        polledSnapshotMatch?.action == ACTION_APPLY
                    val knownIsApply = knownFactsByThread[threadId]
                        ?.takeIf { it.latestAssistantAttemptId == attemptId }
                        ?.latestAssistantAction == ACTION_APPLY
                    if (stubIsApply || liveIsApply || knownIsApply) {
                        onControlDecision(false, ACTION_APPLY)
                        return@launch
                    }
                }
            }
            onControlDecision(true, null)
            val capturedIntentGen = viewIntentGeneration
            enterThreadMutation(threadId)
            var stopError: Throwable? = null
            var stopResponse: StopTurnResponseDto? = null
            try {
                val resp = try {
                    repository.stopTurn(threadId, attemptId)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: ServerSessionClosedException) {
                    return@launch
                } catch (error: Throwable) {
                    stopError = error
                    null
                }

                if (resp != null && !stopped) {
                    stopResponse = resp
                    // 200 confirmed stop (`specs/assistant.md` §3): consume confirmed outcome,
                    // reconcile receipt, and clear matching poll/stub BEFORE releasing mutation fence!
                    val resolvedAttemptId = resp.attemptId.ifBlank { attemptId }
                    registerAcceptedAttempt(threadId, resolvedAttemptId)
                    if (TurnStatus.fromWire(resp.status).isTerminal) {
                        noteTerminalAttemptSideEffects(resolvedAttemptId)
                    }
                    reconcileAttemptById(resolvedAttemptId)

                    if (polledAttemptId == attemptId || polledAttemptId == resolvedAttemptId) {
                        pollGeneration += 1
                        pollJob?.cancel()
                        pollJob = null
                        polledThreadId = null
                        polledAttemptId = null
                        latestPolledSnapshot = null
                    }
                    _state.update { cur ->
                        cur.copy(
                            activeStub = cur.activeStub?.takeUnless {
                                it.attemptId == attemptId || it.attemptId == resolvedAttemptId
                            },
                            polledThreadId = polledThreadId,
                            polledAttemptId = polledAttemptId,
                            isStalledPoll = if (polledAttemptId == null) false else cur.isStalledPoll,
                        )
                    }
                }
            } finally {
                exitThreadMutation(threadId)
            }

            if (stopped) return@launch

            if (stopError != null) {
                val http = stopError as? AssistantHttpException
                when {
                    http?.isAuthoritativeThreadNotFound == true -> {
                        handleAuthoritativeThreadDeleted(
                            threadId = threadId,
                            attemptIdToReconcile = attemptId,
                        )
                    }
                    http?.status == HTTP_CONFLICT &&
                        http.errorCode == AssistantHttpException.ERROR_STOP_IN_PROGRESS -> {
                        handleStopInProgress(threadId, attemptId)
                    }
                    else -> {
                        events.post(
                            if (isNetworkError(stopError)) {
                                AssistantEvent.OfflineActionUnavailable
                            } else {
                                AssistantEvent.ErrorNotice(describeError(stopError))
                            },
                        )
                    }
                }
                return@launch
            }

            if (stopResponse == null) return@launch

            val observedTuple = currentPollTuple()
            val revAtRefreshStart = threadRevision(threadId)
            val fetched = try {
                repository.fetchLiveThread(threadId)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: ServerSessionClosedException) {
                return@launch
            } catch (error: Throwable) {
                if ((error as? AssistantHttpException)?.isAuthoritativeThreadNotFound == true) {
                    handleAuthoritativeThreadDeleted(threadId = threadId)
                }
                if (_state.value.view == AssistantView.HISTORY) refreshHistoryAsync()
                if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
                    ensureUnresolvedRecoveryRunning()
                }
                return@launch
            }

            val snapshot = fetched.detail
            if (!TurnStatus.fromWire(snapshot.status).isTerminal) {
                val latest = snapshot.messages.lastOrNull { it.role == "assistant" }
                val aid = latest?.attemptId?.takeIf { it.isNotBlank() }
                if (aid != null) {
                    tryAdoptLiveAttempt(
                        candidateThreadId = threadId,
                        candidateAttemptId = aid,
                        stubOrNull = stubFromThread(snapshot, latest),
                        liveSnapshotOrNull = snapshot,
                        observedPollTuple = observedTuple,
                        targetRev = revAtRefreshStart,
                        canNavigate = false,
                        capturedIntentGen = capturedIntentGen,
                    )
                }
            } else if (polledThreadId != threadId) {
                tryPublishUnpolledThreadSnapshot(
                    snapshot = snapshot,
                    rawJson = fetched.raw,
                    targetRev = revAtRefreshStart,
                )
            } else {
                tryPublishSnapshot(
                    snapshot = snapshot,
                    rawJson = fetched.raw,
                    observedPollTuple = observedTuple,
                    targetRev = revAtRefreshStart,
                )
            }

            if (_state.value.view == AssistantView.HISTORY) refreshHistoryAsync()
            if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
                ensureUnresolvedRecoveryRunning()
            }
        }
    }

    private suspend fun handleStopInProgress(threadId: Long, reqAttemptId: String) {
        registerAcceptedAttempt(threadId, reqAttemptId)
        events.post(AssistantEvent.StopUnconfirmed)
        when {
            polledAttemptId == reqAttemptId && polledThreadId != null -> {
                val targetThread = polledThreadId!!
                pollStartedAtMs = elapsedRealtime()
                val gen = ++pollGeneration
                _state.update { it.copy(isStalledPoll = false) }
                pollJob?.cancel()
                pollJob = if (isForeground) launchPollLoop(targetThread, reqAttemptId, gen) else null
            }
            polledAttemptId == null -> {
                ensureUnresolvedRecoveryRunning()
                if (_state.value.view == AssistantView.THREAD && _state.value.selectedThreadId == threadId) {
                    refreshSelectedUnpolledThread(threadId)
                }
            }
            else -> {
                // Another poll B owns polledAttemptId != reqAttemptId: reconcile reqAttemptId and refresh threadId!
                reconcileAttemptById(reqAttemptId)
                if (threadId !in deletedIds) {
                    if (_state.value.view == AssistantView.THREAD &&
                        _state.value.selectedThreadId == threadId &&
                        polledThreadId != threadId
                    ) {
                        refreshSelectedUnpolledThread(threadId)
                    } else {
                        try {
                            repository.fetchLiveThread(threadId)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: ServerSessionClosedException) {
                            return
                        } catch (error: Throwable) {
                            if ((error as? AssistantHttpException)?.isAuthoritativeThreadNotFound == true) {
                                handleAuthoritativeThreadDeleted(threadId = threadId)
                            }
                        }
                    }
                }
            }
        }
    }

    fun dismissProposal(
        threadId: Long,
        proposalMessageId: Long,
        validateKnownState: Boolean = false,
    ) {
        if (stopped) return
        control.launch {
            if (stopped) return@launch
            if (validateKnownState) {
                val cur = _state.value
                if (threadId in deletedIds || mutatingCount(threadId) > 0) return@launch
                if (polledThreadId == threadId || cur.activeStub?.threadId == threadId) return@launch
                val facts = currentLiveOrKnownFacts(threadId) ?: return@launch
                if (!TurnStatus.fromWire(facts.status).isTerminal ||
                    !facts.proposalOpen ||
                    facts.proposalMessageId != proposalMessageId
                ) {
                    return@launch
                }
            }
            val launchGen = viewIntentGeneration
            enterThreadMutation(threadId)
            var failure: Throwable? = null
            var dismissed = false
            try {
                repository.dismissProposal(threadId, proposalMessageId)
                dismissed = true
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: ServerSessionClosedException) {
                return@launch
            } catch (error: Throwable) {
                failure = error
            } finally {
                exitThreadMutation(threadId)
            }

            if (stopped) return@launch
            if (failure != null) {
                val http = failure as? AssistantHttpException
                if (http?.isAuthoritativeThreadNotFound == true) {
                    handleAuthoritativeThreadDeleted(threadId = threadId)
                    return@launch
                }
                events.post(
                    if (isNetworkError(failure)) {
                        AssistantEvent.OfflineActionUnavailable
                    } else {
                        AssistantEvent.ErrorNotice(describeError(failure))
                    },
                )
                if (http?.status == HTTP_CONFLICT &&
                    _state.value.view == AssistantView.THREAD &&
                    _state.value.selectedThreadId == threadId
                ) {
                    refreshConflictThread(threadId, launchGen)
                }
                return@launch
            }

            if (!dismissed) return@launch
            // Preserve user draft; fence consumed proposal ID across state, History, and cache!
            markConsumedProposalOnThread(threadId, proposalMessageId)
            // Refresh live thread snapshot best-effort even if unselected so payload_cache reflects dismissed proposal.
            if (polledThreadId != threadId && threadId !in deletedIds) {
                refreshUnpolledThreadSnapshot(threadId)
            }
        }
    }

    fun deleteThread(
        threadId: Long,
        validateKnownState: Boolean = false,
    ) {
        if (stopped) return
        control.launch {
            if (stopped) return@launch
            if (validateKnownState) {
                val cur = _state.value
                if (cur.view != AssistantView.HISTORY) return@launch
                if (threadId in deletedIds || mutatingCount(threadId) > 0) return@launch
                if (polledThreadId == threadId || cur.activeStub?.threadId == threadId) return@launch
                val histRow = cur.history.firstOrNull { it.id == threadId } ?: return@launch
                if (!TurnStatus.fromWire(histRow.status).isTerminal) return@launch
                val vt = cur.viewingThread?.takeIf { it.id == threadId && !cur.viewingIsStaleCache }
                if (vt != null && !TurnStatus.fromWire(vt.status).isTerminal) return@launch
                val known = knownFactsByThread[threadId]
                if (known != null && !TurnStatus.fromWire(known.status).isTerminal) return@launch
            }
            enterThreadMutation(threadId)
            var failure: Throwable? = null
            var deletedOk = false
            try {
                repository.deleteThread(threadId)
                deletedOk = true
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: ServerSessionClosedException) {
                return@launch
            } catch (error: Throwable) {
                failure = error
            } finally {
                exitThreadMutation(threadId)
            }

            if (stopped) return@launch
            if (failure != null) {
                val http = failure as? AssistantHttpException
                if (http?.isAuthoritativeThreadNotFound == true) {
                    handleAuthoritativeThreadDeleted(threadId = threadId)
                    return@launch
                }
                events.post(
                    if (isNetworkError(failure)) {
                        AssistantEvent.OfflineActionUnavailable
                    } else {
                        AssistantEvent.ErrorNotice(describeError(failure))
                    },
                )
                return@launch
            }

            if (!deletedOk) return@launch
            handleAuthoritativeThreadDeleted(
                threadId = threadId,
                event = AssistantEvent.ThreadDeleted,
                refreshHistoryWhenInHistoryView = false,
            )
        }
    }

    fun recheckActivePoll() {
        if (stopped) return
        control.launch {
            _state.update { it.copy(isStalledPoll = false) }
            val activeThread = polledThreadId
            val activeAttempt = polledAttemptId
            if (activeThread != null && activeAttempt != null) {
                pollStartedAtMs = elapsedRealtime()
                val gen = ++pollGeneration
                pollJob?.cancel()
                pollJob = launchPollLoop(activeThread, activeAttempt, gen)
            } else if (unresolvedAttemptIds.isNotEmpty()) {
                unresolvedRecoveryJob?.cancel()
                unresolvedRecoveryJob = null
                ensureUnresolvedRecoveryRunning(forceRun = true)
            }
        }
    }

    // ---- Core v19 state-machine transitions --------------------------------

    private suspend fun onTurnAccepted(
        admission: TurnAdmissionResponseDto,
        stubAction: String,
        stubDisplayText: String,
        stubProvider: String? = null,
        stubModel: String? = null,
        canNavigate: Boolean,
        capturedIntentGen: Long,
    ) {
        registerAcceptedAttempt(admission.threadId, admission.attemptId, admission.messageId)

        // Step 2 tombstone guard (R17-M2): never install poll/stub or navigate onto a tombstoned thread!
        if (admission.threadId in deletedIds) {
            handleAuthoritativeThreadDeleted(
                threadId = admission.threadId,
                attemptIdToReconcile = admission.attemptId,
            )
            return
        }

        val stub = ActiveAttemptStub(
            threadId = admission.threadId,
            messageId = admission.messageId,
            attemptId = admission.attemptId,
            attemptNum = admission.attemptNum,
            action = stubAction,
            displayText = stubDisplayText,
            startedAt = admission.startedAt,
            provider = stubProvider,
            model = stubModel,
        )

        if (polledAttemptId == null || polledAttemptId == admission.attemptId) {
            val newPollGen = ++pollGeneration
            bumpRevision(admission.threadId)
            pollStartedAtMs = elapsedRealtime()
            polledThreadId = admission.threadId
            polledAttemptId = admission.attemptId
            pollJob?.cancel()

            val shouldNavigate = canNavigate && viewIntentGeneration == capturedIntentGen
            pendingLocalAdmissionByThread.remove(admission.threadId)
            _state.update { cur ->
                val nextView = if (shouldNavigate) AssistantView.THREAD else cur.view
                val nextSelected = if (shouldNavigate) admission.threadId else cur.selectedThreadId
                cur.copy(
                    view = nextView,
                    selectedThreadId = nextSelected,
                    viewingThread = if (shouldNavigate) {
                        cur.viewingThread?.takeIf { it.id == admission.threadId }
                    } else {
                        cur.viewingThread
                    },
                    viewingIsStaleCache = if (shouldNavigate && cur.viewingThread?.id != admission.threadId) {
                        false
                    } else {
                        cur.viewingIsStaleCache
                    },
                    activeStub = stub,
                    polledThreadId = admission.threadId,
                    polledAttemptId = admission.attemptId,
                    lastAdmittedAttemptByThread = cur.lastAdmittedAttemptByThread +
                        (admission.threadId to admission.attemptId),
                    isStalledPoll = false,
                )
            }
            unresolvedRecoveryJob?.cancel()
            unresolvedRecoveryJob = null
            pollJob = if (isForeground) launchPollLoop(admission.threadId, admission.attemptId, newPollGen) else null
            return
        }

        pendingLocalAdmissionByThread[admission.threadId] = admission.attemptId

        // Non-evicting probe when another poll B != admission.attemptId is already active (R8-M1, R9-M1, R10-M2, R15-M2):
        probeAcceptedTurnWhileBusy(
            admission = admission,
            stub = stub,
            canNavigate = canNavigate,
            capturedIntentGen = capturedIntentGen,
        )
    }

    private suspend fun probeAcceptedTurnWhileBusy(
        admission: TurnAdmissionResponseDto,
        stub: ActiveAttemptStub,
        canNavigate: Boolean,
        capturedIntentGen: Long,
    ) {
        val retryDelays = longArrayOf(0L, 1_000L, 2_000L)
        for (attemptIdx in retryDelays.indices) {
            val delayMs = retryDelays[attemptIdx]
            if (delayMs > 0L) delay(delayMs)
            if (stopped || admission.attemptId !in unresolvedAttemptIds) return
            if (admission.threadId in deletedIds) {
                handleAuthoritativeThreadDeleted(
                    threadId = admission.threadId,
                    attemptIdToReconcile = admission.attemptId,
                )
                return
            }
            if (polledAttemptId == null) {
                ensureUnresolvedRecoveryRunning()
                return
            }

            val observedTuple = currentPollTuple()
            val targetRev = threadRevision(admission.threadId)
            val fetched = try {
                repository.fetchLiveThread(admission.threadId)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: ServerSessionClosedException) {
                return
            } catch (error: Throwable) {
                if ((error as? AssistantHttpException)?.isAuthoritativeThreadNotFound == true) {
                    handleAuthoritativeThreadDeleted(
                        threadId = admission.threadId,
                        attemptIdToReconcile = admission.attemptId,
                    )
                    return
                }
                debugLog.log(TAG, "non-evicting 201 probe failed (${error.javaClass.simpleName})")
                continue
            }

            val snapshot = fetched.detail
            val latest = snapshot.messages.lastOrNull { it.role == "assistant" }
            val isLiveMatch = latest != null &&
                !TurnStatus.fromWire(latest.status).isTerminal &&
                latest.attemptId == admission.attemptId

            if (isLiveMatch) {
                tryAdoptLiveAttempt(
                    candidateThreadId = admission.threadId,
                    candidateAttemptId = admission.attemptId,
                    stubOrNull = stubFromThread(snapshot, latest) ?: stub,
                    liveSnapshotOrNull = snapshot,
                    observedPollTuple = observedTuple,
                    targetRev = targetRev,
                    canNavigate = canNavigate,
                    capturedIntentGen = capturedIntentGen,
                )
            } else {
                val res = reconcileAttemptById(admission.attemptId)
                val expectedRev = targetRev + if (res.bumpedThreadId == admission.threadId) res.revDelta else 0L
                tryPublishSnapshot(
                    snapshot = snapshot,
                    rawJson = fetched.raw,
                    observedPollTuple = observedTuple,
                    targetRev = expectedRev,
                )
            }
            return
        }

        if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
            ensureUnresolvedRecoveryRunning()
        }
    }

    private suspend fun tryAdoptLiveAttempt(
        candidateThreadId: Long,
        candidateAttemptId: String,
        stubOrNull: ActiveAttemptStub?,
        liveSnapshotOrNull: ThreadDetailDto?,
        observedPollTuple: Triple<Long?, String?, Long>,
        targetRev: Long,
        canNavigate: Boolean,
        capturedIntentGen: Long,
        capturedOpenGen: Long? = null,
    ): Boolean {
        registerAcceptedAttempt(candidateThreadId, candidateAttemptId, stubOrNull?.messageId)

        if (currentPollTuple() != observedPollTuple) return false
        if (!isThreadCleanAtRev(candidateThreadId, targetRev)) return false
        if (capturedOpenGen != null && openGeneration != capturedOpenGen) return false

        var expectedRev = targetRev
        val prevAttempt = observedPollTuple.second
        if (prevAttempt != null && prevAttempt != candidateAttemptId) {
            val res = reconcileAttemptById(prevAttempt)
            if (res.bumpedThreadId == candidateThreadId) {
                expectedRev += res.revDelta
            }
            if (currentPollTuple() != observedPollTuple) return false
            if (!isThreadCleanAtRev(candidateThreadId, expectedRev)) return false
            if (capturedOpenGen != null && openGeneration != capturedOpenGen) return false
        }

        val prevPolledThreadId = observedPollTuple.first
        val sanitizedLiveSnapshot = liveSnapshotOrNull?.let(::sanitizeDetailConsumedProposals)
        if (sanitizedLiveSnapshot != null) {
            recordKnownLiveThreadFacts(sanitizedLiveSnapshot)
        }
        val newPollGen = ++pollGeneration
        bumpRevision(candidateThreadId)
        pollStartedAtMs = elapsedRealtime()
        polledThreadId = candidateThreadId
        polledAttemptId = candidateAttemptId
        latestPolledSnapshot = sanitizedLiveSnapshot

        val oldJob = pollJob
        pollJob = null
        if (oldJob != null && oldJob !== currentCoroutineContext()[Job]) {
            oldJob.cancel()
        }

        val shouldNavigate = canNavigate && viewIntentGeneration == capturedIntentGen
        val queuedLocalAdmission = pendingLocalAdmissionByThread.remove(candidateThreadId)
        _state.update { cur ->
            val nextView = if (shouldNavigate) AssistantView.THREAD else cur.view
            val nextSelected = if (shouldNavigate) candidateThreadId else cur.selectedThreadId
            val publishViewing = sanitizedLiveSnapshot != null &&
                nextView == AssistantView.THREAD &&
                nextSelected == candidateThreadId &&
                (capturedOpenGen == null || openGeneration == capturedOpenGen)
            val nextAdmittedMap = if (queuedLocalAdmission != null) {
                cur.lastAdmittedAttemptByThread + (candidateThreadId to queuedLocalAdmission)
            } else {
                cur.lastAdmittedAttemptByThread
            }
            cur.copy(
                view = nextView,
                selectedThreadId = nextSelected,
                viewingThread = when {
                    publishViewing -> sanitizedLiveSnapshot
                    shouldNavigate -> cur.viewingThread?.takeIf { it.id == candidateThreadId }
                    else -> cur.viewingThread
                },
                viewingIsStaleCache = if (publishViewing) false else cur.viewingIsStaleCache,
                activeStub = stubOrNull,
                polledThreadId = candidateThreadId,
                polledAttemptId = candidateAttemptId,
                lastAdmittedAttemptByThread = nextAdmittedMap,
                isStalledPoll = false,
            )
        }

        unresolvedRecoveryJob?.cancel()
        unresolvedRecoveryJob = null
        pollJob = if (isForeground) launchPollLoop(candidateThreadId, candidateAttemptId, newPollGen) else null

        // R17-M3 & R18-M1: cross-thread selected-transcript refresh
        val sel = _state.value.selectedThreadId
        if (prevPolledThreadId != candidateThreadId &&
            _state.value.view == AssistantView.THREAD &&
            sel != null &&
            polledThreadId != sel &&
            sel !in deletedIds
        ) {
            control.launch { refreshSelectedUnpolledThread(sel) }
        }
        return true
    }

    private suspend fun tryPublishSnapshot(
        snapshot: ThreadDetailDto,
        rawJson: String?,
        observedPollTuple: Triple<Long?, String?, Long>,
        targetRev: Long,
        selectIfIntentMatchesGen: Long? = null,
        clearPollIfMatchesTuple: Boolean = false,
    ): Boolean {
        val threadId = snapshot.id
        if (currentPollTuple() != observedPollTuple) return false
        if (!isThreadCleanAtRev(threadId, targetRev)) return false

        val cleanSnapshot = sanitizeDetailConsumedProposals(snapshot)
        recordKnownLiveThreadFacts(cleanSnapshot)

        // Step 1: single synchronous, non-suspending state + optional poll-release commit!
        val committedRev = bumpRevision(threadId)
        val isTerminal = TurnStatus.fromWire(cleanSnapshot.status).isTerminal
        val latestAssistant = cleanSnapshot.messages.lastOrNull { it.role == "assistant" }
        if (isTerminal && latestAssistant != null && latestAssistant.attemptId.isNotBlank()) {
            noteTerminalAttemptSideEffects(latestAssistant.attemptId)
        }

        if (clearPollIfMatchesTuple) {
            pollGeneration += 1
            val runningJob = pollJob
            pollJob = null
            polledThreadId = null
            polledAttemptId = null
            latestPolledSnapshot = null
            if (runningJob != null && runningJob !== currentCoroutineContext()[Job]) {
                runningJob.cancel()
            }
        }

        val shouldSelect = selectIfIntentMatchesGen != null && viewIntentGeneration == selectIfIntentMatchesGen
        val queuedLocalAdmission = pendingLocalAdmissionByThread.remove(threadId)
        _state.update { cur ->
            val nextView = if (shouldSelect) AssistantView.THREAD else cur.view
            val nextSelected = if (shouldSelect) threadId else cur.selectedThreadId
            val shouldSetViewing = nextView == AssistantView.THREAD && nextSelected == threadId
            val nextStub = if (clearPollIfMatchesTuple) {
                cur.activeStub?.takeUnless {
                    it.attemptId == observedPollTuple.second ||
                        (latestAssistant != null && it.attemptId == latestAssistant.attemptId) ||
                        it.threadId == threadId
                }
            } else {
                cur.activeStub
            }
            val nextAdmittedMap = if (queuedLocalAdmission != null) {
                cur.lastAdmittedAttemptByThread + (threadId to queuedLocalAdmission)
            } else {
                cur.lastAdmittedAttemptByThread
            }
            cur.copy(
                view = nextView,
                selectedThreadId = nextSelected,
                viewingThread = if (shouldSetViewing) cleanSnapshot else cur.viewingThread,
                viewingIsStaleCache = if (shouldSetViewing) false else cur.viewingIsStaleCache,
                activeStub = nextStub,
                polledThreadId = if (clearPollIfMatchesTuple) null else cur.polledThreadId,
                polledAttemptId = if (clearPollIfMatchesTuple) null else cur.polledAttemptId,
                lastAdmittedAttemptByThread = nextAdmittedMap,
                isStalledPoll = if (clearPollIfMatchesTuple) false else cur.isStalledPoll,
            )
        }

        if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
            ensureUnresolvedRecoveryRunning()
        }

        // Step 2: serialized Room persistence — single atomic sanitized write (`M4-R3-05`)!
        if (isTerminal && rawJson != null) {
            repository.cacheAcceptedTerminalThread(
                threadId = threadId,
                rawJson = rawJson,
                stillEligible = {
                    withContext(controlContext) {
                        isThreadCleanAtRev(threadId, committedRev)
                    }
                },
                currentConsumedProposalsForThread = {
                    withContext(controlContext) {
                        consumedProposalIdsByThread[threadId]?.toSet().orEmpty()
                    }
                },
            )
            if (_state.value.view == AssistantView.HISTORY) {
                refreshHistoryAsync()
            }
        }
        return true
    }

    private suspend fun tryPublishUnpolledThreadSnapshot(
        snapshot: ThreadDetailDto,
        rawJson: String?,
        targetRev: Long,
        requiredOpenGen: Long? = null,
        observedFactSeq: Long? = null,
    ): Boolean {
        val threadId = snapshot.id
        if (!TurnStatus.fromWire(snapshot.status).isTerminal) return false
        if (requiredOpenGen != null && openGeneration != requiredOpenGen) return false
        if (polledThreadId == threadId) return false
        if (!isThreadCleanAtRev(threadId, targetRev)) return false

        val cleanSnapshot = sanitizeDetailConsumedProposals(snapshot)
        recordKnownLiveThreadFacts(cleanSnapshot, observedFactSeq ?: ++factObservationSeq)

        // Step 1: non-suspending commit independent of any unrelated thread's poll tuple (R18-M2)
        val committedRev = bumpRevision(threadId)
        val latestAssistant = cleanSnapshot.messages.lastOrNull { it.role == "assistant" }
        if (latestAssistant != null && latestAssistant.attemptId.isNotBlank()) {
            noteTerminalAttemptSideEffects(latestAssistant.attemptId)
        }
        val queuedLocalAdmission = pendingLocalAdmissionByThread.remove(threadId)
        _state.update { cur ->
            val shouldSetViewing = cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
            val nextAdmittedMap = if (queuedLocalAdmission != null) {
                cur.lastAdmittedAttemptByThread + (threadId to queuedLocalAdmission)
            } else {
                cur.lastAdmittedAttemptByThread
            }
            cur.copy(
                viewingThread = if (shouldSetViewing) cleanSnapshot else cur.viewingThread,
                viewingIsStaleCache = if (shouldSetViewing) false else cur.viewingIsStaleCache,
                lastAdmittedAttemptByThread = nextAdmittedMap,
            )
        }

        // Step 2: serialized Room persistence — single atomic sanitized write (`M4-R3-05`)!
        if (rawJson != null) {
            repository.cacheAcceptedTerminalThread(
                threadId = threadId,
                rawJson = rawJson,
                stillEligible = {
                    withContext(controlContext) {
                        polledThreadId != threadId && isThreadCleanAtRev(threadId, committedRev)
                    }
                },
                currentConsumedProposalsForThread = {
                    withContext(controlContext) {
                        consumedProposalIdsByThread[threadId]?.toSet().orEmpty()
                    }
                },
            )
        }
        return true
    }

    /**
     * Refreshes an unpolled thread's snapshot and `payload_cache` entry even when
     * [id] is not currently selected (e.g., source thread after `fork(apply)`
     * navigates to the new fork or after `dismissProposal` followed by navigation),
     * updating `viewingThread` iff [id] is currently selected and preserving any
     * active poll on another thread (`M4-R2-04`, `M4-R3-04`).
     */
    private suspend fun refreshUnpolledThreadSnapshot(
        id: Long,
        allowRevisionRetry: Boolean = true,
    ) {
        if (stopped || id in deletedIds || polledThreadId == id) return

        val observedTuple = currentPollTuple()
        val revAtStart = threadRevision(id)
        val fetchFactSeq = ++factObservationSeq
        val capturedIntentGen = viewIntentGeneration

        val fetched = try {
            repository.fetchLiveThread(id)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if ((error as? AssistantHttpException)?.isAuthoritativeThreadNotFound == true) {
                handleAuthoritativeThreadDeleted(threadId = id)
            }
            return
        }

        if (stopped || id in deletedIds || polledThreadId == id) return
        val snapshot = sanitizeDetailConsumedProposals(fetched.detail)
        val isTerminal = TurnStatus.fromWire(snapshot.status).isTerminal
        var rejectedByRevision = false

        if (isTerminal) {
            val published = tryPublishUnpolledThreadSnapshot(
                snapshot = snapshot,
                rawJson = fetched.raw,
                targetRev = revAtStart,
                observedFactSeq = fetchFactSeq,
            )
            if (!published && threadRevision(id) != revAtStart) {
                rejectedByRevision = true
            }
        } else {
            val latest = snapshot.messages.lastOrNull { it.role == "assistant" }
            val candidateAttemptId = latest?.attemptId?.takeIf { it.isNotBlank() }
            var adopted = false
            if (candidateAttemptId != null && polledThreadId == null) {
                adopted = tryAdoptLiveAttempt(
                    candidateThreadId = id,
                    candidateAttemptId = candidateAttemptId,
                    stubOrNull = stubFromThread(snapshot, latest),
                    liveSnapshotOrNull = snapshot,
                    observedPollTuple = if (observedTuple.first == null) observedTuple else currentPollTuple(),
                    targetRev = revAtStart,
                    canNavigate = false,
                    capturedIntentGen = capturedIntentGen,
                )
            }
            if (!adopted && polledThreadId != id) {
                if (isThreadCleanAtRev(id, revAtStart)) {
                    bumpRevision(id)
                    recordKnownLiveThreadFacts(snapshot, fetchFactSeq)
                    _state.update { cur ->
                        val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == id
                        cur.copy(
                            viewingThread = if (show) snapshot else cur.viewingThread,
                            viewingIsStaleCache = if (show) false else cur.viewingIsStaleCache,
                        )
                    }
                } else if (threadRevision(id) != revAtStart) {
                    rejectedByRevision = true
                }
            }
        }

        if (allowRevisionRetry &&
            rejectedByRevision &&
            !stopped &&
            polledThreadId != id &&
            id !in deletedIds
        ) {
            refreshUnpolledThreadSnapshot(id, allowRevisionRetry = false)
        }
    }

    private suspend fun refreshSelectedUnpolledThread(
        id: Long,
        allowRevisionRetry: Boolean = true,
    ) {
        if (!(_state.value.view == AssistantView.THREAD &&
                _state.value.selectedThreadId == id &&
                polledThreadId != id &&
                id !in deletedIds)
        ) {
            return
        }

        val observedTuple = currentPollTuple()
        val revAtStart = threadRevision(id)
        val capturedIntentGen = viewIntentGeneration

        val fetched = try {
            repository.fetchLiveThread(id)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if ((error as? AssistantHttpException)?.isAuthoritativeThreadNotFound == true) {
                handleAuthoritativeThreadDeleted(threadId = id)
            }
            return
        }

        if (stopped) return
        val snapshot = fetched.detail
        val isTerminal = TurnStatus.fromWire(snapshot.status).isTerminal
        var rejectedByRevision = false

        if (isTerminal) {
            val published = tryPublishUnpolledThreadSnapshot(
                snapshot = snapshot,
                rawJson = fetched.raw,
                targetRev = revAtStart,
            )
            if (!published && threadRevision(id) != revAtStart) {
                rejectedByRevision = true
            }
        } else {
            val latest = snapshot.messages.lastOrNull { it.role == "assistant" }
            val candidateAttemptId = latest?.attemptId?.takeIf { it.isNotBlank() }
            var adopted = false
            if (candidateAttemptId != null) {
                val stub = stubFromThread(snapshot, latest)
                adopted = tryAdoptLiveAttempt(
                    candidateThreadId = id,
                    candidateAttemptId = candidateAttemptId,
                    stubOrNull = stub,
                    liveSnapshotOrNull = snapshot,
                    observedPollTuple = observedTuple,
                    targetRev = revAtStart,
                    canNavigate = false,
                    capturedIntentGen = capturedIntentGen,
                )
                if (!adopted &&
                    observedTuple.first != null &&
                    observedTuple.first != id &&
                    polledThreadId == null &&
                    isThreadCleanAtRev(id, revAtStart)
                ) {
                    adopted = tryAdoptLiveAttempt(
                        candidateThreadId = id,
                        candidateAttemptId = candidateAttemptId,
                        stubOrNull = stub,
                        liveSnapshotOrNull = snapshot,
                        observedPollTuple = currentPollTuple(),
                        targetRev = revAtStart,
                        canNavigate = false,
                        capturedIntentGen = capturedIntentGen,
                    )
                }
            }
            if (!adopted && polledThreadId != id) {
                val clean = sanitizeDetailConsumedProposals(snapshot)
                if (isThreadCleanAtRev(id, revAtStart)) {
                    bumpRevision(id)
                    recordKnownLiveThreadFacts(clean)
                    _state.update { cur ->
                        val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == id
                        cur.copy(
                            viewingThread = if (show) clean else cur.viewingThread,
                            viewingIsStaleCache = if (show) false else cur.viewingIsStaleCache,
                        )
                    }
                } else if (threadRevision(id) != revAtStart) {
                    rejectedByRevision = true
                }
            }
        }

        if (allowRevisionRetry &&
            rejectedByRevision &&
            _state.value.view == AssistantView.THREAD &&
            _state.value.selectedThreadId == id &&
            polledThreadId != id &&
            id !in deletedIds
        ) {
            refreshSelectedUnpolledThread(id, allowRevisionRetry = false)
        }
    }

    private suspend fun handleAuthoritativeThreadDeleted(
        threadId: Long,
        expectedPollTupleToClear: Triple<Long?, String?, Long>? = null,
        attemptIdToReconcile: String? = null,
        event: AssistantEvent = AssistantEvent.ThreadDeletedRemotely,
        refreshHistoryWhenInHistoryView: Boolean = true,
    ) {
        deletedIds.add(threadId)
        knownFactsByThread.remove(threadId)
        consumedProposalIdsByThread.remove(threadId)
        pendingLocalAdmissionByThread.remove(threadId)
        removePendingReplaysForDeletedThread(threadId)

        val shouldClearPoll = (expectedPollTupleToClear != null && currentPollTuple() == expectedPollTupleToClear) ||
            polledThreadId == threadId
        var releasedPollAttemptId: String? = null
        if (shouldClearPoll) {
            releasedPollAttemptId = polledAttemptId
            if (releasedPollAttemptId != null) {
                registerAcceptedAttempt(threadId, releasedPollAttemptId)
            }
            pollGeneration += 1
            val runningJob = pollJob
            pollJob = null
            polledThreadId = null
            polledAttemptId = null
            latestPolledSnapshot = null
            if (runningJob != null && runningJob !== currentCoroutineContext()[Job]) {
                runningJob.cancel()
            }
        }

        val reconcileTargets = setOfNotNull(attemptIdToReconcile, releasedPollAttemptId)
        _state.update { cur ->
            val clearStub = cur.activeStub != null &&
                (cur.activeStub.threadId == threadId || cur.activeStub.attemptId in reconcileTargets)
            val redirectNow = cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
            cur.copy(
                view = if (redirectNow) AssistantView.NEW_THREAD else cur.view,
                selectedThreadId = if (redirectNow) null else cur.selectedThreadId,
                viewingThread = if (redirectNow || cur.viewingThread?.id == threadId) null else cur.viewingThread,
                viewingIsStaleCache = if (redirectNow || cur.viewingThread?.id == threadId) false else cur.viewingIsStaleCache,
                activeStub = if (clearStub) null else cur.activeStub,
                polledThreadId = if (shouldClearPoll) null else cur.polledThreadId,
                polledAttemptId = if (shouldClearPoll) null else cur.polledAttemptId,
                isStalledPoll = if (shouldClearPoll) false else cur.isStalledPoll,
                lastAdmittedAttemptByThread = cur.lastAdmittedAttemptByThread - threadId,
                history = cur.history.filterNot { it.id in deletedIds },
            )
        }

        // Run suspending cache purge & receipt reconciliation under [control] (controlJob) so
        // a delayed typed 404 delivered by an already-cancelled superseded poll generation still
        // completes its purge/reconcile/event commit, while remaining cancellable by stopAndJoin()!
        val cleanupJob = control.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.purgeDeletedThreadFromCache(
                threadId = threadId,
                currentDeletedIds = { withContext(controlContext) { deletedIds.toSet() } },
            )
            if (refreshHistoryWhenInHistoryView && _state.value.view == AssistantView.HISTORY) {
                refreshHistoryAsync()
            }

            for (aid in reconcileTargets) {
                reconcileAttemptById(aid)
            }
            if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
                ensureUnresolvedRecoveryRunning()
            }

            events.post(event)
            // Re-check view/selectedThreadId at commit time in case threadId was reselected mid-suspension (R13-M5):
            _state.update { cur ->
                val redirect = cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
                cur.copy(
                    view = if (redirect) AssistantView.NEW_THREAD else cur.view,
                    selectedThreadId = if (redirect) null else cur.selectedThreadId,
                    viewingThread = if (redirect || cur.viewingThread?.id == threadId) null else cur.viewingThread,
                    viewingIsStaleCache = if (redirect || cur.viewingThread?.id == threadId) false else cur.viewingIsStaleCache,
                    history = cur.history.filterNot { it.id in deletedIds },
                )
            }
        }
        if (currentCoroutineContext().isActive) {
            cleanupJob.join()
        }
    }

    private suspend fun reconcileAttemptById(attemptId: String): ReconcileResult {
        if (attemptId.isBlank()) return ReconcileResult(null, 0L)
        val receipt = try {
            repository.fetchAttemptReceipt(attemptId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return ReconcileResult(null, 0L)
        } catch (error: Throwable) {
            debugLog.log(TAG, "receipt check failed (${error.javaClass.simpleName})")
            return ReconcileResult(null, 0L)
        }

        if (TurnStatus.fromWire(receipt.status).isTerminal) {
            val newlyTerminal = noteTerminalAttemptSideEffects(receipt.attemptId)
            if (newlyTerminal) {
                bumpRevision(receipt.threadId)
                return ReconcileResult(bumpedThreadId = receipt.threadId, revDelta = 1L)
            }
        }
        return ReconcileResult(null, 0L)
    }

    /**
     * Records [attemptId] as terminal-observed and requests exactly one Coach sync per
     * attempt (`syncedAttemptIds`), whatever the turn's action or outcome: the server no
     * longer reports whether a turn changed the plan. Returns `true` the first time the
     * attempt is seen terminal.
     */
    private fun noteTerminalAttemptSideEffects(attemptId: String): Boolean {
        if (attemptId.isBlank()) return false
        val newlyTerminal = terminalObservedAttemptIds.add(attemptId)
        if (syncedAttemptIds.add(attemptId)) {
            requestCoachSync()
        }
        return newlyTerminal
    }

    // ---- Live polling loop & stalled ceiling -------------------------------

    private sealed interface PollTickOutcome {
        data object ContinueNormal : PollTickOutcome
        data class TransientError(val delayMs: Long) : PollTickOutcome
        data object StopLoop : PollTickOutcome
    }

    private sealed interface TimedStage<out T> {
        data class Completed<T>(val value: T) : TimedStage<T>
        data object TimedOut : TimedStage<Nothing>
    }

    private suspend fun <T> runWithinRemainingBudget(
        deadlineMs: Long,
        block: suspend () -> T,
    ): TimedStage<T> {
        val remainingMs = deadlineMs - elapsedRealtime()
        if (remainingMs <= 0L) return TimedStage.TimedOut
        return withTimeoutOrNull(remainingMs) {
            TimedStage.Completed(block())
        } ?: TimedStage.TimedOut
    }

    private fun markPollStalledIfMatches(expectedTuple: Triple<Long?, String?, Long>) {
        if (currentPollTuple() == expectedTuple) {
            _state.update { it.copy(isStalledPoll = true) }
            pollJob = null
        }
    }

    private fun launchPollLoop(
        threadId: Long,
        attemptId: String,
        generation: Long,
    ): Job = control.launch {
        val expectedTuple = Triple<Long?, String?, Long>(threadId, attemptId, generation)
        var consecutiveTransientErrors = 0
        while (!stopped) {
            if (currentPollTuple() != expectedTuple) return@launch
            if (elapsedRealtime() >= pollDeadlineMs()) {
                markPollStalledIfMatches(expectedTuple)
                return@launch
            }

            val outcome = pollTick(
                threadId = threadId,
                attemptId = attemptId,
                generation = generation,
                consecutiveErrors = consecutiveTransientErrors,
            )
            if (currentPollTuple() != expectedTuple) return@launch
            val nextDelay = when (outcome) {
                PollTickOutcome.StopLoop -> return@launch
                PollTickOutcome.ContinueNormal -> {
                    consecutiveTransientErrors = 0
                    POLL_INTERVAL_MS
                }
                is PollTickOutcome.TransientError -> {
                    consecutiveTransientErrors += 1
                    outcome.delayMs
                }
            }

            val remainingBeforeSleep = pollDeadlineMs() - elapsedRealtime()
            if (remainingBeforeSleep <= 0L) {
                markPollStalledIfMatches(expectedTuple)
                return@launch
            }
            delay(minOf(nextDelay, remainingBeforeSleep))
            if (currentPollTuple() != expectedTuple) return@launch
            if (elapsedRealtime() >= pollDeadlineMs()) {
                markPollStalledIfMatches(expectedTuple)
                return@launch
            }
        }
    }

    private suspend fun pollTick(
        threadId: Long,
        attemptId: String,
        generation: Long,
        consecutiveErrors: Int,
    ): PollTickOutcome {
        val expectedTuple = Triple<Long?, String?, Long>(threadId, attemptId, generation)
        val revAtFetch = threadRevision(threadId)

        val fetchedStage = try {
            runWithinRemainingBudget(pollDeadlineMs()) {
                repository.fetchLiveThread(threadId)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return PollTickOutcome.StopLoop
        } catch (error: Throwable) {
            val http = error as? AssistantHttpException
            // Handle authoritative 404 BEFORE tuple-ownership bailout (`specs/assistant.md` §3):
            // a delayed 404 from an earlier poll generation on `threadId` still tombstones `threadId`,
            // clears any newer active poll on `threadId` (preserving unrelated polls), and reconciles `attemptId`!
            if (http != null && http.isAuthoritativeThreadNotFound) {
                handleAuthoritativeThreadDeleted(
                    threadId = threadId,
                    expectedPollTupleToClear = expectedTuple,
                    attemptIdToReconcile = attemptId,
                )
                return PollTickOutcome.StopLoop
            }
            if (currentPollTuple() != expectedTuple) return PollTickOutcome.StopLoop
            if (http != null && http.status == HTTP_NOT_FOUND) {
                // Unclassified 404 (module unmounted mid-session) -> stop poll & recheck /config!
                pollGeneration += 1
                pollJob = null
                polledThreadId = null
                polledAttemptId = null
                latestPolledSnapshot = null
                _state.update {
                    it.copy(
                        polledThreadId = null,
                        polledAttemptId = null,
                        activeStub = null,
                        isStalledPoll = false,
                    )
                }
                recheckConfigForDisabledModule()
                return PollTickOutcome.StopLoop
            }

            if (elapsedRealtime() >= pollDeadlineMs()) {
                markPollStalledIfMatches(expectedTuple)
                return PollTickOutcome.StopLoop
            }
            debugLog.log(TAG, "poll tick failed for $threadId (${error.javaClass.simpleName})")
            return PollTickOutcome.TransientError(backoffDelayMs(consecutiveErrors + 1))
        }

        val fetched = when (fetchedStage) {
            TimedStage.TimedOut -> {
                markPollStalledIfMatches(expectedTuple)
                return PollTickOutcome.StopLoop
            }
            is TimedStage.Completed -> fetchedStage.value
        }

        if (currentPollTuple() != expectedTuple) return PollTickOutcome.StopLoop

        val snapshot = fetched.detail
        val latest = snapshot.messages.lastOrNull { it.role == "assistant" }

        // Case 1: Matching attemptId (or no superseding assistant row yet)
        if (latest == null || latest.attemptId == attemptId) {
            if (threadId in deletedIds) {
                clearMatchingPollWithoutCaching(expectedTuple)
                return PollTickOutcome.StopLoop
            }
            if (!isThreadCleanAtRev(threadId, revAtFetch)) {
                // Local mutation or revision bump mid-tick: drop stale snapshot and schedule immediate tick.
                return PollTickOutcome.ContinueNormal
            }
            val turnStatus = TurnStatus.fromWire(latest?.status ?: snapshot.status)
            if (turnStatus.isTerminal && TurnStatus.fromWire(snapshot.status).isTerminal) {
                tryPublishSnapshot(
                    snapshot = snapshot,
                    rawJson = fetched.raw,
                    observedPollTuple = expectedTuple,
                    targetRev = revAtFetch,
                    clearPollIfMatchesTuple = true,
                )
                return PollTickOutcome.StopLoop
            }

            // Non-terminal (PENDING, RUNNING, or UNKNOWN) — advance revision synchronously (`specs/assistant.md` §3):
            val cleanSnapshot = sanitizeDetailConsumedProposals(snapshot)
            recordKnownLiveThreadFacts(cleanSnapshot)
            bumpRevision(threadId)
            latestPolledSnapshot = cleanSnapshot
            val updatedStub = stubFromThread(cleanSnapshot, latest) ?: _state.value.activeStub
            _state.update { cur ->
                val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
                cur.copy(
                    activeStub = updatedStub,
                    viewingThread = if (show) cleanSnapshot else cur.viewingThread,
                    viewingIsStaleCache = if (show) false else cur.viewingIsStaleCache,
                )
            }
            return PollTickOutcome.ContinueNormal
        }

        // Case 2: Superseding `latest.attemptId != attemptId` (R8-M2, R11-M2, R15-M1, R16-M2):
        val resStage = runWithinRemainingBudget(pollDeadlineMs()) {
            reconcileAttemptById(attemptId)
        }
        val res = when (resStage) {
            TimedStage.TimedOut -> {
                markPollStalledIfMatches(expectedTuple)
                return PollTickOutcome.StopLoop
            }
            is TimedStage.Completed -> resStage.value
        }
        val expectedRev = revAtFetch + if (res.bumpedThreadId == threadId) res.revDelta else 0L

        // R16-M2: FIRST verify `(polledThreadId, polledAttemptId, pollGeneration) == (T_p, A_p, gen)`!
        // If a newer generation (including a same-attempt RECHECK or onStart restart) took over while
        // reconcileAttemptById suspended, return immediately without touching activeStub or pollJob!
        if (currentPollTuple() != expectedTuple) return PollTickOutcome.StopLoop

        if (threadId in deletedIds) {
            clearMatchingPollWithoutCaching(expectedTuple)
            return PollTickOutcome.StopLoop
        }
        if (!isThreadCleanAtRev(threadId, expectedRev)) {
            return PollTickOutcome.ContinueNormal
        }

        val latestStatus = TurnStatus.fromWire(latest.status)
        if (!latestStatus.isTerminal && !TurnStatus.fromWire(snapshot.status).isTerminal) {
            // Atomically adopt superseding live attempt on same thread!
            val cleanSnapshot = sanitizeDetailConsumedProposals(snapshot)
            recordKnownLiveThreadFacts(cleanSnapshot)
            val newGen = ++pollGeneration
            bumpRevision(threadId)
            pollStartedAtMs = elapsedRealtime()
            registerAcceptedAttempt(threadId, latest.attemptId, latest.id)
            polledAttemptId = latest.attemptId
            latestPolledSnapshot = cleanSnapshot
            val nextStub = stubFromThread(cleanSnapshot, latest)
            _state.update { cur ->
                val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
                cur.copy(
                    activeStub = nextStub,
                    polledThreadId = threadId,
                    polledAttemptId = latest.attemptId,
                    viewingThread = if (show) cleanSnapshot else cur.viewingThread,
                    viewingIsStaleCache = if (show) false else cur.viewingIsStaleCache,
                    isStalledPoll = false,
                )
            }
            pollJob = if (isForeground) launchPollLoop(threadId, latest.attemptId, newGen) else null
            return PollTickOutcome.StopLoop
        }

        // Superseding attempt is already terminal: publish and clear poll in one Step-1 commit!
        tryPublishSnapshot(
            snapshot = snapshot,
            rawJson = fetched.raw,
            observedPollTuple = expectedTuple,
            targetRev = expectedRev,
            clearPollIfMatchesTuple = true,
        )
        return PollTickOutcome.StopLoop
    }

    private fun clearMatchingPollWithoutCaching(expectedTuple: Triple<Long?, String?, Long>) {
        if (currentPollTuple() != expectedTuple) return
        val threadId = expectedTuple.first
        val attemptId = expectedTuple.second
        pollGeneration += 1
        pollJob = null
        polledThreadId = null
        polledAttemptId = null
        latestPolledSnapshot = null
        _state.update { cur ->
            val redirect = threadId != null && cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
            cur.copy(
                view = if (redirect) AssistantView.NEW_THREAD else cur.view,
                selectedThreadId = if (redirect) null else cur.selectedThreadId,
                viewingThread = if (redirect) null else cur.viewingThread,
                activeStub = cur.activeStub?.takeUnless { it.attemptId == attemptId || it.threadId == threadId },
                polledThreadId = null,
                polledAttemptId = null,
                isStalledPoll = false,
            )
        }
        if (unresolvedAttemptIds.isNotEmpty()) {
            ensureUnresolvedRecoveryRunning()
        }
    }

    // ---- Initialization, foreground recovery, & unresolvedRecoveryJob ------

    private suspend fun runInitialize(expectedLifecycleGen: Long? = null) {
        fun canCommitForLifecycle(): Boolean =
            expectedLifecycleGen == null || (isForeground && lifecycleGeneration == expectedLifecycleGen)

        initTransientFailure = false
        val capturedIntentGen = viewIntentGeneration
        _state.update { it.copy(isLoading = true) }

        val uiPrefs = repository.readUiPrefs()

        var configLoaded: AssistantConfigDto? = null
        try {
            configLoaded = repository.config()
            if (!canCommitForLifecycle()) {
                initTransientFailure = true
                _state.update { it.copy(isLoading = false) }
                return
            }
            val (provider, model) = resolveInitialSelection(configLoaded, uiPrefs)
            _state.update {
                it.copy(
                    config = configLoaded,
                    disabledError = null,
                    selectedProvider = provider,
                    selectedModel = model,
                )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            val http = error as? AssistantHttpException
            if (http?.status == HTTP_NOT_FOUND) {
                _state.update {
                    it.copy(
                        disabledError = MODULE_DISABLED_MESSAGE,
                        isLoading = false,
                    )
                }
                return
            }
            if (isRetryable(error)) initTransientFailure = true
            debugLog.log(TAG, "config load failed (${error.javaClass.simpleName})")
        }

        try {
            val starters = repository.starters()
            if (canCommitForLifecycle()) {
                _state.update { it.copy(starters = starters) }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if (isRetryable(error)) initTransientFailure = true
            debugLog.log(TAG, "starters load failed (${error.javaClass.simpleName})")
        }

        if (!canCommitForLifecycle()) {
            initTransientFailure = true
            _state.update { it.copy(isLoading = false) }
            return
        }

        // Untargeted GET /active: snapshot poll tuple + immutable revision map BEFORE suspending (R11-M2)!
        val observedTuple = currentPollTuple()
        val revSnapshot = threadRevisionByThread.toMap()
        val activeInfo = try {
            repository.active()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if (isRetryable(error)) initTransientFailure = true
            debugLog.log(TAG, "active check failed (${error.javaClass.simpleName})")
            null
        }

        if (!canCommitForLifecycle()) {
            initTransientFailure = true
            _state.update { it.copy(isLoading = false) }
            return
        }

        if (activeInfo != null) {
            adoptFromActiveEnvelope(
                activeInfo = activeInfo,
                observedTuple = observedTuple,
                revSnapshotAtStart = revSnapshot,
                canNavigate = _state.value.view == AssistantView.NEW_THREAD && isForeground,
                capturedIntentGen = capturedIntentGen,
            )
        } else if (configLoaded == null) {
            // Offline with cached history: load history list silently.
            loadHistory()
        }

        _state.update { it.copy(isLoading = false) }
    }

    private suspend fun retryInitialize(expectedLifecycleGen: Long) {
        try {
            coroutineScope {
                val deferred = async { runInitialize(expectedLifecycleGen) }
                initDeferred = deferred
                deferred.await()
            }
            if (!stopped && isForeground && lifecycleGeneration == expectedLifecycleGen) {
                runForegroundRecovery(expectedLifecycleGen)
            }
        } catch (cancellation: CancellationException) {
            initTransientFailure = true
            _state.update { it.copy(isLoading = false) }
            throw cancellation
        }
    }

    private suspend fun runForegroundRecovery(expectedLifecycleGen: Long) {
        if (stopped || !isForeground || lifecycleGeneration != expectedLifecycleGen) return
        val capturedIntentGen = viewIntentGeneration
        val observedTuple = currentPollTuple()
        val revSnapshot = threadRevisionByThread.toMap()

        val activeInfo = try {
            repository.active()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            debugLog.log(TAG, "foreground /active failed (${error.javaClass.simpleName})")
            null
        }

        if (stopped || !isForeground || lifecycleGeneration != expectedLifecycleGen) return

        if (activeInfo != null) {
            adoptFromActiveEnvelope(
                activeInfo = activeInfo,
                observedTuple = observedTuple,
                revSnapshotAtStart = revSnapshot,
                canNavigate = false,
                capturedIntentGen = capturedIntentGen,
            )
        }

        if (stopped || !isForeground || lifecycleGeneration != expectedLifecycleGen) return

        // If our pre-existing poll still owns polledAttemptId and was paused on background, restart tick-0!
        val currentThread = polledThreadId
        val currentAttempt = polledAttemptId
        if (isForeground && currentThread != null && currentAttempt != null && pollJob == null) {
            pollStartedAtMs = elapsedRealtime()
            val gen = ++pollGeneration
            _state.update { it.copy(isStalledPoll = false) }
            pollJob = launchPollLoop(currentThread, currentAttempt, gen)
        }

        if (isForeground && polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
            ensureUnresolvedRecoveryRunning()
        }

        // R17-M3 & R18-M1: Unconditionally evaluate selectedThreadId refresh (even when /active == null and unresolvedAttemptIds.isEmpty()!)
        val sel = _state.value.selectedThreadId
        if (isForeground &&
            lifecycleGeneration == expectedLifecycleGen &&
            _state.value.view == AssistantView.THREAD &&
            sel != null &&
            polledThreadId != sel &&
            sel !in deletedIds
        ) {
            refreshSelectedUnpolledThread(sel)
        }
    }

    private suspend fun adoptFromActiveEnvelope(
        activeInfo: ActiveTurnInfoDto,
        observedTuple: Triple<Long?, String?, Long>,
        revSnapshotAtStart: Map<Long, Long>,
        canNavigate: Boolean,
        capturedIntentGen: Long,
    ) {
        val targetThreadId = activeInfo.threadId
        registerAcceptedAttempt(targetThreadId, activeInfo.attemptId, activeInfo.messageId)
        if (targetThreadId in deletedIds) {
            handleAuthoritativeThreadDeleted(
                threadId = targetThreadId,
                attemptIdToReconcile = activeInfo.attemptId,
            )
            return
        }

        val targetRev = revSnapshotAtStart[targetThreadId] ?: 0L
        val fetched = try {
            repository.fetchLiveThread(targetThreadId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if ((error as? AssistantHttpException)?.isAuthoritativeThreadNotFound == true) {
                handleAuthoritativeThreadDeleted(
                    threadId = targetThreadId,
                    attemptIdToReconcile = activeInfo.attemptId,
                )
                return
            }
            // Fall back to stub adoption from /active info if detail fetch had a transient hiccup:
            val fallbackStub = ActiveAttemptStub(
                threadId = activeInfo.threadId,
                messageId = activeInfo.messageId,
                attemptId = activeInfo.attemptId,
                attemptNum = activeInfo.attemptNum,
                action = activeInfo.action,
                displayText = "",
                startedAt = activeInfo.startedAt,
            )
            tryAdoptLiveAttempt(
                candidateThreadId = targetThreadId,
                candidateAttemptId = activeInfo.attemptId,
                stubOrNull = fallbackStub,
                liveSnapshotOrNull = null,
                observedPollTuple = observedTuple,
                targetRev = targetRev,
                canNavigate = canNavigate,
                capturedIntentGen = capturedIntentGen,
            )
            return
        }

        val snapshot = fetched.detail
        if (!TurnStatus.fromWire(snapshot.status).isTerminal) {
            val latest = snapshot.messages.lastOrNull { it.role == "assistant" }
            val candidateAttempt = latest?.attemptId?.takeIf { it.isNotBlank() } ?: activeInfo.attemptId
            tryAdoptLiveAttempt(
                candidateThreadId = targetThreadId,
                candidateAttemptId = candidateAttempt,
                stubOrNull = stubFromThread(snapshot, latest),
                liveSnapshotOrNull = snapshot,
                observedPollTuple = observedTuple,
                targetRev = targetRev,
                canNavigate = canNavigate,
                capturedIntentGen = capturedIntentGen,
            )
        } else {
            val res = reconcileAttemptById(activeInfo.attemptId)
            val expectedRev = targetRev + if (res.bumpedThreadId == targetThreadId) res.revDelta else 0L
            tryPublishSnapshot(
                snapshot = snapshot,
                rawJson = fetched.raw,
                observedPollTuple = observedTuple,
                targetRev = expectedRev,
                selectIfIntentMatchesGen = if (canNavigate) capturedIntentGen else null,
            )
        }
    }

    private fun ensureUnresolvedRecoveryRunning(forceRun: Boolean = false) {
        if (stopped || (!isForeground && !forceRun)) return
        if (polledAttemptId != null || unresolvedAttemptIds.isEmpty()) return
        if (unresolvedRecoveryJob?.isActive == true) return

        val startedMs = elapsedRealtime()
        val deadlineMs = startedMs + timeoutWindowMs()
        var jobRef: Job? = null
        val launched = control.launch {
            fun stallRecoveryIfStillNeeded() {
                if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
                    _state.update { it.copy(isStalledPoll = true) }
                }
                if (unresolvedRecoveryJob === jobRef) {
                    unresolvedRecoveryJob = null
                }
            }

            var step = 0
            while (!stopped && (isForeground || forceRun) && polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
                if (step > 0) {
                    val waitMs = backoffDelayMs(step)
                    val remainingBeforeSleep = deadlineMs - elapsedRealtime()
                    if (remainingBeforeSleep <= 0L) {
                        stallRecoveryIfStillNeeded()
                        return@launch
                    }
                    delay(minOf(waitMs, remainingBeforeSleep))
                }
                if (stopped || (!isForeground && !forceRun) || polledAttemptId != null || unresolvedAttemptIds.isEmpty()) {
                    return@launch
                }
                if (elapsedRealtime() >= deadlineMs) {
                    stallRecoveryIfStillNeeded()
                    return@launch
                }

                val capturedIntentGen = viewIntentGeneration
                val observedTuple = currentPollTuple()
                val revSnapshot = threadRevisionByThread.toMap()
                val activeStage = try {
                    runWithinRemainingBudget(deadlineMs) {
                        repository.active()
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: ServerSessionClosedException) {
                    return@launch
                } catch (error: Throwable) {
                    debugLog.log(TAG, "unresolved /active failed (${error.javaClass.simpleName})")
                    TimedStage.Completed(null)
                }

                val activeInfo = when (activeStage) {
                    TimedStage.TimedOut -> {
                        stallRecoveryIfStillNeeded()
                        return@launch
                    }
                    is TimedStage.Completed -> activeStage.value
                }

                if (activeInfo != null) {
                    val adoptStage = runWithinRemainingBudget(deadlineMs) {
                        adoptFromActiveEnvelope(
                            activeInfo = activeInfo,
                            observedTuple = observedTuple,
                            revSnapshotAtStart = revSnapshot,
                            canNavigate = false,
                            capturedIntentGen = capturedIntentGen,
                        )
                    }
                    if (adoptStage is TimedStage.TimedOut) {
                        stallRecoveryIfStillNeeded()
                        return@launch
                    }
                }

                for (aid in unresolvedAttemptIds.toList()) {
                    if (polledAttemptId != null || (!isForeground && !forceRun)) break
                    val recStage = runWithinRemainingBudget(deadlineMs) {
                        reconcileAttemptById(aid)
                    }
                    if (recStage is TimedStage.TimedOut) {
                        stallRecoveryIfStillNeeded()
                        return@launch
                    }
                }

                val sel = _state.value.selectedThreadId
                if ((isForeground || forceRun) &&
                    _state.value.view == AssistantView.THREAD &&
                    sel != null &&
                    polledThreadId != sel &&
                    sel !in deletedIds &&
                    elapsedRealtime() < deadlineMs
                ) {
                    runWithinRemainingBudget(deadlineMs) {
                        refreshSelectedUnpolledThread(sel)
                    }
                }

                if (polledAttemptId != null || unresolvedAttemptIds.isEmpty()) {
                    if (unresolvedRecoveryJob === jobRef) {
                        unresolvedRecoveryJob = null
                    }
                    return@launch
                }

                if (elapsedRealtime() >= deadlineMs) {
                    stallRecoveryIfStillNeeded()
                    return@launch
                }
                step += 1
            }
        }
        jobRef = launched
        unresolvedRecoveryJob = launched
    }

    private suspend fun recheckConfigForDisabledModule() {
        try {
            val cfg = repository.config()
            _state.update { it.copy(config = cfg, disabledError = null) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return
        } catch (error: Throwable) {
            if ((error as? AssistantHttpException)?.status == HTTP_NOT_FOUND) {
                _state.update { it.copy(disabledError = MODULE_DISABLED_MESSAGE) }
            }
        }
    }

    private fun refreshHistoryAsync() {
        control.launch { loadHistory() }
    }

    private suspend fun loadHistory(): Boolean {
        val mySeq = ++historyLoadSeq
        val historyFactSeq = ++factObservationSeq
        val result = try {
            repository.historyWithProvenance(
                currentDeletedIds = { withContext(controlContext) { deletedIds.toSet() } },
                currentKeepIds = {
                    withContext(controlContext) {
                        setOfNotNull(polledThreadId, _state.value.selectedThreadId)
                    }
                },
                currentConsumedProposals = {
                    withContext(controlContext) {
                        consumedProposalIdsByThread.mapValues { (_, ids) -> ids.toSet() }
                    }
                },
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: ServerSessionClosedException) {
            return false
        } catch (error: Throwable) {
            debugLog.log(TAG, "history load failed (${error.javaClass.simpleName})")
            return false
        }
        val rows = result.rows
        if (mySeq >= highestPublishedHistorySeq) {
            highestPublishedHistorySeq = mySeq
            val sanitizedRows = rows.mapNotNull { row ->
                if (row.id in deletedIds) return@mapNotNull null
                val propId = row.proposalMessageId
                if (propId != null && consumedProposalIdsByThread[row.id]?.contains(propId) == true) {
                    row.copy(proposalOpen = false, proposalMessageId = null)
                } else {
                    row
                }
            }
            if (result.isLive) {
                reconcileKnownFactsWithLiveHistory(sanitizedRows, historyFactSeq)
            }
            _state.update { it.copy(history = sanitizedRows) }
        }
        return rows.isNotEmpty()
    }

    private fun persistUiPrefsAsync(provider: String?, model: String?) {
        control.launch {
            repository.writeUiPrefs(AssistantUiPrefsDto(provider = provider, model = model))
        }
    }

    // ---- Fence & state helpers ---------------------------------------------

    private fun registerAcceptedAttempt(threadId: Long, attemptId: String, messageId: Long? = null) {
        if (attemptId.isBlank()) return
        val existing = acceptedAttempts[attemptId]
        acceptedAttempts[attemptId] = AcceptedAttemptRef(
            threadId = threadId,
            attemptId = attemptId,
            messageId = messageId ?: existing?.messageId,
        )
    }

    private fun currentPollTuple(): Triple<Long?, String?, Long> =
        Triple(polledThreadId, polledAttemptId, pollGeneration)

    private fun threadRevision(threadId: Long): Long = threadRevisionByThread[threadId] ?: 0L

    private fun mutatingCount(threadId: Long): Int = mutatingCountByThread[threadId] ?: 0

    private fun isThreadCleanAtRev(threadId: Long, expectedRev: Long): Boolean =
        threadId !in deletedIds &&
            mutatingCount(threadId) == 0 &&
            threadRevision(threadId) == expectedRev

    private fun bumpRevision(threadId: Long): Long {
        val next = threadRevision(threadId) + 1L
        threadRevisionByThread[threadId] = next
        return next
    }

    private fun enterThreadMutation(threadId: Long) {
        mutatingCountByThread[threadId] = mutatingCount(threadId) + 1
        bumpRevision(threadId)
    }

    private fun exitThreadMutation(threadId: Long) {
        val nextCount = (mutatingCount(threadId) - 1).coerceAtLeast(0)
        if (nextCount == 0) {
            mutatingCountByThread.remove(threadId)
        } else {
            mutatingCountByThread[threadId] = nextCount
        }
        bumpRevision(threadId)
        if (nextCount == 0 && !stopped) {
            control.launch {
                val cur = _state.value
                if (!stopped &&
                    cur.view == AssistantView.THREAD &&
                    cur.selectedThreadId == threadId &&
                    cur.viewingThread == null &&
                    cur.activeStub?.threadId != threadId &&
                    polledThreadId != threadId &&
                    threadId !in deletedIds
                ) {
                    refreshSelectedUnpolledThread(threadId)
                }
            }
        }
    }

    private fun timeoutWindowMs(): Long {
        val sec = _state.value.config?.turnTimeoutSec ?: DEFAULT_TURN_TIMEOUT_SEC
        return sec * 1_000L + STALLED_GRACE_MS
    }

    private fun pollDeadlineMs(): Long = pollStartedAtMs + timeoutWindowMs()

    private fun backoffDelayMs(errorStep: Int): Long = when {
        errorStep <= 1 -> 1_000L
        errorStep == 2 -> 2_000L
        else -> 4_000L
    }

    private fun stubFromThread(
        thread: ThreadDetailDto,
        assistantMsg: AssistantMessageDto?,
    ): ActiveAttemptStub? {
        val msg = assistantMsg ?: return null
        if (msg.attemptId.isBlank()) return null
        val precedingUser = thread.messages
            .lastOrNull { it.role == "user" && it.ordinal <= msg.ordinal }
        return ActiveAttemptStub(
            threadId = thread.id,
            messageId = msg.id,
            attemptId = msg.attemptId,
            attemptNum = msg.attemptNum,
            action = msg.action,
            displayText = precedingUser?.displayText ?: thread.title,
            startedAt = msg.startedAt,
            provider = thread.provider,
            model = thread.model,
        )
    }

    private fun resolveInitialSelection(
        config: AssistantConfigDto,
        prefs: AssistantUiPrefsDto?,
    ): Pair<String?, String?> {
        val available = config.providers.filter { it.available }
        if (available.isEmpty()) return null to null

        val chosenProvider = prefs?.provider?.let { savedId ->
            available.firstOrNull { it.id == savedId }
        } ?: available.firstOrNull { it.id == config.defaultProvider }
            ?: available.first()

        val chosenModel = resolveModelForProvider(chosenProvider, prefs?.model)
        return chosenProvider.id to chosenModel
    }

    private fun resolveModelForProvider(
        provider: AssistantProviderDto?,
        preferredModel: String?,
    ): String? {
        if (provider == null) return preferredModel
        if (preferredModel != null && preferredModel in provider.models) return preferredModel
        if (provider.defaultModel != null) return provider.defaultModel
        return provider.models.firstOrNull()
    }

    private fun isRetryable(error: Throwable): Boolean =
        isNetworkError(error) || (error as? AssistantHttpException)?.isServerError == true

    private fun describeError(error: Throwable): String = when {
        error is AssistantHttpException -> error.detail ?: "HTTP ${error.status}"
        isNetworkError(error) -> "Offline — check connection"
        else -> "Unexpected error"
    }

    companion object {
        const val TAG = "assistant"
        const val ACTION_MESSAGE = "message"
        const val ACTION_APPLY = "apply"
        const val ACTION_RECOVER = "recover"

        const val MODULE_DISABLED_MESSAGE = "Assistant is disabled on the server"
        const val REPLAY_MAX_AGE_MS = 23L * 60L * 60L * 1_000L

        private const val POLL_INTERVAL_MS = 1_000L
        private const val DEFAULT_TURN_TIMEOUT_SEC = 360
        private const val STALLED_GRACE_MS = 15_000L
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_CONFLICT = 409

        private fun registerProcessLifecycle(onStart: () -> Unit, onStop: () -> Unit) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) = onStart()
                    override fun onStop(owner: LifecycleOwner) = onStop()
                },
            )
        }
    }
}
