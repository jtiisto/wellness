package dev.jtiisto.wellness.feature.assistant.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.jtiisto.wellness.core.data.assistant.AssistantProviderDto
import dev.jtiisto.wellness.core.data.assistant.PendingReplayInfo
import dev.jtiisto.wellness.core.data.assistant.SubmissionPhase
import dev.jtiisto.wellness.core.ui.theme.InkButton
import dev.jtiisto.wellness.core.ui.theme.InkNotice
import dev.jtiisto.wellness.core.ui.theme.InkOutlineButton
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.core.ui.theme.bottomRule
import dev.jtiisto.wellness.core.ui.theme.topAndBottomRule
import dev.jtiisto.wellness.feature.assistant.AssistantUiLogic

/**
 * Shared inline submission strip rendered verbatim in both `NewThreadView` and
 * `ThreadView` (`specs/assistant.md` §4.2–4.3):
 * - `SyncingPreTurn`: `"Syncing latest workout data…"` + active local `CANCEL`.
 * - `Posting`: `"Submitting…"` + disabled `CANCEL`.
 */
@Composable
internal fun SubmissionStrip(
    submission: SubmissionPhase,
    onCancelLocally: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LogbookTheme.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .topAndBottomRule(palette.rule)
            .padding(vertical = LogbookSpace.grid * 2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
    ) {
        Text(
            text = submission.label,
            style = LogbookTheme.type.meta,
            color = palette.ink,
            modifier = Modifier.weight(1f),
        )
        InkOutlineButton(
            label = "Cancel",
            onClick = onCancelLocally,
            enabled = submission.canCancelLocally,
            quiet = true,
        )
    }
}

/**
 * Compact single-line summary bar for retained ambiguous submissions (`M4-R3-06`),
 * preventing multiple pending replay slots from crowding out the active transcript
 * or `STOP` action in compact landscape or enlarged font scales.
 */
@Composable
internal fun PendingReplaysSummaryStrip(
    count: Int,
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LogbookTheme.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = LogbookSpace.touchTarget)
            .topAndBottomRule(palette.ruleStrong)
            .clickable(onClick = onOpenSheet)
            .clearAndSetSemantics {
                contentDescription = AssistantUiLogic.pendingReplaysStripDescription(count)
                role = Role.Button
            }
            .padding(vertical = LogbookSpace.grid * 1.5f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = AssistantUiLogic.pendingReplaysStripLabel(count),
            style = LogbookTheme.type.eyebrow,
            color = palette.ink,
        )
        Text(
            text = "→",
            style = LogbookTheme.type.data,
            color = palette.ink,
        )
    }
}

/**
 * Hairline resolution row for an ambiguous lost-`201` submission (`M4-R2-01`, `M4-R2-02`,
 * `M4-R3-01`, `M4-R3-11`): identifies the conversation in prose and accessibility
 * action descriptions, hides `Retry` once the monotonic replay window expires, and
 * keeps `Discard` keyed to `clientRequestId`.
 */
@Composable
internal fun PendingReplayBanner(
    info: PendingReplayInfo,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LogbookTheme.palette
    val retryDesc = AssistantUiLogic.pendingReplayRetryDescription(info)
    val discardDesc = AssistantUiLogic.pendingReplayDiscardDescription(info)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .topAndBottomRule(palette.ruleStrong)
            .padding(vertical = LogbookSpace.grid * 1.5f),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 1.5f),
    ) {
        Text(
            text = AssistantUiLogic.pendingReplaySummary(info),
            style = LogbookTheme.type.meta,
            color = palette.ink,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
        ) {
            if (!info.isExpired) {
                InkButton(
                    label = "Retry",
                    onClick = onRetry,
                    modifier = Modifier.semantics { contentDescription = retryDesc },
                )
            }
            InkOutlineButton(
                label = "Discard",
                onClick = onDiscard,
                quiet = true,
                modifier = Modifier.semantics { contentDescription = discardDesc },
            )
        }
    }
}

/**
 * Hairline banner shown when an active turn is running on another view/thread,
 * plus a `RECHECK` escape hatch when polling hits its stalled ceiling.
 */
@Composable
internal fun ActiveTurnBanner(
    hasActiveThread: Boolean,
    isStalled: Boolean,
    onViewTurn: () -> Unit,
    onRecheck: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LogbookTheme.palette
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid),
    ) {
        if (hasActiveThread) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = LogbookSpace.touchTarget)
                    .topAndBottomRule(palette.ruleStrong)
                    .clickable(onClick = onViewTurn)
                    .clearAndSetSemantics {
                        contentDescription = "Turn running — view conversation"
                        role = Role.Button
                    }
                    .padding(vertical = LogbookSpace.grid * 2),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "TURN RUNNING — VIEW",
                    style = LogbookTheme.type.eyebrow,
                    color = palette.ink,
                )
                Text(
                    text = "→",
                    style = LogbookTheme.type.data,
                    color = palette.ink,
                )
            }
        }
        if (isStalled) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .bottomRule(palette.rule)
                    .padding(vertical = LogbookSpace.grid * 1.5f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
            ) {
                Text(
                    text = "Turn status check stalled",
                    style = LogbookTheme.type.meta,
                    color = palette.inkSoft,
                    modifier = Modifier.weight(1f),
                )
                InkOutlineButton(
                    label = "Recheck",
                    onClick = onRecheck,
                    quiet = true,
                )
            }
        }
    }
}

/**
 * Provider and model selector strip shared between `NEW_THREAD` and the three
 * cross-provider fork sheets (`ContinueOnProvider`, `RecoverOnProvider`,
 * `ApplyOnProvider`).
 */
@Composable
internal fun ProviderModelSelector(
    providers: List<AssistantProviderDto>,
    selectedProviderId: String?,
    selectedModelId: String?,
    enabled: Boolean,
    onSelectProvider: (String) -> Unit,
    onSelectModel: (String?) -> Unit,
    modifier: Modifier = Modifier,
    configLoaded: Boolean = true,
    onRetryLoad: (() -> Unit)? = null,
) {
    val palette = LogbookTheme.palette
    val anyAvailable = providers.any { it.available }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
    ) {
        if (!configLoaded) {
            InkNotice(text = "Server unreachable — connect to load Assistant providers.")
            if (onRetryLoad != null) {
                InkOutlineButton(
                    label = "Retry",
                    onClick = onRetryLoad,
                    enabled = enabled,
                    quiet = true,
                )
            }
            return@Column
        }

        if (!anyAvailable) {
            InkNotice(text = "No AI CLI binary available on server")
            return@Column
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .bottomRule(palette.rule)
                .horizontalScroll(rememberScrollState())
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(SELECTOR_GAP),
        ) {
            for (provider in providers) {
                val isSelected = provider.id == selectedProviderId && provider.available
                val itemModifier = if (provider.available) {
                    Modifier
                        .heightIn(min = LogbookSpace.touchTarget)
                        .selectable(
                            selected = isSelected,
                            enabled = enabled,
                            role = Role.Tab,
                            onClick = { onSelectProvider(provider.id) },
                        )
                        .clearAndSetSemantics {
                            contentDescription = provider.label
                            selected = isSelected
                            role = Role.Tab
                        }
                } else {
                    Modifier
                        .heightIn(min = LogbookSpace.touchTarget)
                        .clearAndSetSemantics {
                            contentDescription = "${provider.label} unavailable"
                        }
                }
                Box(
                    modifier = itemModifier
                        .then(
                            if (isSelected) {
                                Modifier.bottomRule(palette.ink, ACTIVE_UNDERLINE)
                            } else {
                                Modifier
                            },
                        )
                        .padding(horizontal = SELECTOR_H_PADDING),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = provider.label.uppercase(),
                        style = LogbookTheme.type.eyebrow,
                        color = when {
                            !provider.available -> palette.inkFaint
                            isSelected -> palette.ink
                            else -> palette.inkSoft
                        },
                    )
                }
            }
        }

        val activeProvider = providers.firstOrNull { it.id == selectedProviderId && it.available }
        val models = activeProvider?.models.orEmpty()
        if (models.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .bottomRule(palette.rule)
                    .horizontalScroll(rememberScrollState())
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(SELECTOR_GAP),
            ) {
                for (model in models) {
                    val isSelected = model == selectedModelId
                    Box(
                        modifier = Modifier
                            .heightIn(min = LogbookSpace.touchTarget)
                            .selectable(
                                selected = isSelected,
                                enabled = enabled,
                                role = Role.Tab,
                                onClick = { onSelectModel(model) },
                            )
                            .clearAndSetSemantics {
                                contentDescription = model
                                selected = isSelected
                                role = Role.Tab
                            }
                            .then(
                                if (isSelected) {
                                    Modifier.bottomRule(palette.ink, ACTIVE_UNDERLINE)
                                } else {
                                    Modifier
                                },
                            )
                            .padding(horizontal = SELECTOR_H_PADDING),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = model.uppercase(),
                            style = LogbookTheme.type.meta,
                            color = if (isSelected) palette.ink else palette.inkSoft,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun AssistantEmptyLine(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = LogbookTheme.type.body,
        color = LogbookTheme.palette.inkSoft,
        modifier = modifier,
    )
}

private val SELECTOR_GAP = 16.dp
private val SELECTOR_H_PADDING = 4.dp
private val ACTIVE_UNDERLINE = 2.dp
