package dev.jtiisto.wellness.feature.assistant.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jtiisto.wellness.core.data.assistant.AssistantView
import dev.jtiisto.wellness.core.ui.theme.InkNotice
import dev.jtiisto.wellness.core.ui.theme.InkTab
import dev.jtiisto.wellness.core.ui.theme.InkTabRow
import dev.jtiisto.wellness.core.ui.theme.LogbookSection
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.feature.assistant.AssistantUiLogic
import dev.jtiisto.wellness.feature.assistant.AssistantViewModel
import org.koin.androidx.compose.koinViewModel

/**
 * Top-level Assistant tab (`specs/assistant.md` §4).
 *
 * Sub-views (`NEW_THREAD`, `THREAD`, `HISTORY`) live in `AssistantStore` so
 * active turns and polls survive tab switches and back navigation. `AssistantEvents`
 * is collected at the shell (`WellnessApp`).
 */
@Composable
fun AssistantScreen(modifier: Modifier = Modifier) {
    val viewModel: AssistantViewModel = koinViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) { viewModel.initialize() }

    // System Back steps from THREAD or HISTORY back to NEW_THREAD without
    // cancelling an active background turn; on NEW_THREAD it falls through to
    // the shell nav controller.
    BackHandler(enabled = state.view != AssistantView.NEW_THREAD) {
        viewModel.openNewThread()
    }

    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val isCompactWindow = AssistantUiLogic.isCompactWindow(screenHeightDp)

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = SCREEN_PADDING),
        verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
    ) {
        AssistantHeader(
            eyebrow = AssistantUiLogic.headerEyebrow(state),
            view = state.view,
            onNew = viewModel::openNewThread,
            onHistory = viewModel::openHistory,
        )

        if (state.disabledError == null && !state.isLoading && state.submission == null && state.pendingReplays.isNotEmpty()) {
            PendingReplaysSummaryStrip(
                count = state.pendingReplays.size,
                onOpenSheet = viewModel::openPendingReplaysSheet,
            )
        }

        val contentModifier = Modifier.weight(1f)
        when {
            state.disabledError != null -> InkNotice(
                text = state.disabledError!!,
                modifier = contentModifier.padding(top = LogbookSpace.grid * 2),
            )

            state.isLoading -> AssistantEmptyLine(
                text = "Loading…",
                modifier = contentModifier.padding(top = LogbookSpace.grid * 2),
            )

            state.view == AssistantView.THREAD -> {
                val activeThreadId = state.selectedThreadId ?: state.viewingThread?.id
                val threadDraft = activeThreadId?.let { ui.draftForThread(it).text }.orEmpty()
                ThreadView(
                    state = state,
                    zone = viewModel.zone,
                    isCompactWindow = isCompactWindow,
                    draftText = threadDraft,
                    onDraftChange = { text ->
                        activeThreadId?.let { id -> viewModel.onThreadDraftChanged(id, text) }
                    },
                    onOpenContinueOn = viewModel::openContinueOnSheet,
                    onViewActiveTurn = viewModel::openPolledThread,
                    onRecheckPoll = viewModel::recheckActivePoll,
                    onAskStop = viewModel::askStopTurn,
                    onRetryLatest = viewModel::retryLatestTurn,
                    onOpenRecoverOn = viewModel::openRecoverOnSheet,
                    onApplyInline = viewModel::applyProposalInline,
                    onOpenCompactApply = viewModel::openCompactApplyDialog,
                    onOpenApplyOn = viewModel::openApplyOnSheet,
                    onSendReply = viewModel::sendReply,
                    onOpenCompactReply = viewModel::openCompactReplyDialog,
                    onCancelProposal = viewModel::cancelProposal,
                    onCancelSubmissionLocally = viewModel::cancelSubmissionLocally,
                    modifier = contentModifier,
                )
            }

            state.view == AssistantView.HISTORY -> LogbookSection(
                title = "Conversations",
                sub = AssistantUiLogic.historySub(state.history.size),
                modifier = contentModifier,
            ) {
                HistoryView(
                    state = state,
                    zone = viewModel.zone,
                    onViewActiveTurn = viewModel::openPolledThread,
                    onRecheckPoll = viewModel::recheckActivePoll,
                    onOpenThread = viewModel::openThread,
                    onAskDelete = viewModel::askDeleteThread,
                    modifier = Modifier.weight(1f),
                )
            }

            else -> NewThreadView(
                state = state,
                draftText = ui.newThreadDraft.text,
                onSelectProvider = viewModel::selectProvider,
                onSelectModel = viewModel::selectModel,
                onOpenStarter = viewModel::openStarterSheet,
                onDraftChange = viewModel::onNewThreadDraftChanged,
                onSend = viewModel::submitNewThread,
                onCancelSubmissionLocally = viewModel::cancelSubmissionLocally,
                onViewActiveTurn = viewModel::openPolledThread,
                onRecheckPoll = viewModel::recheckActivePoll,
                onRetryLoad = viewModel::retryLoad,
                modifier = contentModifier,
            )
        }
    }

    if (ui.showPendingReplaysSheet && state.pendingReplays.isNotEmpty() && state.submission == null) {
        PendingReplaysSheet(
            replays = state.pendingReplays,
            onRetry = viewModel::retryPendingReplay,
            onDiscard = viewModel::discardPendingReplay,
            onDismiss = viewModel::dismissPendingReplaysSheet,
        )
    }

    val openStarter = AssistantUiLogic.starterById(state.starters, ui.openStarterId)
    if (openStarter != null) {
        val starterDraft = ui.draftForStarter(openStarter.id).text
        StarterSheet(
            starter = openStarter,
            meta = AssistantUiLogic.starterSheetMeta(state),
            draftText = starterDraft,
            canSend = AssistantUiLogic.canSendStarter(state, openStarter.id, starterDraft),
            onDraftChange = { text -> viewModel.onStarterDraftChanged(openStarter.id, text) },
            onSend = { viewModel.submitStarter(openStarter.id) },
            onDismiss = { viewModel.dismissStarterSheet(openStarter.id) },
        )
    }

    val activeModal = ui.activeModal
    if (activeModal != null) {
        val modalDraft = ui.draftForThread(activeModal.threadId).text
        val conflictingReplay = remember(state, ui, activeModal) {
            AssistantUiLogic.conflictingReplayForModal(state, ui, activeModal)
        }
        AssistantModalHost(
            modal = activeModal,
            providers = state.config?.providers.orEmpty(),
            draftText = modalDraft,
            conflictingReplay = conflictingReplay,
            onDraftChange = { text -> viewModel.onThreadDraftChanged(activeModal.threadId, text) },
            onSelectProvider = viewModel::selectModalProvider,
            onSelectModel = viewModel::selectModalModel,
            onRetryReplay = viewModel::retryPendingReplay,
            onDiscardReplay = viewModel::discardPendingReplay,
            onConfirm = { viewModel.confirmModal(activeModal) },
            onDismiss = viewModel::dismissModal,
        )
    }

    val stopConfirmation = ui.stopConfirmation
    if (stopConfirmation != null) {
        StopTurnConfirmDialog(
            copy = AssistantUiLogic.stopDialogCopy(stopConfirmation.action),
            onConfirm = { viewModel.confirmStopTurn(stopConfirmation) },
            onDismiss = viewModel::dismissStopTurn,
        )
    }

    val confirmDeleteThreadId = ui.confirmDeleteThreadId
    if (confirmDeleteThreadId != null) {
        DeleteThreadConfirmDialog(
            onConfirm = { viewModel.confirmDeleteThread(confirmDeleteThreadId) },
            onDismiss = viewModel::dismissDeleteThread,
        )
    }
}

@Composable
private fun AssistantHeader(
    eyebrow: String,
    view: AssistantView,
    onNew: () -> Unit,
    onHistory: () -> Unit,
) {
    val tabs = remember {
        listOf(
            InkTab(TAB_NEW, "New"),
            InkTab(TAB_HISTORY, "History"),
        )
    }
    Column(modifier = Modifier.padding(top = LogbookSpace.grid * 2)) {
        Text(
            text = eyebrow.uppercase(),
            style = LogbookTheme.type.eyebrow,
            color = LogbookTheme.palette.inkSoft,
        )
        Text(
            text = TITLE.uppercase(),
            style = LogbookTheme.type.display,
            color = LogbookTheme.palette.ink,
            modifier = Modifier.padding(top = LogbookSpace.grid, bottom = LogbookSpace.grid * 2),
        )
        val selectedTabId = when (view) {
            AssistantView.HISTORY -> TAB_HISTORY
            AssistantView.NEW_THREAD -> TAB_NEW
            AssistantView.THREAD -> TAB_NONE
        }
        InkTabRow(
            tabs = tabs,
            selectedId = selectedTabId,
            onSelect = { id -> if (id == TAB_HISTORY) onHistory() else onNew() },
        )
    }
}

private const val TITLE = "Assistant"
private const val TAB_NEW = "new"
private const val TAB_HISTORY = "history"
private const val TAB_NONE = ""

private val SCREEN_PADDING = 20.dp
private val SECTION_GAP = 18.dp
