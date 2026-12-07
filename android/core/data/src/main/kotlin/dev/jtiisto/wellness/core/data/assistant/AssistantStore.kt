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

    private var polledThreadId: Long? = null
    private var polledAttemptId: String? = null
    private var pollJob: Job? = null
    private var pollStartedAtMs: Long = 0L
    private var latestPolledSnapshot: ThreadDetailDto? = null

    private var commandInFlight = false
    private var commandJob: Job? = null
    private var pendingReplay: PendingReplaySubmission? = null
    private var unresolvedRecoveryJob: Job? = null

    private val mutatingCountByThread = mutableMapOf<Long, Int>()
    private val threadRevisionByThread = mutableMapOf<Long, Long>()
    private val deletedIds = mutableSetOf<Long>()
    private val acceptedAttempts = linkedMapOf<String, AcceptedAttemptRef>()
    private val terminalObservedAttemptIds = mutableSetOf<String>()
    private val syncedAttemptIds = mutableSetOf<String>()

    private val unresolvedAttemptIds: Set<String>
        get() = acceptedAttempts.keys - terminalObservedAttemptIds

    /** Read pending replay snapshot on [controlContext] for diagnostic and unit-test assertions. */
    internal suspend fun awaitPendingReplay(): PendingReplaySubmission? =
        withContext(controlContext) { pendingReplay }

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

    fun invalidatePendingReplay() {
        if (stopped) return
        control.launch {
            pendingReplay = null
        }
    }

    fun selectProvider(providerId: String) {
        if (stopped) return
        control.launch {
            val cfg = _state.value.config
            val provider = cfg?.providers?.firstOrNull { it.id == providerId }
            if (provider != null && !provider.available) return@launch
            val nextModel = resolveModelForProvider(provider, preferredModel = null)
            pendingReplay = null
            _state.update {
                it.copy(selectedProvider = providerId, selectedModel = nextModel)
            }
            persistUiPrefsAsync(providerId, nextModel)
        }
    }

    fun selectModel(modelId: String?) {
        if (stopped) return
        control.launch {
            pendingReplay = null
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
                val snapshot = readResult.detail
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
                    _state.update { cur ->
                        val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == id
                        cur.copy(
                            viewingThread = if (show) readResult.detail else cur.viewingThread,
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
            pendingReplay = null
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

            launchTurnCommand(
                target = target,
                draftRevision = draftRevision,
                mutatedThreadId = threadId,
                canNavigateOn201 = false,
                launchGen = launchGen,
                stubAction = action,
                stubDisplayText = displayText,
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
    ) {
        if (stopped) return
        control.launch {
            if (stopped || commandInFlight) return@launch
            val launchGen = viewIntentGeneration
            val target = ReplayTarget.RetryTurn(
                threadId = threadId,
                expectedAttemptId = expectedAttemptId,
            )
            val failedMsg = _state.value.viewingThread
                ?.takeIf { it.id == threadId }
                ?.messages
                ?.lastOrNull { it.attemptId == expectedAttemptId }
            val stubAction = failedMsg?.action ?: ACTION_MESSAGE

            launchTurnCommand(
                target = target,
                draftRevision = 0L,
                mutatedThreadId = threadId,
                canNavigateOn201 = false,
                launchGen = launchGen,
                stubAction = stubAction,
                stubDisplayText = "Retrying turn…",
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
        message: String? = null,
        draftRevision: Long = 0L,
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
            val stubAction = if (action == ACTION_APPLY) ACTION_APPLY else ACTION_MESSAGE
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

    private fun launchTurnCommand(
        target: ReplayTarget,
        draftRevision: Long,
        mutatedThreadId: Long?,
        sourceThreadFor404: Long? = mutatedThreadId,
        canNavigateOn201: Boolean,
        launchGen: Long,
        stubAction: String,
        stubDisplayText: String,
        encodeRequest: (clientRequestId: String, syncNote: String?) -> String,
        dispatchRaw: suspend (encodedJsonBody: String) -> TurnAdmissionResponseDto,
        onAccepted: (Long) -> Unit,
    ) {
        commandInFlight = true
        val job = control.launch {
            val myJob = currentCoroutineContext()[Job]
            var enteredMutation = false
            var deferredFailure: Throwable? = null
            try {
                val existingReplay = pendingReplay
                val replayMatch = existingReplay != null &&
                    existingReplay.target == target &&
                    existingReplay.draftRevision == draftRevision

                val encodedBody = if (replayMatch) {
                    existingReplay.encodedBody
                } else {
                    pendingReplay = null
                    _state.update { it.copy(submission = SubmissionPhase.SyncingPreTurn()) }
                    val syncNote = barrier.run()
                    val reqId = newClientRequestId()
                    val encoded = encodeRequest(reqId, syncNote)
                    pendingReplay = PendingReplaySubmission(
                        clientRequestId = reqId,
                        target = target,
                        encodedBody = encoded,
                        draftRevision = draftRevision,
                    )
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
                    pendingReplay = null
                    onAccepted(draftRevision)
                    onTurnAccepted(
                        admission = admission,
                        stubAction = stubAction,
                        stubDisplayText = stubDisplayText,
                        canNavigate = canNavigateOn201,
                        capturedIntentGen = launchGen,
                    )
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
                    sourceThreadFor404 = sourceThreadFor404,
                    launchGen = launchGen,
                )
            }
        }
        commandJob = job
    }

    private suspend fun handleLaunchFailure(
        error: Throwable,
        sourceThreadFor404: Long?,
        launchGen: Long,
    ) {
        val http = error as? AssistantHttpException
        if (http != null) {
            if (http.isAuthoritativeThreadNotFound && sourceThreadFor404 != null) {
                pendingReplay = null
                handleAuthoritativeThreadDeleted(threadId = sourceThreadFor404)
                return
            }
            if (http.status == HTTP_CONFLICT && http.errorCode == AssistantHttpException.ERROR_BUSY) {
                pendingReplay = null
                handleBusyLaunchConflict(http, launchGen)
                return
            }
            if (http.status in 400..499) {
                // Deterministic 4xx (including 422 validation_error / schema_validation and 409 conflicts)
                // ALWAYS clears PendingReplaySubmission while preserving user draft!
                pendingReplay = null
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

        // Transport / timeout / 5xx: RETAIN `pendingReplay` for idempotent client_request_id replay!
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

    fun stopTurn(threadId: Long, attemptId: String) {
        if (stopped) return
        control.launch {
            if (stopped) return@launch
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
                        noteTerminalAttemptSideEffects(resolvedAttemptId, resp.coachMutated)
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

    fun dismissProposal(threadId: Long, proposalMessageId: Long) {
        if (stopped) return
        control.launch {
            if (stopped) return@launch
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
            // Preserve user draft; mark proposalOpen = false in viewingThread and refresh cache!
            _state.update { cur ->
                val updatedViewing = cur.viewingThread?.let { vt ->
                    if (vt.id == threadId) vt.copy(proposalOpen = false, proposalMessageId = null) else vt
                }
                cur.copy(
                    viewingThread = updatedViewing,
                    history = cur.history.map { row ->
                        if (row.id == threadId) row.copy(proposalOpen = false, proposalMessageId = null) else row
                    },
                )
            }
            // Refresh live thread snapshot best-effort so payload_cache reflects dismissed proposal.
            if (polledThreadId != threadId && threadId !in deletedIds) {
                refreshSelectedUnpolledThread(threadId)
            }
        }
    }

    fun deleteThread(threadId: Long) {
        if (stopped) return
        control.launch {
            if (stopped) return@launch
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
        )

        if (polledAttemptId == null || polledAttemptId == admission.attemptId) {
            val newPollGen = ++pollGeneration
            bumpRevision(admission.threadId)
            pollStartedAtMs = elapsedRealtime()
            polledThreadId = admission.threadId
            polledAttemptId = admission.attemptId
            pollJob?.cancel()

            val shouldNavigate = canNavigate && viewIntentGeneration == capturedIntentGen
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
                    isStalledPoll = false,
                )
            }
            unresolvedRecoveryJob?.cancel()
            unresolvedRecoveryJob = null
            pollJob = if (isForeground) launchPollLoop(admission.threadId, admission.attemptId, newPollGen) else null
            return
        }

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
        val newPollGen = ++pollGeneration
        bumpRevision(candidateThreadId)
        pollStartedAtMs = elapsedRealtime()
        polledThreadId = candidateThreadId
        polledAttemptId = candidateAttemptId
        latestPolledSnapshot = liveSnapshotOrNull

        val oldJob = pollJob
        pollJob = null
        if (oldJob != null && oldJob !== currentCoroutineContext()[Job]) {
            oldJob.cancel()
        }

        val shouldNavigate = canNavigate && viewIntentGeneration == capturedIntentGen
        _state.update { cur ->
            val nextView = if (shouldNavigate) AssistantView.THREAD else cur.view
            val nextSelected = if (shouldNavigate) candidateThreadId else cur.selectedThreadId
            val publishViewing = liveSnapshotOrNull != null &&
                nextView == AssistantView.THREAD &&
                nextSelected == candidateThreadId &&
                (capturedOpenGen == null || openGeneration == capturedOpenGen)
            cur.copy(
                view = nextView,
                selectedThreadId = nextSelected,
                viewingThread = when {
                    publishViewing -> liveSnapshotOrNull
                    shouldNavigate -> cur.viewingThread?.takeIf { it.id == candidateThreadId }
                    else -> cur.viewingThread
                },
                viewingIsStaleCache = if (publishViewing) false else cur.viewingIsStaleCache,
                activeStub = stubOrNull,
                polledThreadId = candidateThreadId,
                polledAttemptId = candidateAttemptId,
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

        // Step 1: single synchronous, non-suspending state + optional poll-release commit!
        val committedRev = bumpRevision(threadId)
        val isTerminal = TurnStatus.fromWire(snapshot.status).isTerminal
        val latestAssistant = snapshot.messages.lastOrNull { it.role == "assistant" }
        if (isTerminal && latestAssistant != null && latestAssistant.attemptId.isNotBlank()) {
            noteTerminalAttemptSideEffects(latestAssistant.attemptId, latestAssistant.coachMutated)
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
            cur.copy(
                view = nextView,
                selectedThreadId = nextSelected,
                viewingThread = if (shouldSetViewing) snapshot else cur.viewingThread,
                viewingIsStaleCache = if (shouldSetViewing) false else cur.viewingIsStaleCache,
                activeStub = nextStub,
                polledThreadId = if (clearPollIfMatchesTuple) null else cur.polledThreadId,
                polledAttemptId = if (clearPollIfMatchesTuple) null else cur.polledAttemptId,
                isStalledPoll = if (clearPollIfMatchesTuple) false else cur.isStalledPoll,
            )
        }

        if (polledAttemptId == null && unresolvedAttemptIds.isNotEmpty()) {
            ensureUnresolvedRecoveryRunning()
        }

        // Step 2: serialized Room persistence — touches ZERO poll-ownership fields!
        if (isTerminal && rawJson != null) {
            repository.cacheAcceptedTerminalThread(threadId, rawJson) {
                withContext(controlContext) {
                    isThreadCleanAtRev(threadId, committedRev)
                }
            }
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
    ): Boolean {
        val threadId = snapshot.id
        if (!TurnStatus.fromWire(snapshot.status).isTerminal) return false
        if (requiredOpenGen != null && openGeneration != requiredOpenGen) return false
        if (polledThreadId == threadId) return false
        if (!isThreadCleanAtRev(threadId, targetRev)) return false

        // Step 1: non-suspending commit independent of any unrelated thread's poll tuple (R18-M2)
        val committedRev = bumpRevision(threadId)
        val latestAssistant = snapshot.messages.lastOrNull { it.role == "assistant" }
        if (latestAssistant != null && latestAssistant.attemptId.isNotBlank()) {
            noteTerminalAttemptSideEffects(latestAssistant.attemptId, latestAssistant.coachMutated)
        }
        _state.update { cur ->
            val shouldSetViewing = cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
            cur.copy(
                viewingThread = if (shouldSetViewing) snapshot else cur.viewingThread,
                viewingIsStaleCache = if (shouldSetViewing) false else cur.viewingIsStaleCache,
            )
        }

        // Step 2: serialized Room persistence
        if (rawJson != null) {
            repository.cacheAcceptedTerminalThread(threadId, rawJson) {
                withContext(controlContext) {
                    polledThreadId != threadId && isThreadCleanAtRev(threadId, committedRev)
                }
            }
        }
        return true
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
                if (isThreadCleanAtRev(id, revAtStart)) {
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
            val newlyTerminal = noteTerminalAttemptSideEffects(receipt.attemptId, receipt.coachMutated)
            if (newlyTerminal) {
                bumpRevision(receipt.threadId)
                return ReconcileResult(bumpedThreadId = receipt.threadId, revDelta = 1L)
            }
        }
        return ReconcileResult(null, 0L)
    }

    private fun noteTerminalAttemptSideEffects(attemptId: String, coachMutated: Boolean): Boolean {
        if (attemptId.isBlank()) return false
        val newlyTerminal = terminalObservedAttemptIds.add(attemptId)
        if (coachMutated && syncedAttemptIds.add(attemptId)) {
            requestCoachSync()
            events.post(AssistantEvent.CoachPlanUpdated)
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
            bumpRevision(threadId)
            latestPolledSnapshot = snapshot
            val updatedStub = stubFromThread(snapshot, latest) ?: _state.value.activeStub
            _state.update { cur ->
                val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
                cur.copy(
                    activeStub = updatedStub,
                    viewingThread = if (show) snapshot else cur.viewingThread,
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
            val newGen = ++pollGeneration
            bumpRevision(threadId)
            pollStartedAtMs = elapsedRealtime()
            registerAcceptedAttempt(threadId, latest.attemptId, latest.id)
            polledAttemptId = latest.attemptId
            latestPolledSnapshot = snapshot
            val nextStub = stubFromThread(snapshot, latest)
            _state.update { cur ->
                val show = cur.view == AssistantView.THREAD && cur.selectedThreadId == threadId
                cur.copy(
                    activeStub = nextStub,
                    polledThreadId = threadId,
                    polledAttemptId = latest.attemptId,
                    viewingThread = if (show) snapshot else cur.viewingThread,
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
        val rows = try {
            repository.history(
                currentDeletedIds = { withContext(controlContext) { deletedIds.toSet() } },
                currentKeepIds = {
                    withContext(controlContext) {
                        setOfNotNull(polledThreadId, _state.value.selectedThreadId)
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
        if (mySeq >= highestPublishedHistorySeq) {
            highestPublishedHistorySeq = mySeq
            _state.update { it.copy(history = rows.filterNot { row -> row.id in deletedIds }) }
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
