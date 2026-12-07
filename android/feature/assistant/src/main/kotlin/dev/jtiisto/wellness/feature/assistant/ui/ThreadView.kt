package dev.jtiisto.wellness.feature.assistant.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jtiisto.wellness.core.data.assistant.AssistantState
import dev.jtiisto.wellness.core.ui.markdown.MarkdownBody
import dev.jtiisto.wellness.core.ui.markdown.parseMarkdown
import dev.jtiisto.wellness.core.ui.theme.InkButton
import dev.jtiisto.wellness.core.ui.theme.InkNotice
import dev.jtiisto.wellness.core.ui.theme.InkOutlineButton
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.core.ui.theme.bottomRule
import dev.jtiisto.wellness.core.ui.theme.topAndBottomRule
import dev.jtiisto.wellness.feature.assistant.AssistantFormat
import dev.jtiisto.wellness.feature.assistant.AssistantUiLogic
import dev.jtiisto.wellness.feature.assistant.ComposerMode
import dev.jtiisto.wellness.feature.assistant.TranscriptItem
import dev.jtiisto.wellness.feature.assistant.TranscriptScrollTracker
import java.time.ZoneId

@Composable
internal fun ThreadView(
    state: AssistantState,
    zone: ZoneId,
    isCompactWindow: Boolean,
    draftText: String,
    onDraftChange: (String) -> Unit,
    onOpenContinueOn: (threadId: Long) -> Unit,
    onViewActiveTurn: () -> Unit,
    onRecheckPoll: () -> Unit,
    onAskStop: (threadId: Long, attemptId: String, action: String) -> Unit,
    onRetryLatest: (threadId: Long, expectedAttemptId: String) -> Unit,
    onOpenRecoverOn: (threadId: Long, expectedAttemptId: String) -> Unit,
    onApplyInline: (threadId: Long, proposalMessageId: Long) -> Unit,
    onOpenCompactApply: (threadId: Long, proposalMessageId: Long) -> Unit,
    onOpenApplyOn: (threadId: Long, proposalMessageId: Long) -> Unit,
    onSendReply: (threadId: Long) -> Unit,
    onOpenCompactReply: (threadId: Long) -> Unit,
    onCancelProposal: (threadId: Long, proposalMessageId: Long) -> Unit,
    onCancelSubmissionLocally: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val transcriptItems = remember(state) { AssistantUiLogic.buildTranscriptItems(state) }
    val composerMode = remember(state, isCompactWindow) {
        AssistantUiLogic.composerMode(state, isCompactWindow)
    }
    val currentThreadId = state.selectedThreadId ?: state.viewingThread?.id
    val currentThread = state.viewingThread?.takeIf { currentThreadId == null || it.id == currentThreadId }
    val stubForCurrentThread = state.activeStub?.takeIf { currentThreadId != null && it.threadId == currentThreadId }

    val hasBackgroundRunningTurn = state.polledThreadId != null && state.polledThreadId != currentThreadId
    val runningRowShowsStalled = transcriptItems.any { it is TranscriptItem.RunningAssistantTurn && it.isStalled }
    val showStalledInBanner = state.isStalledPoll && !runningRowShowsStalled

    val listState = rememberLazyListState()
    val scrollTracker = remember { TranscriptScrollTracker() }
    val visibleAdmittedAttemptId = remember(state, currentThreadId, transcriptItems) {
        AssistantUiLogic.visibleAdmittedAttemptId(state, currentThreadId, transcriptItems)
    }

    LaunchedEffect(currentThreadId, transcriptItems.size, visibleAdmittedAttemptId) {
        scrollTracker.runPendingScroll(
            threadId = currentThreadId,
            itemCount = transcriptItems.size,
            visibleAdmittedAttemptId = visibleAdmittedAttemptId,
            scrollToIndex = listState::scrollToItem,
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        if (hasBackgroundRunningTurn || showStalledInBanner) {
            ActiveTurnBanner(
                hasActiveThread = hasBackgroundRunningTurn,
                isStalled = showStalledInBanner,
                onViewTurn = onViewActiveTurn,
                onRecheck = onRecheckPoll,
                modifier = Modifier.padding(bottom = LogbookSpace.grid * 2),
            )
        }

        ThreadHeaderBar(
            title = AssistantUiLogic.threadHeaderTitle(state),
            metaLine = AssistantUiLogic.threadMetaLine(
                thread = currentThread,
                stubForThread = stubForCurrentThread,
            ),
            canContinueOn = currentThread != null && AssistantUiLogic.canContinueIdleOnProvider(state),
            viewingIsStaleCache = state.viewingIsStaleCache,
            onOpenContinueOn = { currentThread?.id?.let(onOpenContinueOn) },
        )

        if (transcriptItems.isEmpty()) {
            AssistantEmptyLine(
                text = "Loading conversation…",
                modifier = Modifier
                    .weight(1f)
                    .padding(top = LogbookSpace.grid * 3),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(vertical = LogbookSpace.grid * 2),
            ) {
                items(transcriptItems, key = AssistantUiLogic::transcriptItemKey) { item ->
                    when (item) {
                        is TranscriptItem.UserTurn -> UserTurnRow(item = item, zone = zone)
                        is TranscriptItem.CompletedAssistantTurn -> CompletedAssistantRow(item = item, zone = zone)
                        is TranscriptItem.TerminatedAssistantTurn -> TerminatedAssistantRow(
                            item = item,
                            zone = zone,
                            onRetry = { currentThread?.id?.let { tid -> onRetryLatest(tid, item.attemptId) } },
                            onContinueOn = { currentThread?.id?.let { tid -> onOpenRecoverOn(tid, item.attemptId) } },
                        )
                        is TranscriptItem.RunningAssistantTurn -> RunningAssistantRow(
                            item = item,
                            onAskStop = { onAskStop(item.threadId, item.attemptId, item.action) },
                            onRecheck = onRecheckPoll,
                        )
                        is TranscriptItem.StaleCachedPendingTurn -> StaleCachedPendingRow(item = item, zone = zone)
                    }
                }
            }
        }

        val submission = state.submission
        if (submission != null) {
            SubmissionStrip(
                submission = submission,
                onCancelLocally = onCancelSubmissionLocally,
            )
        } else if (composerMode != ComposerMode.Hidden) {
            ProposalComposer(
                mode = composerMode,
                draftText = draftText,
                onDraftChange = onDraftChange,
                onApplyInline = onApplyInline,
                onOpenCompactApply = onOpenCompactApply,
                onOpenApplyOn = onOpenApplyOn,
                onSendReply = onSendReply,
                onOpenCompactReply = onOpenCompactReply,
                onCancelProposal = onCancelProposal,
            )
        }
    }
}

@Composable
private fun ThreadHeaderBar(
    title: String,
    metaLine: String,
    canContinueOn: Boolean,
    viewingIsStaleCache: Boolean,
    onOpenContinueOn: () -> Unit,
) {
    val palette = LogbookTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .bottomRule(palette.ruleStrong)
            .padding(bottom = LogbookSpace.grid * 2),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 1.5f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid),
            ) {
                Text(
                    text = title.uppercase(),
                    style = LogbookTheme.type.section,
                    color = palette.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (metaLine.isNotEmpty()) {
                    Text(
                        text = metaLine,
                        style = LogbookTheme.type.meta,
                        color = palette.inkSoft,
                    )
                }
            }
            InkOutlineButton(
                label = "Continue on…",
                onClick = onOpenContinueOn,
                enabled = canContinueOn,
                quiet = true,
            )
        }
        if (viewingIsStaleCache) {
            InkNotice(text = "Viewing cached copy — offline")
        }
    }
}

@Composable
private fun UserTurnRow(item: TranscriptItem.UserTurn, zone: ZoneId) {
    val palette = LogbookTheme.palette
    val formattedTime = remember(item.timestampIso, zone) {
        AssistantFormat.formatTurnTime(item.timestampIso, zone)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .bottomRule(palette.rule)
            .padding(vertical = TURN_ROW_PADDING),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 1.5f),
    ) {
        Text(
            text = AssistantUiLogic.userTurnEyebrow(item.action, formattedTime),
            style = LogbookTheme.type.eyebrow,
            color = palette.inkSoft,
        )
        if (item.displayText.isNotBlank()) {
            Text(
                text = item.displayText,
                style = LogbookTheme.type.body,
                color = palette.ink,
            )
        }
    }
}

@Composable
private fun CompletedAssistantRow(item: TranscriptItem.CompletedAssistantTurn, zone: ZoneId) {
    val palette = LogbookTheme.palette
    val formattedTime = remember(item.timestampIso, zone) {
        AssistantFormat.formatTurnTime(item.timestampIso, zone)
    }
    val blocks = remember(item.responseMarkdown) { parseMarkdown(item.responseMarkdown) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .bottomRule(palette.rule)
            .padding(vertical = TURN_ROW_PADDING),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = AssistantUiLogic.assistantTurnEyebrow("completed", formattedTime),
                style = LogbookTheme.type.eyebrow,
                color = palette.inkSoft,
            )
            if (item.coachMutated) {
                Text(
                    text = "[PLAN UPDATED]",
                    style = LogbookTheme.type.eyebrow,
                    color = palette.ink,
                )
            }
        }
        MarkdownBody(blocks = blocks)
    }
}

@Composable
private fun TerminatedAssistantRow(
    item: TranscriptItem.TerminatedAssistantTurn,
    zone: ZoneId,
    onRetry: () -> Unit,
    onContinueOn: () -> Unit,
) {
    val palette = LogbookTheme.palette
    val formattedTime = remember(item.timestampIso, zone) {
        AssistantFormat.formatTurnTime(item.timestampIso, zone)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .bottomRule(palette.rule)
            .padding(vertical = TURN_ROW_PADDING),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = AssistantUiLogic.assistantTurnEyebrow(item.status, formattedTime),
                style = LogbookTheme.type.eyebrow,
                color = palette.ink,
            )
            if (item.coachMutated) {
                Text(
                    text = "[PLAN UPDATED]",
                    style = LogbookTheme.type.eyebrow,
                    color = palette.ink,
                )
            }
        }

        if (item.status == "failed") {
            InkNotice(text = item.errorMessage)
        } else {
            Text(
                text = item.errorMessage,
                style = LogbookTheme.type.body,
                color = palette.inkSoft,
            )
        }

        if (item.showRetry || item.showContinueOn) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
            ) {
                if (item.showRetry) {
                    InkButton(
                        label = item.retryLabel,
                        onClick = onRetry,
                    )
                }
                if (item.showContinueOn) {
                    InkOutlineButton(
                        label = "Continue on…",
                        onClick = onContinueOn,
                    )
                }
            }
        }
    }
}

@Composable
private fun RunningAssistantRow(
    item: TranscriptItem.RunningAssistantTurn,
    onAskStop: () -> Unit,
    onRecheck: () -> Unit,
) {
    val palette = LogbookTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .topAndBottomRule(palette.rule)
            .padding(vertical = TURN_ROW_PADDING),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2.5f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            TurnElapsedClock(startedAt = item.startedAt)
            Text(
                text = "ELAPSED",
                style = LogbookTheme.type.eyebrow,
                color = palette.inkSoft,
                modifier = Modifier.padding(start = LogbookSpace.grid * 2.5f, bottom = CLOCK_BASELINE_LIFT),
            )
            Box(modifier = Modifier.weight(1f))
            if (item.canStop) {
                InkOutlineButton(
                    label = "Stop",
                    onClick = onAskStop,
                    quiet = true,
                )
            }
        }

        Text(
            text = AssistantUiLogic.progressStepLabel(item.progressStep),
            style = LogbookTheme.type.meta,
            color = palette.inkSoft,
        )

        if (item.isStalled) {
            InkNotice(text = "Turn status stalled — server has not reported completion yet.")
            Row(horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2)) {
                InkOutlineButton(
                    label = "Recheck",
                    onClick = onRecheck,
                )
            }
        }
    }
}

@Composable
private fun StaleCachedPendingRow(item: TranscriptItem.StaleCachedPendingTurn, zone: ZoneId) {
    val palette = LogbookTheme.palette
    val formattedTime = remember(item.timestampIso, zone) {
        AssistantFormat.formatTurnTime(item.timestampIso, zone)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .bottomRule(palette.rule)
            .padding(vertical = TURN_ROW_PADDING),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 1.5f),
    ) {
        Text(
            text = AssistantUiLogic.assistantTurnEyebrow("running", formattedTime),
            style = LogbookTheme.type.eyebrow,
            color = palette.inkSoft,
        )
        Text(
            text = "Turn was ${item.status.uppercase()} when cached — reconnect for live status.",
            style = LogbookTheme.type.body,
            color = palette.inkSoft,
        )
    }
}

@Composable
private fun TurnElapsedClock(startedAt: String) {
    val initial = remember(startedAt) {
        AssistantFormat.formatElapsed(
            AssistantFormat.elapsedSeconds(startedAt, System.currentTimeMillis()),
        )
    }
    val clockFlow = remember(startedAt) { AssistantFormat.elapsedClockFlow(startedAt) }
    val formatted by clockFlow.collectAsStateWithLifecycle(initialValue = initial)
    Text(
        text = formatted,
        style = LogbookTheme.type.data.copy(
            fontSize = CLOCK_SIZE,
            lineHeight = CLOCK_LINE_HEIGHT,
            fontWeight = FontWeight.Medium,
        ),
        color = LogbookTheme.palette.ink,
    )
}

private val TURN_ROW_PADDING = 14.dp
private val CLOCK_SIZE = 20.sp
private val CLOCK_LINE_HEIGHT = 22.sp
private val CLOCK_BASELINE_LIFT = 2.dp
