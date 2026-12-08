package dev.jtiisto.wellness.feature.assistant.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.jtiisto.wellness.core.data.assistant.AssistantStarterDto
import dev.jtiisto.wellness.core.data.assistant.AssistantState
import dev.jtiisto.wellness.core.ui.theme.InkButton
import dev.jtiisto.wellness.core.ui.theme.LogbookSection
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.core.ui.theme.WellnessDenseField
import dev.jtiisto.wellness.core.ui.theme.bottomRule
import dev.jtiisto.wellness.feature.assistant.AssistantUiLogic

@Composable
internal fun NewThreadView(
    state: AssistantState,
    draftText: String,
    onSelectProvider: (String) -> Unit,
    onSelectModel: (String?) -> Unit,
    onOpenStarter: (String) -> Unit,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onCancelSubmissionLocally: () -> Unit,
    onViewActiveTurn: () -> Unit,
    onRecheckPoll: () -> Unit,
    onRetryLoad: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LogbookTheme.palette
    val submission = state.submission
    val controlsEnabled = submission == null
    val canLaunch = AssistantUiLogic.canLaunchNewThread(state)
    val canSend = AssistantUiLogic.canSendNewThread(state, draftText)

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        // Inline Submission Strip: fixed directly under the header, outside the
        // scrolling content, so it shows wherever the list is scrolled (§4.2).
        if (submission != null) {
            SubmissionStrip(
                submission = submission,
                onCancelLocally = onCancelSubmissionLocally,
                modifier = Modifier.padding(bottom = LogbookSpace.grid * 2),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = LogbookSpace.group),
            verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
        ) {
            if (state.polledThreadId != null || state.isStalledPoll) {
                ActiveTurnBanner(
                    hasActiveThread = state.polledThreadId != null,
                    isStalled = state.isStalledPoll,
                    onViewTurn = onViewActiveTurn,
                    onRecheck = onRecheckPoll,
                )
            }

            LogbookSection(title = "Provider") {
                ProviderModelSelector(
                    providers = state.config?.providers.orEmpty(),
                    selectedProviderId = state.selectedProvider,
                    selectedModelId = state.selectedModel,
                    enabled = controlsEnabled,
                    onSelectProvider = onSelectProvider,
                    onSelectModel = onSelectModel,
                    configLoaded = state.config != null,
                    onRetryLoad = onRetryLoad,
                )
            }

            if (state.starters.isNotEmpty()) {
                LogbookSection(
                    title = "Starters",
                    sub = AssistantUiLogic.startersSub(state.starters.size),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        for (starter in state.starters) {
                            StarterRow(
                                starter = starter,
                                enabled = canLaunch,
                                onClick = { onOpenStarter(starter.id) },
                            )
                        }
                    }
                }
            }

            LogbookSection(title = "Prompt") {
                WellnessDenseField(
                    value = draftText,
                    onValueChange = onDraftChange,
                    enabled = controlsEnabled,
                    multiLine = true,
                    placeholder = AssistantUiLogic.newThreadPlaceholder(null),
                    modifier = Modifier
                        .fillMaxWidth()
                        .bottomRule(palette.rule)
                        .padding(vertical = LogbookSpace.grid * 2),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    InkButton(
                        label = "Send",
                        onClick = onSend,
                        enabled = canSend,
                    )
                }
            }
        }
    }
}

@Composable
private fun StarterRow(
    starter: AssistantStarterDto,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = LogbookTheme.palette
    val accessibilityLabel = AssistantUiLogic.starterAccessibilityDescription(starter)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = LogbookSpace.touchTarget)
            .bottomRule(palette.rule)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .clearAndSetSemantics {
                contentDescription = accessibilityLabel
                role = Role.Button
                if (!enabled) disabled()
            }
            .padding(
                top = STARTER_ROW_V_PADDING,
                bottom = STARTER_ROW_V_PADDING,
            ),
        verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = starter.label,
                style = LogbookTheme.type.body.copy(fontWeight = FontWeight.Medium),
                color = if (enabled) palette.ink else palette.inkSoft,
                modifier = Modifier
                    .weight(1f)
                    .clearAndSetSemantics { },
            )
            Text(
                text = if (starter.requiresInput) "DETAILS" else "OPTIONAL NOTE",
                style = LogbookTheme.type.eyebrow,
                color = palette.inkSoft,
                modifier = Modifier.clearAndSetSemantics { },
            )
        }
        if (starter.description.isNotBlank()) {
            Text(
                text = starter.description,
                style = LogbookTheme.type.body,
                color = palette.inkSoft,
                modifier = Modifier.clearAndSetSemantics { },
            )
        }
    }
}

private val SECTION_SPACING = 20.dp
private val STARTER_ROW_V_PADDING = 10.dp
