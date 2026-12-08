package dev.jtiisto.wellness.feature.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.jtiisto.wellness.core.data.assistant.AssistantProviderDto
import dev.jtiisto.wellness.core.data.assistant.AssistantStarterDto
import dev.jtiisto.wellness.core.data.assistant.PendingReplayInfo
import dev.jtiisto.wellness.core.ui.theme.InkButton
import dev.jtiisto.wellness.core.ui.theme.InkOutlineButton
import dev.jtiisto.wellness.core.ui.theme.LogbookShapes
import dev.jtiisto.wellness.core.ui.theme.LogbookSheetHandle
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.core.ui.theme.WellnessDenseField
import dev.jtiisto.wellness.core.ui.theme.bottomRule
import dev.jtiisto.wellness.feature.assistant.AssistantModal
import dev.jtiisto.wellness.feature.assistant.AssistantUiLogic
import dev.jtiisto.wellness.feature.assistant.StopDialogCopy

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssistantModalHost(
    modal: AssistantModal,
    providers: List<AssistantProviderDto>,
    draftText: String,
    conflictingReplay: PendingReplayInfo? = null,
    onDraftChange: (String) -> Unit,
    onSelectProvider: (String) -> Unit,
    onSelectModel: (String?) -> Unit,
    onRetryReplay: (String) -> Unit = {},
    onDiscardReplay: (String) -> Unit = {},
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LogbookTheme.palette
    when (modal) {
        is AssistantModal.ContinueOnProvider -> ModalBottomSheet(
            onDismissRequest = onDismiss,
            containerColor = palette.paper,
            contentColor = palette.ink,
            shape = LogbookShapes.square,
            dragHandle = { LogbookSheetHandle() },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = SHEET_PADDING, end = SHEET_PADDING, bottom = SHEET_BOTTOM),
                verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
            ) {
                Text(
                    text = "CONTINUE ON PROVIDER",
                    style = LogbookTheme.type.section,
                    color = palette.ink,
                )
                Text(
                    text = "Forks this conversation's transcript onto the selected CLI session with your next message.",
                    style = LogbookTheme.type.body,
                    color = palette.inkSoft,
                )
                ProviderModelSelector(
                    providers = providers,
                    selectedProviderId = modal.provider,
                    selectedModelId = modal.model,
                    enabled = true,
                    onSelectProvider = onSelectProvider,
                    onSelectModel = onSelectModel,
                )
                WellnessDenseField(
                    value = draftText,
                    onValueChange = onDraftChange,
                    multiLine = true,
                    placeholder = "Next message for the forked conversation…",
                    modifier = Modifier
                        .fillMaxWidth()
                        .bottomRule(palette.rule)
                        .padding(vertical = LogbookSpace.grid * 1.5f),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
                ) {
                    InkOutlineButton(
                        label = "Back",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    InkButton(
                        label = "Continue",
                        onClick = onConfirm,
                        enabled = draftText.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        is AssistantModal.RecoverOnProvider -> ModalBottomSheet(
            onDismissRequest = onDismiss,
            containerColor = palette.paper,
            contentColor = palette.ink,
            shape = LogbookShapes.square,
            dragHandle = { LogbookSheetHandle() },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = SHEET_PADDING, end = SHEET_PADDING, bottom = SHEET_BOTTOM),
                verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
            ) {
                Text(
                    text = "RECOVER ON PROVIDER",
                    style = LogbookTheme.type.section,
                    color = palette.ink,
                )
                Text(
                    text = "Re-runs the latest failed or stopped turn in a fresh forked conversation on the selected provider.",
                    style = LogbookTheme.type.body,
                    color = palette.inkSoft,
                )
                ProviderModelSelector(
                    providers = providers,
                    selectedProviderId = modal.provider,
                    selectedModelId = modal.model,
                    enabled = true,
                    onSelectProvider = onSelectProvider,
                    onSelectModel = onSelectModel,
                )
                if (conflictingReplay != null) {
                    PendingReplayBanner(
                        info = conflictingReplay,
                        onRetry = {
                            onDismiss()
                            onRetryReplay(conflictingReplay.clientRequestId)
                        },
                        onDiscard = { onDiscardReplay(conflictingReplay.clientRequestId) },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
                ) {
                    InkOutlineButton(
                        label = "Back",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    InkButton(
                        label = "Continue",
                        onClick = onConfirm,
                        enabled = conflictingReplay == null,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        is AssistantModal.ApplyOnProvider -> ModalBottomSheet(
            onDismissRequest = onDismiss,
            containerColor = palette.paper,
            contentColor = palette.ink,
            shape = LogbookShapes.square,
            dragHandle = { LogbookSheetHandle() },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = SHEET_PADDING, end = SHEET_PADDING, bottom = SHEET_BOTTOM),
                verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
            ) {
                Text(
                    text = "APPLY ON PROVIDER",
                    style = LogbookTheme.type.section,
                    color = palette.ink,
                )
                Text(
                    text = "Applies the open proposal in a forked conversation using the selected CLI provider.",
                    style = LogbookTheme.type.body,
                    color = palette.inkSoft,
                )
                ProviderModelSelector(
                    providers = providers,
                    selectedProviderId = modal.provider,
                    selectedModelId = modal.model,
                    enabled = true,
                    onSelectProvider = onSelectProvider,
                    onSelectModel = onSelectModel,
                )
                WellnessDenseField(
                    value = draftText,
                    onValueChange = onDraftChange,
                    multiLine = true,
                    placeholder = "Optional adjustment note…",
                    modifier = Modifier
                        .fillMaxWidth()
                        .bottomRule(palette.rule)
                        .padding(vertical = LogbookSpace.grid * 1.5f),
                )
                if (conflictingReplay != null) {
                    PendingReplayBanner(
                        info = conflictingReplay,
                        onRetry = {
                            onDismiss()
                            onRetryReplay(conflictingReplay.clientRequestId)
                        },
                        onDiscard = { onDiscardReplay(conflictingReplay.clientRequestId) },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
                ) {
                    InkOutlineButton(
                        label = "Back",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    InkButton(
                        label = "Apply",
                        onClick = onConfirm,
                        enabled = conflictingReplay == null,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        is AssistantModal.CompactApply -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Apply proposed changes") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 1.5f)) {
                    WellnessDenseField(
                        value = draftText,
                        onValueChange = onDraftChange,
                        multiLine = true,
                        placeholder = "Optional adjustment note…",
                        modifier = Modifier
                            .fillMaxWidth()
                            .bottomRule(palette.rule)
                            .padding(vertical = LogbookSpace.grid),
                    )
                    if (conflictingReplay != null) {
                        PendingReplayBanner(
                            info = conflictingReplay,
                            onRetry = {
                                onDismiss()
                                onRetryReplay(conflictingReplay.clientRequestId)
                            },
                            onDiscard = { onDiscardReplay(conflictingReplay.clientRequestId) },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirm,
                    enabled = conflictingReplay == null,
                ) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("Back") }
            },
        )

        is AssistantModal.CompactReply -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Reply to assistant") },
            text = {
                WellnessDenseField(
                    value = draftText,
                    onValueChange = onDraftChange,
                    multiLine = true,
                    placeholder = "Reply to assistant…",
                    modifier = Modifier
                        .fillMaxWidth()
                        .bottomRule(palette.rule)
                        .padding(vertical = LogbookSpace.grid),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirm,
                    enabled = draftText.isNotBlank(),
                ) { Text("Send") }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("Back") }
            },
        )
    }
}

/**
 * `StarterSheet` (`specs/assistant.md` §4.2): one starter's prompt, its own draft,
 * and `BACK` / `SEND`. Same chrome as `ContinueThreadSheet`; send gating lives in
 * `AssistantUiLogic.canSendStarter`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StarterSheet(
    starter: AssistantStarterDto,
    meta: String,
    draftText: String,
    canSend: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LogbookTheme.palette
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = palette.paper,
        contentColor = palette.ink,
        shape = LogbookShapes.square,
        dragHandle = { LogbookSheetHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = SHEET_PADDING, end = SHEET_PADDING, bottom = SHEET_BOTTOM),
            verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
        ) {
            Text(
                text = starter.label.uppercase(),
                style = LogbookTheme.type.section,
                color = palette.ink,
            )
            if (starter.description.isNotBlank()) {
                Text(
                    text = starter.description,
                    style = LogbookTheme.type.body,
                    color = palette.inkSoft,
                )
            }
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = LogbookTheme.type.meta,
                    color = palette.inkSoft,
                )
            }
            WellnessDenseField(
                value = draftText,
                onValueChange = onDraftChange,
                multiLine = true,
                placeholder = AssistantUiLogic.newThreadPlaceholder(starter),
                modifier = Modifier
                    .fillMaxWidth()
                    .bottomRule(palette.rule)
                    .padding(vertical = LogbookSpace.grid * 1.5f),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
            ) {
                InkOutlineButton(
                    label = "Back",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                InkButton(
                    label = "Send",
                    onClick = onSend,
                    enabled = canSend,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
internal fun StopTurnConfirmDialog(
    copy: StopDialogCopy,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(copy.title) },
        text = { Text(copy.body) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(copy.confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(copy.dismissLabel) }
        },
    )
}

@Composable
internal fun DeleteThreadConfirmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete this conversation?") },
        text = {
            Text("The conversation and its transcript are removed from the server. This cannot be undone.")
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Delete") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PendingReplaysSheet(
    replays: List<PendingReplayInfo>,
    onRetry: (String) -> Unit,
    onDiscard: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LogbookTheme.palette
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = palette.paper,
        contentColor = palette.ink,
        shape = LogbookShapes.square,
        dragHandle = { LogbookSheetHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = PENDING_SHEET_MAX_HEIGHT)
                .verticalScroll(rememberScrollState())
                .padding(start = SHEET_PADDING, end = SHEET_PADDING, bottom = SHEET_BOTTOM),
            verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid * 2),
        ) {
            Text(
                text = "UNCONFIRMED REQUESTS",
                style = LogbookTheme.type.section,
                color = palette.ink,
            )
            for (info in replays) {
                PendingReplayBanner(
                    info = info,
                    onRetry = { onRetry(info.clientRequestId) },
                    onDiscard = { onDiscard(info.clientRequestId) },
                )
            }
            InkOutlineButton(
                label = "Close",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private val SHEET_PADDING = 20.dp
private val SHEET_BOTTOM = 28.dp
private val PENDING_SHEET_MAX_HEIGHT = 360.dp
