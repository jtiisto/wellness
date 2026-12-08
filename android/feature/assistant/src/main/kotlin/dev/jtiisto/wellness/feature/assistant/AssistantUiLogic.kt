package dev.jtiisto.wellness.feature.assistant

import dev.jtiisto.wellness.core.data.assistant.ActiveAttemptStub
import dev.jtiisto.wellness.core.data.assistant.AssistantConfigDto
import dev.jtiisto.wellness.core.data.assistant.AssistantProviderDto
import dev.jtiisto.wellness.core.data.assistant.AssistantStarterDto
import dev.jtiisto.wellness.core.data.assistant.AssistantState
import dev.jtiisto.wellness.core.data.assistant.AssistantStore
import dev.jtiisto.wellness.core.data.assistant.AssistantView
import dev.jtiisto.wellness.core.data.assistant.PendingReplayInfo
import dev.jtiisto.wellness.core.data.assistant.ReplayTarget
import dev.jtiisto.wellness.core.data.assistant.ThreadDetailDto
import dev.jtiisto.wellness.core.data.assistant.ThreadSummaryDto
import dev.jtiisto.wellness.core.data.assistant.TurnStatus

/**
 * Revision-fenced draft buffer (`specs/assistant.md` §4.1).
 *
 * A `201` clears a draft iff [revision] still matches the revision submitted at
 * launch time, so edits typed before a delayed `201` lands are never wiped.
 */
data class DraftState(
    val text: String = "",
    val revision: Long = 0L,
) {
    fun updateText(newText: String): DraftState =
        if (newText == text) this else DraftState(text = newText, revision = revision + 1L)

    fun clearIfMatches(submittedRevision: Long): DraftState =
        if (revision == submittedRevision && text.isNotEmpty()) {
            DraftState(text = "", revision = revision + 1L)
        } else {
            this
        }
}

data class StopConfirmationState(
    val threadId: Long,
    val attemptId: String,
    val action: String,
)

data class StopDialogCopy(
    val title: String,
    val body: String,
    val confirmLabel: String,
    val dismissLabel: String,
)

sealed interface AssistantModal {
    val threadId: Long

    /** Idle `CONTINUE ON…` sheet (`fork(action = "message")`). */
    data class ContinueOnProvider(
        override val threadId: Long,
        val provider: String,
        val model: String?,
    ) : AssistantModal

    /** Latest-row failed/cancelled `CONTINUE ON…` sheet (`fork(action = "recover")`). */
    data class RecoverOnProvider(
        override val threadId: Long,
        val expectedAttemptId: String,
        val provider: String,
        val model: String?,
        val sourceAction: String = AssistantStore.ACTION_APPLY,
    ) : AssistantModal

    /** Proposal-bound cross-provider `APPLY ON…` sheet (`fork(action = "apply")`). */
    data class ApplyOnProvider(
        override val threadId: Long,
        val capturedProposalMessageId: Long,
        val provider: String,
        val model: String?,
    ) : AssistantModal

    /** Compact (`screenHeightDp < 480`) `APPLY…` dialog bound to [capturedProposalMessageId]. */
    data class CompactApply(
        override val threadId: Long,
        val capturedProposalMessageId: Long,
    ) : AssistantModal

    /** Compact (`screenHeightDp < 480`) `REPLY…` dialog. */
    data class CompactReply(
        override val threadId: Long,
    ) : AssistantModal
}

data class AssistantUiState(
    val newThreadDraft: DraftState = DraftState(),
    /** Starter whose `StarterSheet` is open on `NEW_THREAD` (`specs/assistant.md` §4.2). */
    val openStarterId: String? = null,
    /** One revision-fenced draft per starter id, kept across sheet closes (§4.1). */
    val starterDrafts: Map<String, DraftState> = emptyMap(),
    val threadDrafts: Map<Long, DraftState> = emptyMap(),
    val activeModal: AssistantModal? = null,
    val stopConfirmation: StopConfirmationState? = null,
    val confirmDeleteThreadId: Long? = null,
    val showPendingReplaysSheet: Boolean = false,
) {
    fun draftForThread(threadId: Long): DraftState = threadDrafts[threadId] ?: DraftState()

    fun draftForStarter(starterId: String): DraftState = starterDrafts[starterId] ?: DraftState()
}

sealed interface ComposerMode {
    data object Hidden : ComposerMode

    data class Proposal(
        val threadId: Long,
        val proposalMessageId: Long,
        val isCompact: Boolean,
        val showSameThreadControls: Boolean,
        val canApplyOnOtherProvider: Boolean,
        val canLaunchTurns: Boolean = true,
    ) : ComposerMode

    data class ReplyOnly(
        val threadId: Long,
        val isCompact: Boolean,
        val canLaunchTurns: Boolean = true,
    ) : ComposerMode
}

sealed interface TranscriptItem {
    val key: String

    data class UserTurn(
        override val key: String,
        val action: String,
        val displayText: String,
        val timestampIso: String,
    ) : TranscriptItem

    data class CompletedAssistantTurn(
        override val key: String,
        val messageId: Long,
        val action: String,
        val responseMarkdown: String,
        val timestampIso: String,
        val attemptId: String = "",
    ) : TranscriptItem

    data class TerminatedAssistantTurn(
        override val key: String,
        val messageId: Long,
        val status: String,
        val action: String,
        val attemptId: String,
        val errorMessage: String,
        val timestampIso: String,
        val showRetry: Boolean,
        val retryLabel: String,
        val showContinueOn: Boolean,
    ) : TranscriptItem

    data class RunningAssistantTurn(
        override val key: String,
        val threadId: Long,
        val attemptId: String,
        val action: String,
        val startedAt: String,
        val progressStep: String?,
        val isStalled: Boolean,
        val canStop: Boolean,
    ) : TranscriptItem

    data class StaleCachedPendingTurn(
        override val key: String,
        val status: String,
        val timestampIso: String,
    ) : TranscriptItem
}

enum class AssistantHistoryMark {
    COMPLETED,
    FAILED,
    CANCELLED,
    ACTIVE,
}

data class TranscriptScrollRequest(
    val threadId: Long,
    val targetIndex: Int,
    val admittedAttemptId: String?,
)

/**
 * Stateful, JVM-tested scroll-anchor state machine for `ThreadView` (`M4-R2-06`, `M4-R3-09`).
 *
 * Anchors to `lastIndex`:
 * 1. Once when a thread first renders non-empty items (`threadId != anchoredThreadId`),
 * 2. Once per newly admitted local attempt once that attempt's row is present in the
 *    rendered transcript (`visibleAdmittedAttemptId != null && visibleAdmittedAttemptId != anchoredAttemptId`).
 *
 * [runPendingScroll] commits [markAnchored] **only after** the suspending scroll operation
 * completes without cancellation, so an interrupted layout pass retries on the next frame
 * instead of dropping the anchor.
 */
class TranscriptScrollTracker {
    var anchoredThreadId: Long? = null
        private set

    var anchoredAttemptId: String? = null
        private set

    fun pendingScrollTarget(
        threadId: Long?,
        itemCount: Int,
        visibleAdmittedAttemptId: String?,
    ): TranscriptScrollRequest? {
        if (threadId == null) {
            anchoredThreadId = null
            anchoredAttemptId = null
            return null
        }
        if (itemCount <= 0) return null
        if (threadId != anchoredThreadId) {
            return TranscriptScrollRequest(
                threadId = threadId,
                targetIndex = itemCount - 1,
                admittedAttemptId = visibleAdmittedAttemptId,
            )
        }
        if (visibleAdmittedAttemptId != null && visibleAdmittedAttemptId != anchoredAttemptId) {
            return TranscriptScrollRequest(
                threadId = threadId,
                targetIndex = itemCount - 1,
                admittedAttemptId = visibleAdmittedAttemptId,
            )
        }
        return null
    }

    fun markAnchored(request: TranscriptScrollRequest) {
        anchoredThreadId = request.threadId
        if (request.admittedAttemptId != null || anchoredThreadId != request.threadId) {
            anchoredAttemptId = request.admittedAttemptId
        } else if (anchoredAttemptId == null) {
            anchoredAttemptId = null
        }
    }

    suspend fun runPendingScroll(
        threadId: Long?,
        itemCount: Int,
        visibleAdmittedAttemptId: String?,
        scrollToIndex: suspend (Int) -> Unit,
    ) {
        val request = pendingScrollTarget(
            threadId = threadId,
            itemCount = itemCount,
            visibleAdmittedAttemptId = visibleAdmittedAttemptId,
        ) ?: return
        scrollToIndex(request.targetIndex)
        anchoredThreadId = request.threadId
        if (request.admittedAttemptId != null) {
            anchoredAttemptId = request.admittedAttemptId
        }
    }

    fun consumeScrollTarget(
        threadId: Long?,
        itemCount: Int,
        admittedAttemptId: String?,
    ): Int? {
        val req = pendingScrollTarget(threadId, itemCount, admittedAttemptId) ?: return null
        anchoredThreadId = req.threadId
        if (req.admittedAttemptId != null) {
            anchoredAttemptId = req.admittedAttemptId
        }
        return req.targetIndex
    }
}

/**
 * Pure presentation, gating, transcript, scroll-anchor, and modal-invalidation
 * rules for `:feature:assistant` (`specs/assistant.md` §4).
 */
object AssistantUiLogic {

    const val COMPACT_HEIGHT_THRESHOLD_DP = 480

    /**
     * Window container height check (`LocalConfiguration.current.screenHeightDp < 480`),
     * independent of `WindowInsets.ime` so soft-keyboard animations never
     * unmount a focused portrait `WellnessDenseField`.
     */
    fun isCompactWindow(screenHeightDp: Int): Boolean =
        screenHeightDp < COMPACT_HEIGHT_THRESHOLD_DP

    fun hasBlockingActivePoll(state: AssistantState): Boolean =
        state.polledThreadId != null && !state.isStalledPoll

    fun availableProviders(config: AssistantConfigDto?): List<AssistantProviderDto> =
        config?.providers?.filter { it.available }.orEmpty()

    fun isProviderExplicitlyAvailable(config: AssistantConfigDto?, providerId: String?): Boolean =
        providerId != null && config?.providers?.firstOrNull { it.id == providerId }?.available == true

    fun canUseThreadProvider(config: AssistantConfigDto?, threadProviderId: String): Boolean =
        config?.providers?.firstOrNull { it.id == threadProviderId }?.available ?: true

    fun modelsForProvider(config: AssistantConfigDto?, providerId: String?): List<String> =
        config?.providers?.firstOrNull { it.id == providerId }?.models.orEmpty()

    fun resolveModelForProvider(
        config: AssistantConfigDto?,
        providerId: String,
        preferredModel: String? = null,
    ): String? {
        val provider = config?.providers?.firstOrNull { it.id == providerId } ?: return preferredModel
        if (preferredModel != null && preferredModel in provider.models) return preferredModel
        if (provider.defaultModel != null &&
            (provider.models.isEmpty() || provider.defaultModel in provider.models)
        ) {
            return provider.defaultModel
        }
        return provider.models.firstOrNull()
    }

    /**
     * Default target `(provider, model)` for cross-provider sheets: picks the
     * first available provider other than [sourceProviderId], falling back to
     * [sourceProviderId] when only one provider is available on the server.
     */
    fun defaultTargetProviderAndModel(
        config: AssistantConfigDto?,
        sourceProviderId: String?,
    ): Pair<String, String?>? {
        val available = availableProviders(config)
        if (available.isEmpty()) return null
        val chosen = available.firstOrNull { it.id != sourceProviderId }
            ?: available.firstOrNull { it.id == sourceProviderId }
            ?: available.first()
        return chosen.id to resolveModelForProvider(config, chosen.id)
    }

    /**
     * Restores a retained lost-`201` [ReplayTarget.ForkThread] `(provider, model)`
     * when reopening the matching sheet, falling back to [defaultTargetProviderAndModel]
     * otherwise so idempotent `client_request_id` replay works on non-default targets.
     */
    fun resolveInitialForkTarget(
        state: AssistantState,
        sourceThreadId: Long,
        sourceProviderId: String?,
        action: String,
        proposalMessageId: Long? = null,
        expectedAttemptId: String? = null,
    ): Pair<String, String?>? {
        val retained = state.pendingReplays
            .asReversed()
            .mapNotNull { it.target as? ReplayTarget.ForkThread }
            .firstOrNull { candidate ->
                candidate.sourceThreadId == sourceThreadId &&
                    candidate.action == action &&
                    candidate.proposalMessageId == proposalMessageId &&
                    candidate.expectedAttemptId == expectedAttemptId &&
                    isProviderExplicitlyAvailable(state.config, candidate.provider)
            }
        if (retained != null) {
            val providerModels = modelsForProvider(state.config, retained.provider)
            val validModel = if (retained.model == null ||
                providerModels.isEmpty() ||
                retained.model in providerModels
            ) {
                retained.model
            } else {
                resolveModelForProvider(state.config, retained.provider)
            }
            return retained.provider to validModel
        }
        return defaultTargetProviderAndModel(state.config, sourceProviderId)
    }

    private fun pendingReplayKindLabel(info: PendingReplayInfo): String = when (val t = info.target) {
        is ReplayTarget.CreateThread -> "new conversation"
        is ReplayTarget.SendMessage -> if (t.action == AssistantStore.ACTION_APPLY) "apply request" else "reply"
        is ReplayTarget.RetryTurn -> "retry"
        is ReplayTarget.ForkThread -> when (t.action) {
            AssistantStore.ACTION_APPLY -> "apply on ${t.provider.uppercase()}"
            AssistantStore.ACTION_RECOVER -> "recovery on ${t.provider.uppercase()}"
            else -> "continuation on ${t.provider.uppercase()}"
        }
    }

    fun pendingReplaysStripLabel(count: Int): String =
        if (count == 1) "1 UNCONFIRMED REQUEST — REVIEW" else "$count UNCONFIRMED REQUESTS — REVIEW"

    fun pendingReplaysStripDescription(count: Int): String =
        if (count == 1) "1 unconfirmed request — review" else "$count unconfirmed requests — review"

    fun pendingReplaySummary(info: PendingReplayInfo): String {
        val kind = pendingReplayKindLabel(info)
        val cleanSource = info.sourceLabel.trim()
        val scopeSuffix = if (cleanSource.isNotEmpty()) " ($cleanSource)" else ""
        return if (info.isExpired) {
            "Expired $kind$scopeSuffix — check History before discarding."
        } else {
            "Unconfirmed $kind$scopeSuffix — retry with the same request ID or discard."
        }
    }

    fun pendingReplayRetryDescription(info: PendingReplayInfo): String {
        val kind = pendingReplayKindLabel(info)
        val cleanSource = info.sourceLabel.trim()
        return if (cleanSource.isNotEmpty()) {
            "Retry unconfirmed $kind, $cleanSource"
        } else {
            "Retry unconfirmed $kind"
        }
    }

    fun pendingReplayDiscardDescription(info: PendingReplayInfo): String {
        val kind = pendingReplayKindLabel(info)
        val stateWord = if (info.isExpired) "expired" else "unconfirmed"
        val cleanSource = info.sourceLabel.trim()
        return if (cleanSource.isNotEmpty()) {
            "Discard $stateWord $kind, $cleanSource"
        } else {
            "Discard $stateWord $kind"
        }
    }

    fun findRecoveryReplay(
        state: AssistantState,
        threadId: Long,
        expectedAttemptId: String,
    ): PendingReplayInfo? = state.pendingReplays.lastOrNull { info ->
        when (val t = info.target) {
            is ReplayTarget.RetryTurn ->
                t.threadId == threadId && t.expectedAttemptId == expectedAttemptId
            is ReplayTarget.ForkThread ->
                t.sourceThreadId == threadId &&
                    t.action == AssistantStore.ACTION_RECOVER &&
                    t.expectedAttemptId == expectedAttemptId
            else -> false
        }
    }

    fun findProposalReplay(
        state: AssistantState,
        threadId: Long,
        proposalMessageId: Long,
    ): PendingReplayInfo? = state.pendingReplays.lastOrNull { info ->
        when (val t = info.target) {
            is ReplayTarget.SendMessage ->
                t.threadId == threadId &&
                    t.action == AssistantStore.ACTION_APPLY &&
                    t.proposalMessageId == proposalMessageId
            is ReplayTarget.ForkThread ->
                t.sourceThreadId == threadId &&
                    t.action == AssistantStore.ACTION_APPLY &&
                    t.proposalMessageId == proposalMessageId
            else -> false
        }
    }

    fun conflictingReplayForRetry(
        state: AssistantState,
        threadId: Long,
        expectedAttemptId: String,
    ): PendingReplayInfo? {
        val existing = findRecoveryReplay(state, threadId, expectedAttemptId) ?: return null
        val exact = ReplayTarget.RetryTurn(threadId = threadId, expectedAttemptId = expectedAttemptId)
        return existing.takeIf { it.isExpired || it.target != exact }
    }

    fun conflictingReplayForInlineApply(
        state: AssistantState,
        ui: AssistantUiState,
        threadId: Long,
        proposalMessageId: Long,
    ): PendingReplayInfo? {
        val existing = findProposalReplay(state, threadId, proposalMessageId) ?: return null
        val draft = ui.draftForThread(threadId)
        val exact = ReplayTarget.SendMessage(
            threadId = threadId,
            action = AssistantStore.ACTION_APPLY,
            proposalMessageId = proposalMessageId,
            message = draft.text.trim().takeIf { it.isNotEmpty() },
        )
        return existing.takeIf { it.isExpired || it.target != exact || it.draftRevision != draft.revision }
    }

    fun conflictingReplayForModal(
        state: AssistantState,
        ui: AssistantUiState,
        modal: AssistantModal,
    ): PendingReplayInfo? = when (modal) {
        is AssistantModal.RecoverOnProvider -> {
            val existing = findRecoveryReplay(state, modal.threadId, modal.expectedAttemptId)
            val exact = ReplayTarget.ForkThread(
                sourceThreadId = modal.threadId,
                provider = modal.provider,
                model = modal.model,
                action = AssistantStore.ACTION_RECOVER,
                proposalMessageId = null,
                expectedAttemptId = modal.expectedAttemptId,
                message = null,
            )
            existing?.takeIf { it.isExpired || it.target != exact }
        }
        is AssistantModal.ApplyOnProvider -> {
            val existing = findProposalReplay(state, modal.threadId, modal.capturedProposalMessageId)
            val draft = ui.draftForThread(modal.threadId)
            val exact = ReplayTarget.ForkThread(
                sourceThreadId = modal.threadId,
                provider = modal.provider,
                model = modal.model,
                action = AssistantStore.ACTION_APPLY,
                proposalMessageId = modal.capturedProposalMessageId,
                expectedAttemptId = null,
                message = draft.text.trim().takeIf { it.isNotEmpty() },
            )
            existing?.takeIf { it.isExpired || it.target != exact || it.draftRevision != draft.revision }
        }
        is AssistantModal.CompactApply ->
            conflictingReplayForInlineApply(state, ui, modal.threadId, modal.capturedProposalMessageId)
        is AssistantModal.ContinueOnProvider,
        is AssistantModal.CompactReply,
        -> null
    }

    fun starterById(
        starters: List<AssistantStarterDto>,
        starterId: String?,
    ): AssistantStarterDto? =
        starterId?.let { id -> starters.firstOrNull { it.id == id } }

    fun newThreadPlaceholder(starter: AssistantStarterDto?): String = when {
        starter == null -> "Ask about workouts, trends, or plan adjustments…"
        !starter.placeholder.isNullOrBlank() -> starter.placeholder!!
        starter.requiresInput -> "Add details for ${starter.label}…"
        else -> "Optional focus or question for ${starter.label}…"
    }

    /**
     * Shared `NEW_THREAD` launch-control gate (starter rows, composer `SEND`,
     * `StarterSheet` `SEND`; `specs/assistant.md` §4.2): disabled while
     * `submission != null || (polledThreadId != null && !isStalledPoll) ||
     * availableProviders.isEmpty()`, and while loading, disabled, or the selected
     * provider is not explicitly available.
     */
    fun canLaunchNewThread(state: AssistantState): Boolean {
        if (state.isLoading || state.disabledError != null) return false
        if (state.submission != null) return false
        if (hasBlockingActivePoll(state)) return false
        if (availableProviders(state.config).isEmpty()) return false
        return isProviderExplicitlyAvailable(state.config, state.selectedProvider)
    }

    /** Free-form composer `SEND`: launch gate plus a non-blank draft; never a starter. */
    fun canSendNewThread(state: AssistantState, draftText: String): Boolean =
        canLaunchNewThread(state) && draftText.isNotBlank()

    /**
     * `StarterSheet` `SEND`: launch gate plus text when the starter
     * `requiresInput`; optional otherwise. A starter no longer in `starters` never sends.
     */
    fun canSendStarter(
        state: AssistantState,
        starterId: String?,
        draftText: String,
    ): Boolean {
        if (!canLaunchNewThread(state)) return false
        val starter = starterById(state.starters, starterId) ?: return false
        return !starter.requiresInput || draftText.isNotBlank()
    }

    /**
     * Mono meta line of the `StarterSheet`: provider and model selected on
     * `NEW_THREAD` (`CLAUDE · FABLE`), provider only when the model is `null`.
     */
    fun starterSheetMeta(state: AssistantState): String = buildList {
        state.selectedProvider?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it.uppercase()) }
        state.selectedModel?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it.uppercase()) }
    }.joinToString(" · ")

    fun headerEyebrow(state: AssistantState): String = when {
        state.disabledError != null -> "unavailable"
        state.polledThreadId != null -> "running"
        state.view == AssistantView.THREAD -> "conversation"
        state.view == AssistantView.HISTORY ->
            if (state.history.isEmpty()) "no conversations" else "${state.history.size} kept"
        state.config == null -> if (state.isLoading) "loading" else "offline"
        else -> {
            val count = availableProviders(state.config).size
            if (count == 0) "no cli available" else "$count providers"
        }
    }

    fun starterAccessibilityDescription(starter: AssistantStarterDto): String {
        val mode = if (starter.requiresInput) "requires details" else "optional note"
        return if (starter.description.isNotBlank()) {
            "${starter.label}, $mode. ${starter.description}"
        } else {
            "${starter.label}, $mode"
        }
    }

    fun deleteConversationDescription(title: String): String {
        val clean = title.trim()
        return if (clean.isEmpty()) "Delete conversation" else "Delete conversation, $clean"
    }

    fun historySub(count: Int): String? = if (count == 0) null else "$count kept"

    fun startersSub(count: Int): String? = if (count == 0) null else "$count prompts"

    fun transcriptItemKey(item: TranscriptItem): String = item.key

    fun historyRowKey(row: ThreadSummaryDto): Long = row.id

    /**
     * Returns the locally admitted `attemptId` for [threadId], carried across
     * optimistic `201` stubs and subsequent live running/completed rows so
     * [TranscriptScrollTracker] anchors once per local turn admission even if
     * a fast in-place `Retry` skips rendering the optimistic stub (`M4-R2-06`).
     */
    fun admittedAttemptIdForThread(
        state: AssistantState,
        threadId: Long?,
    ): String? {
        if (threadId == null) return null
        return state.activeStub
            ?.takeIf { it.threadId == threadId && it.attemptId.isNotBlank() }
            ?.attemptId
            ?: state.lastAdmittedAttemptByThread[threadId]?.takeIf { it.isNotBlank() }
    }

    fun visibleAdmittedAttemptId(
        state: AssistantState,
        threadId: Long?,
        items: List<TranscriptItem>,
    ): String? {
        val candidate = admittedAttemptIdForThread(state, threadId) ?: return null
        val presentInTranscript = items.any { item ->
            when (item) {
                is TranscriptItem.RunningAssistantTurn -> item.attemptId == candidate
                is TranscriptItem.CompletedAssistantTurn -> item.attemptId == candidate
                is TranscriptItem.TerminatedAssistantTurn -> item.attemptId == candidate
                is TranscriptItem.UserTurn -> item.key == "stub-user-$candidate"
                is TranscriptItem.StaleCachedPendingTurn -> false
            }
        }
        return candidate.takeIf { presentInTranscript }
    }

    private fun runningRowKey(attemptId: String, fallbackMessageId: Long? = null): String =
        if (attemptId.isNotBlank()) "run-$attemptId" else "msg-${fallbackMessageId ?: 0L}"

    fun isThreadActivelyRunning(
        threadId: Long?,
        viewingThread: ThreadDetailDto?,
        polledThreadId: Long?,
        activeStub: ActiveAttemptStub?,
    ): Boolean {
        if (threadId == null) return false
        if (polledThreadId == threadId || activeStub?.threadId == threadId) return true
        return viewingThread?.id == threadId && !TurnStatus.fromWire(viewingThread.status).isTerminal
    }

    /**
     * True iff the currently selected `THREAD` view holds a live (non-stale-cache),
     * terminal snapshot with no local submission, active poll, or optimistic `201`
     * stub on *that* thread (governs non-turn mutations like `dismissProposal`).
     */
    fun isIdleTerminalThread(state: AssistantState): Boolean {
        val vt = state.viewingThread ?: return false
        if (state.selectedThreadId != null && vt.id != state.selectedThreadId) return false
        if (state.viewingIsStaleCache || state.submission != null) return false
        if (state.polledThreadId == vt.id || state.activeStub?.threadId == vt.id) return false
        if (!TurnStatus.fromWire(vt.status).isTerminal) return false
        val last = vt.messages.lastOrNull()
        return last == null || TurnStatus.fromWire(last.status).isTerminal
    }

    /**
     * Shared turn-launch predicate for `THREAD` view (`Send`, `Apply`, `Apply on…`,
     * `Retry`, `Continue on…`): requires [isIdleTerminalThread] AND no healthy
     * active poll on any thread (re-enabling when `isStalledPoll == true`).
     */
    fun canLaunchTurnFromThread(state: AssistantState): Boolean =
        isIdleTerminalThread(state) && !hasBlockingActivePoll(state)

    fun canContinueIdleOnProvider(state: AssistantState): Boolean =
        canLaunchTurnFromThread(state) && availableProviders(state.config).isNotEmpty()

    fun threadHeaderTitle(state: AssistantState): String {
        val targetId = state.selectedThreadId
        val viewingTitle = state.viewingThread
            ?.takeIf { targetId == null || it.id == targetId }
            ?.title
            ?.takeIf { it.isNotBlank() }
        if (viewingTitle != null) return viewingTitle
        val stubText = state.activeStub
            ?.takeIf { targetId != null && it.threadId == targetId }
            ?.displayText
            ?.takeIf { it.isNotBlank() }
        return stubText ?: "Conversation"
    }

    fun threadMetaLine(
        thread: ThreadDetailDto?,
        stubForThread: ActiveAttemptStub? = null,
    ): String {
        val provider = (thread?.provider ?: stubForThread?.provider).orEmpty().trim()
        val model = (thread?.model ?: if (thread == null) stubForThread?.model else null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val parts = buildList {
            if (provider.isNotEmpty()) add(provider.uppercase())
            if (model != null) add(model.uppercase())
            if (thread?.forkedFromId != null) add("FORKED")
        }
        return parts.joinToString(" · ")
    }

    fun userTurnEyebrow(action: String, formattedTime: String): String = buildList {
        add("YOU")
        if (formattedTime.isNotBlank()) add(formattedTime)
        if (action == AssistantStore.ACTION_APPLY) add("APPLY")
    }.joinToString(" · ")

    fun assistantTurnEyebrow(status: String, formattedTime: String): String {
        val label = when (status) {
            "failed" -> "FAILED"
            "cancelled" -> "CANCELLED"
            else -> "ASSISTANT"
        }
        return if (formattedTime.isNotBlank()) "$label · $formattedTime" else label
    }

    fun progressStepLabel(progressStep: String?): String =
        progressStep?.trim()?.takeIf { it.isNotEmpty() } ?: "Running assistant…"

    fun stopDialogCopy(action: String): StopDialogCopy =
        if (action == AssistantStore.ACTION_APPLY) {
            StopDialogCopy(
                title = "Stop applying changes?",
                body = "Stopping while changes are being written may leave your workout plan or plan files partially updated.",
                confirmLabel = "Stop turn",
                dismissLabel = "Keep running",
            )
        } else {
            StopDialogCopy(
                title = "Stop current turn?",
                body = "The assistant will stop generating this response.",
                confirmLabel = "Stop turn",
                dismissLabel = "Keep running",
            )
        }

    /**
     * Builds the ordered transcript items for `ThreadView`, seamlessly bridging:
     * - Brand-new `201` threads before tick-0 `GET /threads/{id}` returns,
     * - In-place `retryTurn` `201` stubs (matching `msg.id == stub.messageId`),
     * - Appended `sendMessage` / `apply` `201` stubs before tick-0 `GET`,
     * - Historical vs latest-row recovery gating (`msg.id == messages.lastOrNull()?.id`),
     * - Offline `viewingIsStaleCache` snapshots.
     */
    fun buildTranscriptItems(state: AssistantState): List<TranscriptItem> {
        val targetId = state.selectedThreadId
        val stub = state.activeStub?.takeIf { targetId != null && it.threadId == targetId }
        val thread = state.viewingThread?.takeIf { targetId == null || it.id == targetId }

        if (thread == null) {
            if (stub == null) return emptyList()
            return buildList {
                if (stub.displayText.isNotBlank()) {
                    add(
                        TranscriptItem.UserTurn(
                            key = "stub-user-${stub.attemptId}",
                            action = stub.action,
                            displayText = stub.displayText,
                            timestampIso = stub.startedAt,
                        ),
                    )
                }
                add(
                    TranscriptItem.RunningAssistantTurn(
                        key = runningRowKey(stub.attemptId, stub.messageId),
                        threadId = stub.threadId,
                        attemptId = stub.attemptId,
                        action = stub.action,
                        startedAt = stub.startedAt,
                        progressStep = null,
                        isStalled = state.isStalledPoll && state.polledThreadId == stub.threadId,
                        canStop = stub.attemptId.isNotBlank(),
                    ),
                )
            }
        }

        val stubMatchesExistingRow = stub != null && thread.messages.any { it.id == stub.messageId }
        val stubAlreadyInMessages = stub != null &&
            thread.messages.any { it.attemptId.isNotBlank() && it.attemptId == stub.attemptId }
        val hasAppendedStubTurn = stub != null && !stubMatchesExistingRow && !stubAlreadyInMessages

        val idleForRecovery = canLaunchTurnFromThread(state) && !hasAppendedStubTurn
        val hasProviders = availableProviders(state.config).isNotEmpty()
        val threadProviderUsable = canUseThreadProvider(state.config, thread.provider)
        val lastMessageId = thread.messages.lastOrNull()?.id

        return buildList {
            for (msg in thread.messages) {
                if (msg.role == "user") {
                    add(
                        TranscriptItem.UserTurn(
                            key = "msg-${msg.id}",
                            action = msg.action,
                            displayText = msg.displayText,
                            timestampIso = msg.createdAt,
                        ),
                    )
                    continue
                }

                if (stub != null && !stubAlreadyInMessages && msg.id == stub.messageId) {
                    add(
                        TranscriptItem.RunningAssistantTurn(
                            key = runningRowKey(stub.attemptId, msg.id),
                            threadId = thread.id,
                            attemptId = stub.attemptId,
                            action = stub.action,
                            startedAt = stub.startedAt,
                            progressStep = null,
                            isStalled = state.isStalledPoll && state.polledThreadId == thread.id,
                            canStop = stub.attemptId.isNotBlank(),
                        ),
                    )
                    continue
                }

                when (TurnStatus.fromWire(msg.status)) {
                    TurnStatus.COMPLETED -> add(
                        TranscriptItem.CompletedAssistantTurn(
                            key = "msg-${msg.id}",
                            messageId = msg.id,
                            action = msg.action,
                            responseMarkdown = msg.responseMarkdown.orEmpty(),
                            timestampIso = msg.completedAt ?: msg.createdAt,
                            attemptId = msg.attemptId,
                        ),
                    )

                    TurnStatus.FAILED, TurnStatus.CANCELLED -> {
                        val isLatestRow = msg.id == lastMessageId
                        val canRecoverRow = idleForRecovery && isLatestRow && msg.attemptId.isNotBlank()
                        val canRetryInPlace = canRecoverRow &&
                            msg.status == "failed" &&
                            threadProviderUsable &&
                            (msg.ordinal < 3 || thread.resumable)
                        val canForkRecover = canRecoverRow && hasProviders
                        val defaultError = if (msg.status == "cancelled") "Turn stopped." else "Turn failed."
                        add(
                            TranscriptItem.TerminatedAssistantTurn(
                                key = "msg-${msg.id}",
                                messageId = msg.id,
                                status = msg.status,
                                action = msg.action,
                                attemptId = msg.attemptId,
                                errorMessage = msg.errorMessage?.takeIf { it.isNotBlank() } ?: defaultError,
                                timestampIso = msg.completedAt ?: msg.createdAt,
                                showRetry = canRetryInPlace,
                                retryLabel = if (msg.action == AssistantStore.ACTION_APPLY) "Retry apply" else "Retry",
                                showContinueOn = canForkRecover,
                            ),
                        )
                    }

                    TurnStatus.PENDING, TurnStatus.RUNNING, TurnStatus.UNKNOWN -> {
                        if (state.viewingIsStaleCache) {
                            add(
                                TranscriptItem.StaleCachedPendingTurn(
                                    key = "msg-${msg.id}",
                                    status = msg.status,
                                    timestampIso = msg.startedAt.ifBlank { msg.createdAt },
                                ),
                            )
                        } else {
                            val effectiveAttemptId = msg.attemptId.ifBlank {
                                state.polledAttemptId?.takeIf { state.polledThreadId == thread.id }.orEmpty()
                            }
                            add(
                                TranscriptItem.RunningAssistantTurn(
                                    key = runningRowKey(effectiveAttemptId, msg.id),
                                    threadId = thread.id,
                                    attemptId = effectiveAttemptId,
                                    action = msg.action,
                                    startedAt = msg.startedAt.ifBlank { msg.createdAt },
                                    progressStep = msg.progressStep,
                                    isStalled = state.isStalledPoll && state.polledThreadId == thread.id,
                                    canStop = effectiveAttemptId.isNotBlank(),
                                ),
                            )
                        }
                    }
                }
            }

            if (hasAppendedStubTurn) {
                if (stub.displayText.isNotBlank()) {
                    add(
                        TranscriptItem.UserTurn(
                            key = "stub-user-${stub.attemptId}",
                            action = stub.action,
                            displayText = stub.displayText,
                            timestampIso = stub.startedAt,
                        ),
                    )
                }
                add(
                    TranscriptItem.RunningAssistantTurn(
                        key = runningRowKey(stub.attemptId, stub.messageId),
                        threadId = thread.id,
                        attemptId = stub.attemptId,
                        action = stub.action,
                        startedAt = stub.startedAt,
                        progressStep = null,
                        isStalled = state.isStalledPoll && state.polledThreadId == thread.id,
                        canStop = stub.attemptId.isNotBlank(),
                    ),
                )
            }
        }
    }

    fun composerMode(state: AssistantState, isCompactWindow: Boolean): ComposerMode {
        if (!isIdleTerminalThread(state)) return ComposerMode.Hidden
        val vt = state.viewingThread ?: return ComposerMode.Hidden
        val sameThreadUsable = vt.resumable && canUseThreadProvider(state.config, vt.provider)
        val hasAnyProvider = availableProviders(state.config).isNotEmpty()
        val canLaunch = !hasBlockingActivePoll(state)

        val proposalId = vt.proposalMessageId
        if (vt.proposalOpen && proposalId != null) {
            return ComposerMode.Proposal(
                threadId = vt.id,
                proposalMessageId = proposalId,
                isCompact = isCompactWindow,
                showSameThreadControls = sameThreadUsable,
                canApplyOnOtherProvider = hasAnyProvider,
                canLaunchTurns = canLaunch,
            )
        }
        return if (sameThreadUsable) {
            ComposerMode.ReplyOnly(
                threadId = vt.id,
                isCompact = isCompactWindow,
                canLaunchTurns = canLaunch,
            )
        } else {
            ComposerMode.Hidden
        }
    }

    fun historyMark(wireStatus: String): AssistantHistoryMark = when (wireStatus) {
        "completed" -> AssistantHistoryMark.COMPLETED
        "failed" -> AssistantHistoryMark.FAILED
        "cancelled" -> AssistantHistoryMark.CANCELLED
        else -> AssistantHistoryMark.ACTIVE
    }

    fun historyMarkDescription(wireStatus: String): String = when (historyMark(wireStatus)) {
        AssistantHistoryMark.COMPLETED -> "Completed"
        AssistantHistoryMark.FAILED -> "Failed"
        AssistantHistoryMark.CANCELLED -> "Cancelled"
        AssistantHistoryMark.ACTIVE -> wireStatus.uppercase()
    }

    fun canDeleteHistoryRow(wireStatus: String): Boolean =
        TurnStatus.fromWire(wireStatus).isTerminal

    /**
     * Unified delete predicate shared across History row rendering, delete
     * confirmation opening, reconciliation, and confirmation dispatch.
     */
    fun canDeleteHistoryThread(state: AssistantState, threadId: Long): Boolean {
        if (state.polledThreadId == threadId || state.activeStub?.threadId == threadId) return false
        val row = state.history.firstOrNull { it.id == threadId } ?: return false
        return canDeleteHistoryRow(row.status)
    }

    /**
     * Reconciles transient UI modals/confirmations against authoritative
     * [AssistantState] so stale proposal sheets, superseded attempt dialogs, or
     * completed stop dialogs auto-close immediately (and an open stop dialog
     * upgrades its warning copy if a live snapshot reveals `action == "apply"`).
     */
    fun reconcileUiState(ui: AssistantUiState, state: AssistantState): AssistantUiState {
        val nextModal = ui.activeModal?.takeIf { isModalValid(it, state) }
        val nextStop = ui.stopConfirmation?.let { reconcileStopConfirmation(it, state) }
        val nextDelete = ui.confirmDeleteThreadId?.takeIf { id ->
            state.view == AssistantView.HISTORY &&
                (state.isLoading || canDeleteHistoryThread(state, id))
        }
        // The StarterSheet closes when its starter leaves `starters`, the view leaves
        // NEW_THREAD, or launch controls disable (§4.2). Closing never touches
        // `starterDrafts`: a kept draft is restored when the starter is reopened.
        val nextStarter = ui.openStarterId?.takeIf { starterId ->
            state.view == AssistantView.NEW_THREAD &&
                canLaunchNewThread(state) &&
                state.starters.any { it.id == starterId }
        }
        val nextPendingSheet = ui.showPendingReplaysSheet &&
            state.pendingReplays.isNotEmpty() &&
            state.submission == null
        if (nextModal == ui.activeModal &&
            nextStop == ui.stopConfirmation &&
            nextDelete == ui.confirmDeleteThreadId &&
            nextStarter == ui.openStarterId &&
            nextPendingSheet == ui.showPendingReplaysSheet
        ) {
            return ui
        }
        return ui.copy(
            activeModal = nextModal,
            stopConfirmation = nextStop,
            confirmDeleteThreadId = nextDelete,
            openStarterId = nextStarter,
            showPendingReplaysSheet = nextPendingSheet,
        )
    }

    private fun isModalValid(modal: AssistantModal, state: AssistantState): Boolean {
        if (state.view != AssistantView.THREAD || !canLaunchTurnFromThread(state)) return false
        val vt = state.viewingThread ?: return false
        if (vt.id != modal.threadId) return false
        return when (modal) {
            is AssistantModal.ContinueOnProvider ->
                isProviderExplicitlyAvailable(state.config, modal.provider)

            is AssistantModal.RecoverOnProvider ->
                isProviderExplicitlyAvailable(state.config, modal.provider) &&
                    vt.messages.lastOrNull()?.let { last ->
                        last.role == "assistant" &&
                            last.attemptId == modal.expectedAttemptId &&
                            (last.status == "failed" || last.status == "cancelled")
                    } == true

            is AssistantModal.ApplyOnProvider ->
                isProviderExplicitlyAvailable(state.config, modal.provider) &&
                    vt.proposalOpen &&
                    vt.proposalMessageId == modal.capturedProposalMessageId

            is AssistantModal.CompactApply ->
                vt.resumable &&
                    canUseThreadProvider(state.config, vt.provider) &&
                    vt.proposalOpen &&
                    vt.proposalMessageId == modal.capturedProposalMessageId

            is AssistantModal.CompactReply ->
                vt.resumable && canUseThreadProvider(state.config, vt.provider)
        }
    }

    private fun reconcileStopConfirmation(
        stop: StopConfirmationState,
        state: AssistantState,
    ): StopConfirmationState? {
        if (stop.attemptId.isBlank()) return null
        val liveTailMatch = if (!state.viewingIsStaleCache && state.viewingThread?.id == stop.threadId) {
            state.viewingThread?.messages?.lastOrNull()?.takeIf { tail ->
                tail.attemptId == stop.attemptId && !TurnStatus.fromWire(tail.status).isTerminal
            }
        } else {
            null
        }
        val stubMatch = state.activeStub?.takeIf { it.attemptId == stop.attemptId }
        val isActive = state.polledAttemptId == stop.attemptId || stubMatch != null || liveTailMatch != null
        if (!isActive) return null

        val authoritativeAction = liveTailMatch?.action ?: stubMatch?.action ?: stop.action
        return if (authoritativeAction == AssistantStore.ACTION_APPLY &&
            stop.action != AssistantStore.ACTION_APPLY
        ) {
            stop.copy(action = AssistantStore.ACTION_APPLY)
        } else {
            stop
        }
    }
}
