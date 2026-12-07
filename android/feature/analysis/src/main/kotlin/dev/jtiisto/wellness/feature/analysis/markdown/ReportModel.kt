package dev.jtiisto.wellness.feature.analysis.markdown

import dev.jtiisto.wellness.core.ui.markdown.MarkdownBlock
import dev.jtiisto.wellness.core.ui.markdown.MarkdownInline
import dev.jtiisto.wellness.core.ui.markdown.StatusLevel

/**
 * Delegated aliases onto `:core:ui`'s shared Markdown AST (`dev.jtiisto.wellness.core.ui.markdown`).
 */
typealias StatusMarker = StatusLevel
typealias ReportInline = MarkdownInline
typealias ReportBlock = MarkdownBlock
