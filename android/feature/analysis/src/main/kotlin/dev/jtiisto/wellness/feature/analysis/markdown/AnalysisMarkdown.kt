package dev.jtiisto.wellness.feature.analysis.markdown

import dev.jtiisto.wellness.core.ui.markdown.MarkdownParser
import dev.jtiisto.wellness.core.ui.markdown.parseMarkdown

/**
 * Delegates Analysis report Markdown parsing to `:core:ui`'s shared [MarkdownParser].
 */
object AnalysisMarkdown {

    fun render(markdown: String?): List<ReportBlock> = parseMarkdown(markdown)

    fun statusInlines(text: String): List<ReportInline> = MarkdownParser.statusInlines(text)
}
