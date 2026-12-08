package dev.jtiisto.wellness.feature.assistant

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.jtiisto.wellness.core.data.assistant.AssistantState
import dev.jtiisto.wellness.core.data.assistant.AssistantStore
import dev.jtiisto.wellness.core.data.assistant.AssistantView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.ZoneId

/**
 * ViewModel for `:feature:assistant` (`specs/assistant.md` §4).
 *
 * App-lived turn lifecycles, polling, pre-turn sync barrier execution, and
 * idempotent `client_request_id` replay stay inside [AssistantStore]. This
 * ViewModel owns revision-fenced text drafts (`newThreadDraft`, `starterDrafts`,
 * `threadDrafts`), the open `StarterSheet`, and proposal/attempt-bound modal & confirmation states.
 *
 * Every mutation callback carries the exact rendered `(threadId, proposalMessageId)`
 * / `expectedAttemptId` / modal identity so a tap delivered before recomposition
 * can never approve or act on a superseding snapshot.
 */
class AssistantViewModel(
    private val store: AssistantStore,
    val zone: ZoneId,
) : ViewModel() {

    val state: StateFlow<AssistantState> = store.state

    private val _ui = MutableStateFlow(AssistantUiState())
    val ui: StateFlow<AssistantUiState> = _ui.asStateFlow()

    init {
        viewModelScope.launch {
            store.state.collect { latest ->
                _ui.update { cur -> AssistantUiLogic.reconcileUiState(cur, latest) }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch { store.initialize() }
    }

    fun retryLoad() {
        store.onForeground()
    }

    // ---- Navigation & active poll helpers ----------------------------------

    fun openNewThread() = store.openNewThread()

    fun openHistory() = store.openHistory()

    fun openThread(id: Long) = store.openThread(id)

    fun openPolledThread() {
        state.value.polledThreadId?.let(store::openThread)
    }

    fun cancelSubmissionLocally() = store.cancelSubmissionLocally()

    fun recheckActivePoll() = store.recheckActivePoll()

    fun retryPendingReplay(clientRequestId: String) {
        _ui.update { it.copy(showPendingReplaysSheet = false) }
        store.retryPendingReplay(clientRequestId)
    }

    fun discardPendingReplay(clientRequestId: String) = store.discardPendingReplay(clientRequestId)

    fun openPendingReplaysSheet() {
        if (state.value.pendingReplays.isEmpty() || state.value.submission != null) return
        _ui.update { it.copy(showPendingReplaysSheet = true) }
    }

    fun dismissPendingReplaysSheet() {
        _ui.update { it.copy(showPendingReplaysSheet = false) }
    }

    // ---- NEW_THREAD controls -----------------------------------------------

    fun selectProvider(providerId: String) = store.selectProvider(providerId)

    fun selectModel(modelId: String?) = store.selectModel(modelId)

    /**
     * Opens the `StarterSheet` for [starterId] (`specs/assistant.md` §4.2); a tap is
     * ignored while launch controls are disabled or the starter is unknown.
     */
    fun openStarterSheet(starterId: String) {
        val storeState = state.value
        if (storeState.view != AssistantView.NEW_THREAD) return
        if (!AssistantUiLogic.canLaunchNewThread(storeState)) return
        if (storeState.starters.none { it.id == starterId }) return
        _ui.update { it.copy(openStarterId = starterId) }
    }

    /**
     * `BACK`, swipe-dismiss and system Back on the sheet rendered for [starterId]:
     * closes it and keeps the draft. Ignored when another sheet has replaced it.
     */
    fun dismissStarterSheet(starterId: String) {
        _ui.update { cur -> if (cur.openStarterId == starterId) cur.copy(openStarterId = null) else cur }
    }

    fun onStarterDraftChanged(starterId: String, text: String) {
        if (_ui.value.draftForStarter(starterId).text == text) return
        _ui.update { cur ->
            val updated = cur.draftForStarter(starterId).updateText(text)
            cur.copy(starterDrafts = cur.starterDrafts + (starterId to updated))
        }
        store.invalidatePendingReplayForNewThread(starterId)
    }

    fun onNewThreadDraftChanged(text: String) {
        if (_ui.value.newThreadDraft.text == text) return
        _ui.update { cur -> cur.copy(newThreadDraft = cur.newThreadDraft.updateText(text)) }
        store.invalidatePendingReplayForNewThread(starterId = null)
    }

    /** Free-form composer `SEND`: never carries `starter_id`, never touches `starterDrafts`. */
    fun submitNewThread() {
        val storeState = state.value
        val uiSnapshot = _ui.value
        if (!AssistantUiLogic.canSendNewThread(storeState, uiSnapshot.newThreadDraft.text)) return
        val messageOrNull = uiSnapshot.newThreadDraft.text.trim().takeIf { it.isNotEmpty() } ?: return

        store.startThread(
            message = messageOrNull,
            starterId = null,
            draftRevision = uiSnapshot.newThreadDraft.revision,
            validateKnownState = true,
            onAccepted = { acceptedRev ->
                _ui.update { cur ->
                    val cleared = cur.newThreadDraft.clearIfMatches(acceptedRev)
                    if (cleared == cur.newThreadDraft) cur else cur.copy(newThreadDraft = cleared)
                }
            },
        )
    }

    /**
     * `StarterSheet` `SEND` for the sheet rendered for [starterId] (ignored when
     * another sheet has replaced it): closes the sheet, then runs the same
     * `PreTurnSyncBarrier` → `POST /threads` path as a free-form send with
     * `starter_id` and the trimmed text (omitted when blank). A `201` clears only
     * this starter's draft, and only at the submitted revision.
     */
    fun submitStarter(starterId: String) {
        val storeState = state.value
        val reconciled = AssistantUiLogic.reconcileUiState(_ui.value, storeState)
        if (reconciled != _ui.value) {
            _ui.value = reconciled
        }
        if (reconciled.openStarterId != starterId) return
        val draft = reconciled.draftForStarter(starterId)
        if (!AssistantUiLogic.canSendStarter(storeState, starterId, draft.text)) return

        _ui.update { it.copy(openStarterId = null) }
        store.startThread(
            message = draft.text.trim().takeIf { it.isNotEmpty() },
            starterId = starterId,
            draftRevision = draft.revision,
            validateKnownState = true,
            onAccepted = { acceptedRev -> clearStarterDraftOnAccepted(starterId, acceptedRev) },
        )
    }

    private fun clearStarterDraftOnAccepted(starterId: String, acceptedRevision: Long) {
        _ui.update { cur ->
            val existing = cur.starterDrafts[starterId] ?: return@update cur
            val next = existing.clearIfMatches(acceptedRevision)
            if (next == existing) cur else cur.copy(starterDrafts = cur.starterDrafts + (starterId to next))
        }
    }

    // ---- THREAD drafts & same-thread commands ------------------------------

    fun onThreadDraftChanged(threadId: Long, text: String) {
        if (_ui.value.draftForThread(threadId).text == text) return
        _ui.update { cur ->
            val updated = cur.draftForThread(threadId).updateText(text)
            cur.copy(threadDrafts = cur.threadDrafts + (threadId to updated))
        }
        store.invalidatePendingReplayForThreadDraft(threadId)
    }

    fun sendReply(threadId: Long) {
        val storeState = state.value
        if (!AssistantUiLogic.canLaunchTurnFromThread(storeState)) return
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId || !vt.resumable || !AssistantUiLogic.canUseThreadProvider(storeState.config, vt.provider)) {
            return
        }
        val draft = _ui.value.draftForThread(threadId)
        val normalizedMessage = draft.text.trim().takeIf { it.isNotEmpty() } ?: return

        _ui.update { cur ->
            val modal = cur.activeModal
            if (modal is AssistantModal.CompactReply && modal.threadId == threadId) {
                cur.copy(activeModal = null)
            } else {
                cur
            }
        }
        store.sendMessage(
            threadId = threadId,
            message = normalizedMessage,
            action = AssistantStore.ACTION_MESSAGE,
            draftRevision = draft.revision,
            validateKnownState = true,
            onAccepted = { acceptedRev -> clearThreadDraftOnAccepted(threadId, acceptedRev) },
        )
    }

    fun applyProposalInline(threadId: Long, expectedProposalMessageId: Long) {
        val storeState = state.value
        val uiSnapshot = _ui.value
        if (!AssistantUiLogic.canLaunchTurnFromThread(storeState)) return
        if (AssistantUiLogic.conflictingReplayForInlineApply(
                state = storeState,
                ui = uiSnapshot,
                threadId = threadId,
                proposalMessageId = expectedProposalMessageId,
            ) != null
        ) {
            return
        }
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId ||
            !vt.proposalOpen ||
            vt.proposalMessageId != expectedProposalMessageId ||
            !vt.resumable ||
            !AssistantUiLogic.canUseThreadProvider(storeState.config, vt.provider)
        ) {
            return
        }
        val draft = uiSnapshot.draftForThread(threadId)
        store.sendMessage(
            threadId = threadId,
            message = draft.text.trim().takeIf { it.isNotEmpty() },
            action = AssistantStore.ACTION_APPLY,
            proposalMessageId = expectedProposalMessageId,
            draftRevision = draft.revision,
            validateKnownState = true,
            onAccepted = { acceptedRev -> clearThreadDraftOnAccepted(threadId, acceptedRev) },
        )
    }

    fun cancelProposal(threadId: Long, expectedProposalMessageId: Long) {
        val storeState = state.value
        if (!AssistantUiLogic.isIdleTerminalThread(storeState)) return
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId || !vt.proposalOpen || vt.proposalMessageId != expectedProposalMessageId) return
        store.dismissProposal(
            threadId = threadId,
            proposalMessageId = expectedProposalMessageId,
            validateKnownState = true,
        )
    }

    fun retryLatestTurn(threadId: Long, expectedAttemptId: String) {
        val storeState = state.value
        if (!AssistantUiLogic.canLaunchTurnFromThread(storeState)) return
        if (AssistantUiLogic.conflictingReplayForRetry(storeState, threadId, expectedAttemptId) != null) return
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId) return
        val tail = vt.messages.lastOrNull() ?: return
        if (tail.role != "assistant" || tail.attemptId != expectedAttemptId || tail.status != "failed") return
        if (!AssistantUiLogic.canUseThreadProvider(storeState.config, vt.provider)) return
        if (tail.ordinal >= 3 && !vt.resumable) return
        store.retryTurn(
            threadId = threadId,
            expectedAttemptId = expectedAttemptId,
            knownSourceAction = tail.action,
            validateKnownState = true,
        )
    }

    // ---- Cross-provider sheets & compact (< 480dp) dialogs -----------------

    fun openContinueOnSheet(threadId: Long) {
        val storeState = state.value
        if (!AssistantUiLogic.canContinueIdleOnProvider(storeState)) return
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId) return
        val (provider, model) = AssistantUiLogic.resolveInitialForkTarget(
            state = storeState,
            sourceThreadId = threadId,
            sourceProviderId = vt.provider,
            action = AssistantStore.ACTION_MESSAGE,
        ) ?: return
        _ui.update {
            it.copy(
                activeModal = AssistantModal.ContinueOnProvider(
                    threadId = threadId,
                    provider = provider,
                    model = model,
                ),
            )
        }
    }

    fun openRecoverOnSheet(threadId: Long, expectedAttemptId: String) {
        val storeState = state.value
        if (!AssistantUiLogic.canLaunchTurnFromThread(storeState)) return
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId) return
        val tail = vt.messages.lastOrNull() ?: return
        if (tail.role != "assistant" ||
            tail.attemptId != expectedAttemptId ||
            (tail.status != "failed" && tail.status != "cancelled")
        ) {
            return
        }
        val (provider, model) = AssistantUiLogic.resolveInitialForkTarget(
            state = storeState,
            sourceThreadId = threadId,
            sourceProviderId = vt.provider,
            action = AssistantStore.ACTION_RECOVER,
            expectedAttemptId = expectedAttemptId,
        ) ?: return
        _ui.update {
            it.copy(
                activeModal = AssistantModal.RecoverOnProvider(
                    threadId = threadId,
                    expectedAttemptId = expectedAttemptId,
                    provider = provider,
                    model = model,
                    sourceAction = tail.action,
                ),
            )
        }
    }

    fun openApplyOnSheet(threadId: Long, expectedProposalMessageId: Long) {
        val storeState = state.value
        if (!AssistantUiLogic.canLaunchTurnFromThread(storeState)) return
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId || !vt.proposalOpen || vt.proposalMessageId != expectedProposalMessageId) return
        val (provider, model) = AssistantUiLogic.resolveInitialForkTarget(
            state = storeState,
            sourceThreadId = threadId,
            sourceProviderId = vt.provider,
            action = AssistantStore.ACTION_APPLY,
            proposalMessageId = expectedProposalMessageId,
        ) ?: return
        _ui.update {
            it.copy(
                activeModal = AssistantModal.ApplyOnProvider(
                    threadId = threadId,
                    capturedProposalMessageId = expectedProposalMessageId,
                    provider = provider,
                    model = model,
                ),
            )
        }
    }

    fun openCompactApplyDialog(threadId: Long, expectedProposalMessageId: Long) {
        val storeState = state.value
        if (!AssistantUiLogic.canLaunchTurnFromThread(storeState)) return
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId ||
            !vt.proposalOpen ||
            vt.proposalMessageId != expectedProposalMessageId ||
            !vt.resumable ||
            !AssistantUiLogic.canUseThreadProvider(storeState.config, vt.provider)
        ) {
            return
        }
        _ui.update {
            it.copy(
                activeModal = AssistantModal.CompactApply(
                    threadId = threadId,
                    capturedProposalMessageId = expectedProposalMessageId,
                ),
            )
        }
    }

    fun openCompactReplyDialog(threadId: Long) {
        val storeState = state.value
        if (!AssistantUiLogic.canLaunchTurnFromThread(storeState)) return
        val vt = storeState.viewingThread ?: return
        if (vt.id != threadId || !vt.resumable || !AssistantUiLogic.canUseThreadProvider(storeState.config, vt.provider)) {
            return
        }
        _ui.update { it.copy(activeModal = AssistantModal.CompactReply(threadId = threadId)) }
    }

    fun selectModalProvider(providerId: String) {
        val cfg = state.value.config
        if (!AssistantUiLogic.isProviderExplicitlyAvailable(cfg, providerId)) return
        val resolvedModel = AssistantUiLogic.resolveModelForProvider(cfg, providerId)
        _ui.update { cur ->
            val nextModal = when (val m = cur.activeModal) {
                is AssistantModal.ContinueOnProvider ->
                    if (m.provider == providerId) m else m.copy(provider = providerId, model = resolvedModel)
                is AssistantModal.RecoverOnProvider ->
                    if (m.provider == providerId) m else m.copy(provider = providerId, model = resolvedModel)
                is AssistantModal.ApplyOnProvider ->
                    if (m.provider == providerId) m else m.copy(provider = providerId, model = resolvedModel)
                else -> m
            }
            if (nextModal == cur.activeModal) cur else cur.copy(activeModal = nextModal)
        }
        // Do NOT clear pendingReplay before confirmation: re-selecting the same
        // target after a lost 201 must still match `existingReplay.target == target`.
    }

    fun selectModalModel(modelId: String?) {
        _ui.update { cur ->
            val nextModal = when (val m = cur.activeModal) {
                is AssistantModal.ContinueOnProvider ->
                    if (m.model == modelId) m else m.copy(model = modelId)
                is AssistantModal.RecoverOnProvider ->
                    if (m.model == modelId) m else m.copy(model = modelId)
                is AssistantModal.ApplyOnProvider ->
                    if (m.model == modelId) m else m.copy(model = modelId)
                else -> m
            }
            if (nextModal == cur.activeModal) cur else cur.copy(activeModal = nextModal)
        }
    }

    fun dismissModal() {
        _ui.update { it.copy(activeModal = null) }
    }

    fun confirmModal(expectedModal: AssistantModal) {
        val storeState = state.value
        val reconciled = AssistantUiLogic.reconcileUiState(_ui.value, storeState)
        if (reconciled != _ui.value) {
            _ui.value = reconciled
        }
        val modal = reconciled.activeModal ?: return
        if (modal != expectedModal) return
        if (AssistantUiLogic.conflictingReplayForModal(storeState, reconciled, modal) != null) return

        when (modal) {
            is AssistantModal.ContinueOnProvider -> {
                val draft = reconciled.draftForThread(modal.threadId)
                val normalizedMessage = draft.text.trim().takeIf { it.isNotEmpty() } ?: return
                _ui.update { it.copy(activeModal = null) }
                store.forkThread(
                    sourceThreadId = modal.threadId,
                    provider = modal.provider,
                    model = modal.model,
                    action = AssistantStore.ACTION_MESSAGE,
                    message = normalizedMessage,
                    draftRevision = draft.revision,
                    validateKnownState = true,
                    onAccepted = { acceptedRev -> clearThreadDraftOnAccepted(modal.threadId, acceptedRev) },
                )
            }

            is AssistantModal.RecoverOnProvider -> {
                _ui.update { it.copy(activeModal = null) }
                store.forkThread(
                    sourceThreadId = modal.threadId,
                    provider = modal.provider,
                    model = modal.model,
                    action = AssistantStore.ACTION_RECOVER,
                    expectedAttemptId = modal.expectedAttemptId,
                    knownSourceAction = modal.sourceAction,
                    validateKnownState = true,
                )
            }

            is AssistantModal.ApplyOnProvider -> {
                val draft = reconciled.draftForThread(modal.threadId)
                _ui.update { it.copy(activeModal = null) }
                store.forkThread(
                    sourceThreadId = modal.threadId,
                    provider = modal.provider,
                    model = modal.model,
                    action = AssistantStore.ACTION_APPLY,
                    proposalMessageId = modal.capturedProposalMessageId,
                    message = draft.text.trim().takeIf { it.isNotEmpty() },
                    draftRevision = draft.revision,
                    validateKnownState = true,
                    onAccepted = { acceptedRev -> clearThreadDraftOnAccepted(modal.threadId, acceptedRev) },
                )
            }

            is AssistantModal.CompactApply -> {
                val draft = reconciled.draftForThread(modal.threadId)
                _ui.update { it.copy(activeModal = null) }
                store.sendMessage(
                    threadId = modal.threadId,
                    message = draft.text.trim().takeIf { it.isNotEmpty() },
                    action = AssistantStore.ACTION_APPLY,
                    proposalMessageId = modal.capturedProposalMessageId,
                    draftRevision = draft.revision,
                    validateKnownState = true,
                    onAccepted = { acceptedRev -> clearThreadDraftOnAccepted(modal.threadId, acceptedRev) },
                )
            }

            is AssistantModal.CompactReply -> sendReply(modal.threadId)
        }
    }

    // ---- Stop turn & delete conversation confirmations ---------------------

    fun askStopTurn(threadId: Long, attemptId: String, action: String) {
        if (attemptId.isBlank()) return
        val candidate = StopConfirmationState(threadId = threadId, attemptId = attemptId, action = action)
        _ui.update { cur -> AssistantUiLogic.reconcileUiState(cur.copy(stopConfirmation = candidate), state.value) }
    }

    fun dismissStopTurn() {
        _ui.update { it.copy(stopConfirmation = null) }
    }

    fun confirmStopTurn(expectedStop: StopConfirmationState) {
        val reconciled = AssistantUiLogic.reconcileUiState(_ui.value, state.value)
        val stop = reconciled.stopConfirmation
        if (stop == null) {
            _ui.value = reconciled
            return
        }
        if (stop != expectedStop) {
            val keepUpgraded = stop.threadId == expectedStop.threadId &&
                stop.attemptId == expectedStop.attemptId
            _ui.value = reconciled.copy(stopConfirmation = if (keepUpgraded) stop else null)
            return
        }
        // Keep matching confirmation open across the cross-dispatcher gap until controlContext
        // accepts it or reports an action upgrade / ended attempt (`M4-R3-08`).
        _ui.value = reconciled
        store.stopTurn(
            threadId = stop.threadId,
            attemptId = stop.attemptId,
            validateKnownState = true,
            acknowledgedAction = stop.action,
            onControlDecision = { _, upgradedAction ->
                _ui.update { cur ->
                    val currentStop = cur.stopConfirmation
                    if (currentStop == null ||
                        currentStop.threadId != stop.threadId ||
                        currentStop.attemptId != stop.attemptId
                    ) {
                        cur
                    } else if (upgradedAction == AssistantStore.ACTION_APPLY) {
                        cur.copy(stopConfirmation = currentStop.copy(action = AssistantStore.ACTION_APPLY))
                    } else {
                        cur.copy(stopConfirmation = null)
                    }
                }
            },
        )
    }

    fun askDeleteThread(threadId: Long) {
        val storeState = state.value
        if (storeState.view != AssistantView.HISTORY) return
        if (!AssistantUiLogic.canDeleteHistoryThread(storeState, threadId)) return
        _ui.update { it.copy(confirmDeleteThreadId = threadId) }
    }

    fun dismissDeleteThread() {
        _ui.update { it.copy(confirmDeleteThreadId = null) }
    }

    fun confirmDeleteThread(expectedThreadId: Long) {
        val storeState = state.value
        val reconciled = AssistantUiLogic.reconcileUiState(_ui.value, storeState)
        val id = reconciled.confirmDeleteThreadId
        _ui.update { it.copy(confirmDeleteThreadId = null) }
        if (id != null &&
            id == expectedThreadId &&
            storeState.view == AssistantView.HISTORY &&
            AssistantUiLogic.canDeleteHistoryThread(storeState, id)
        ) {
            store.deleteThread(threadId = id, validateKnownState = true)
        }
    }

    private fun clearThreadDraftOnAccepted(threadId: Long, acceptedRevision: Long) {
        _ui.update { cur ->
            val existing = cur.threadDrafts[threadId] ?: return@update cur
            val next = existing.clearIfMatches(acceptedRevision)
            if (next == existing) cur else cur.copy(threadDrafts = cur.threadDrafts + (threadId to next))
        }
    }
}
