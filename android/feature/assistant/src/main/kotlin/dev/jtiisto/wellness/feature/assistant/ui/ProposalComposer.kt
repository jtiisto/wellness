package dev.jtiisto.wellness.feature.assistant.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.jtiisto.wellness.core.ui.theme.InkButton
import dev.jtiisto.wellness.core.ui.theme.InkOutlineButton
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.core.ui.theme.WellnessDenseField
import dev.jtiisto.wellness.core.ui.theme.bottomRule
import dev.jtiisto.wellness.core.ui.theme.topRule
import dev.jtiisto.wellness.feature.assistant.ComposerMode

/**
 * Adaptive Proposal & Reply composer (`specs/assistant.md` §4.1 & §4.3).
 *
 * Uses `LocalConfiguration.current.screenHeightDp < 480` (IME-independent window
 * height) so focusing the inline `WellnessDenseField` in portrait never swaps
 * into compact mode while the soft keyboard animates open. Every proposal
 * callback carries the exact rendered `(threadId, proposalMessageId)`.
 */
@Composable
internal fun ProposalComposer(
    mode: ComposerMode,
    draftText: String,
    onDraftChange: (String) -> Unit,
    onApplyInline: (threadId: Long, proposalMessageId: Long) -> Unit,
    onOpenCompactApply: (threadId: Long, proposalMessageId: Long) -> Unit,
    onOpenApplyOn: (threadId: Long, proposalMessageId: Long) -> Unit,
    onSendReply: (threadId: Long) -> Unit,
    onOpenCompactReply: (threadId: Long) -> Unit,
    onCancelProposal: (threadId: Long, proposalMessageId: Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LogbookTheme.palette
    when (mode) {
        ComposerMode.Hidden -> Unit

        is ComposerMode.Proposal -> Column(
            modifier = modifier
                .fillMaxWidth()
                .topRule(palette.ruleStrong)
                .padding(top = LogbookSpace.grid * 2, bottom = LogbookSpace.grid * 2),
            verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
        ) {
            Text(
                text = "PROPOSED CHANGES",
                style = LogbookTheme.type.eyebrow,
                color = palette.ink,
            )

            if (!mode.isCompact && mode.showSameThreadControls) {
                WellnessDenseField(
                    value = draftText,
                    onValueChange = onDraftChange,
                    enabled = mode.canLaunchTurns,
                    multiLine = true,
                    placeholder = "Optional note for Apply, or type a reply…",
                    modifier = Modifier
                        .fillMaxWidth()
                        .bottomRule(palette.rule)
                        .padding(vertical = LogbookSpace.grid * 1.5f),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
            ) {
                if (!mode.isCompact) {
                    if (mode.showSameThreadControls) {
                        InkButton(
                            label = "Apply",
                            onClick = { onApplyInline(mode.threadId, mode.proposalMessageId) },
                            enabled = mode.canLaunchTurns,
                        )
                    }
                    InkOutlineButton(
                        label = "Apply on…",
                        onClick = { onOpenApplyOn(mode.threadId, mode.proposalMessageId) },
                        enabled = mode.canApplyOnOtherProvider && mode.canLaunchTurns,
                    )
                    if (mode.showSameThreadControls) {
                        InkOutlineButton(
                            label = "Send",
                            onClick = { onSendReply(mode.threadId) },
                            enabled = mode.canLaunchTurns && draftText.isNotBlank(),
                        )
                    }
                    InkOutlineButton(
                        label = "Cancel",
                        onClick = { onCancelProposal(mode.threadId, mode.proposalMessageId) },
                        quiet = true,
                    )
                } else {
                    if (mode.showSameThreadControls) {
                        InkButton(
                            label = "Apply…",
                            onClick = { onOpenCompactApply(mode.threadId, mode.proposalMessageId) },
                            enabled = mode.canLaunchTurns,
                        )
                    }
                    InkOutlineButton(
                        label = "Apply on…",
                        onClick = { onOpenApplyOn(mode.threadId, mode.proposalMessageId) },
                        enabled = mode.canApplyOnOtherProvider && mode.canLaunchTurns,
                    )
                    if (mode.showSameThreadControls) {
                        InkOutlineButton(
                            label = "Reply…",
                            onClick = { onOpenCompactReply(mode.threadId) },
                            enabled = mode.canLaunchTurns,
                        )
                    }
                    InkOutlineButton(
                        label = "Cancel",
                        onClick = { onCancelProposal(mode.threadId, mode.proposalMessageId) },
                        quiet = true,
                    )
                }
            }
        }

        is ComposerMode.ReplyOnly -> Column(
            modifier = modifier
                .fillMaxWidth()
                .topRule(palette.rule)
                .padding(top = LogbookSpace.grid * 2, bottom = LogbookSpace.grid * 2),
            verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
        ) {
            if (!mode.isCompact) {
                WellnessDenseField(
                    value = draftText,
                    onValueChange = onDraftChange,
                    enabled = mode.canLaunchTurns,
                    multiLine = true,
                    placeholder = "Reply to assistant…",
                    modifier = Modifier
                        .fillMaxWidth()
                        .bottomRule(palette.rule)
                        .padding(vertical = LogbookSpace.grid * 1.5f),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    InkButton(
                        label = "Send",
                        onClick = { onSendReply(mode.threadId) },
                        enabled = mode.canLaunchTurns && draftText.isNotBlank(),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    InkOutlineButton(
                        label = "Reply…",
                        onClick = { onOpenCompactReply(mode.threadId) },
                        enabled = mode.canLaunchTurns,
                    )
                }
            }
        }
    }
}
