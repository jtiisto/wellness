package dev.jtiisto.wellness.feature.analysis.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.jtiisto.wellness.core.ui.markdown.MarkdownBody
import dev.jtiisto.wellness.feature.analysis.markdown.ReportBlock

/**
 * Delegates Analysis report rendering to `:core:ui`'s shared [MarkdownBody].
 */
@Composable
fun ReportBody(blocks: List<ReportBlock>, modifier: Modifier = Modifier) {
    MarkdownBody(blocks = blocks, modifier = modifier)
}
