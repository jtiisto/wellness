package dev.jtiisto.wellness.feature.assistant.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jtiisto.wellness.core.data.assistant.AssistantState
import dev.jtiisto.wellness.core.data.assistant.ThreadSummaryDto
import dev.jtiisto.wellness.core.ui.theme.INK_BANG
import dev.jtiisto.wellness.core.ui.theme.InkJudgment
import dev.jtiisto.wellness.core.ui.theme.InkJudgmentGlyph
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.core.ui.theme.bottomRule
import dev.jtiisto.wellness.feature.assistant.AssistantFormat
import dev.jtiisto.wellness.feature.assistant.AssistantHistoryMark
import dev.jtiisto.wellness.feature.assistant.AssistantUiLogic
import java.time.ZoneId

@Composable
internal fun HistoryView(
    state: AssistantState,
    zone: ZoneId,
    onViewActiveTurn: () -> Unit,
    onRecheckPoll: () -> Unit,
    onOpenThread: (Long) -> Unit,
    onAskDelete: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val history = state.history
    val hasActiveTurn = state.polledThreadId != null
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
    ) {
        if (hasActiveTurn || state.isStalledPoll) {
            ActiveTurnBanner(
                hasActiveThread = hasActiveTurn,
                isStalled = state.isStalledPoll,
                onViewTurn = onViewActiveTurn,
                onRecheck = onRecheckPoll,
            )
        }

        if (history.isEmpty()) {
            AssistantEmptyLine(text = "No conversations yet")
            return@Column
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = LogbookSpace.group),
        ) {
            items(history, key = AssistantUiLogic::historyRowKey) { row ->
                HistoryThreadRow(
                    row = row,
                    canDelete = AssistantUiLogic.canDeleteHistoryThread(state, row.id),
                    zone = zone,
                    onOpen = { onOpenThread(row.id) },
                    onDelete = { onAskDelete(row.id) },
                )
            }
        }
    }
}

@Composable
private fun HistoryThreadRow(
    row: ThreadSummaryDto,
    canDelete: Boolean,
    zone: ZoneId,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val palette = LogbookTheme.palette
    val mark = AssistantUiLogic.historyMark(row.status)
    val deleteDesc = AssistantUiLogic.deleteConversationDescription(row.title)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .bottomRule(palette.rule),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = LogbookSpace.touchTarget)
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(vertical = ROW_PADDING),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
        ) {
            HistoryStatusMark(
                mark = mark,
                description = AssistantUiLogic.historyMarkDescription(row.status),
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid),
            ) {
                Text(
                    text = row.title,
                    style = LogbookTheme.type.body.copy(fontWeight = FontWeight.Medium),
                    color = palette.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 1.5f),
                ) {
                    Text(
                        text = row.provider.uppercase(),
                        style = LogbookTheme.type.eyebrow,
                        color = palette.inkSoft,
                    )
                    if (row.coachMutated) {
                        Text(
                            text = "[PLAN UPDATED]",
                            style = LogbookTheme.type.eyebrow,
                            color = palette.ink,
                        )
                    }
                    if (mark == AssistantHistoryMark.ACTIVE) {
                        Text(
                            text = row.status.uppercase(),
                            style = LogbookTheme.type.eyebrow,
                            color = palette.inkSoft,
                            modifier = Modifier.clearAndSetSemantics { },
                        )
                    }
                }
                Text(
                    text = AssistantFormat.formatTimestamp(row.updatedAt, zone),
                    style = LogbookTheme.type.meta,
                    color = palette.inkSoft,
                    maxLines = 1,
                )
            }
        }

        if (canDelete) {
            Box(
                modifier = Modifier
                    .size(LogbookSpace.touchTarget)
                    .clickable(role = Role.Button, onClick = onDelete)
                    .clearAndSetSemantics {
                        contentDescription = deleteDesc
                        role = Role.Button
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "✕",
                    style = LogbookTheme.type.data,
                    color = palette.inkSoft,
                )
            }
        } else {
            Box(modifier = Modifier.width(LogbookSpace.touchTarget))
        }
    }
}

@Composable
private fun HistoryStatusMark(mark: AssistantHistoryMark, description: String) {
    val judgment = when (mark) {
        AssistantHistoryMark.COMPLETED -> InkJudgment.SETTLED
        AssistantHistoryMark.FAILED -> InkJudgment.ATTENTION
        AssistantHistoryMark.CANCELLED -> InkJudgment.PARTIAL
        AssistantHistoryMark.ACTIVE -> InkJudgment.PENDING
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics { contentDescription = description },
    ) {
        InkJudgmentGlyph(judgment)
        if (mark == AssistantHistoryMark.FAILED) {
            Text(
                text = INK_BANG,
                style = LogbookTheme.type.data.copy(fontWeight = FontWeight.Medium),
                color = LogbookTheme.palette.ink,
                modifier = Modifier
                    .padding(start = 3.dp)
                    .clearAndSetSemantics { },
            )
        }
    }
}

private val ROW_PADDING = 12.dp
