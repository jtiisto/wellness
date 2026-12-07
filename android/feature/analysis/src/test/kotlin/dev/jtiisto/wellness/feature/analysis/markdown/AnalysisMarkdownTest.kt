package dev.jtiisto.wellness.feature.analysis.markdown

import dev.jtiisto.wellness.core.ui.markdown.MarkdownBlock
import dev.jtiisto.wellness.core.ui.markdown.MarkdownInline
import dev.jtiisto.wellness.core.ui.markdown.StatusLevel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Verifies `:feature:analysis`'s [AnalysisMarkdown] delegation onto `:core:ui`'s
 * shared Markdown pipeline (`MarkdownParserTest` carries the full 28-vector suite).
 */
class AnalysisMarkdownTest {

    @Test
    @DisplayName("AnalysisMarkdown delegates render and statusInlines to :core:ui")
    fun delegatesToCoreUiMarkdown() {
        val blocks = AnalysisMarkdown.render("## Section\n\nReadiness is [ok].")
        assertEquals(2, blocks.size)
        assertEquals(2, (blocks[0] as MarkdownBlock.Heading).level)
        assertEquals(
            listOf(
                MarkdownInline.Text("Readiness is "),
                MarkdownInline.Status(StatusLevel.OK),
                MarkdownInline.Text("."),
            ),
            AnalysisMarkdown.statusInlines("Readiness is [ok]."),
        )
    }
}
