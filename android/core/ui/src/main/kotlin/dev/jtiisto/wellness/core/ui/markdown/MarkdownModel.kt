package dev.jtiisto.wellness.core.ui.markdown

/**
 * The wire's three status markers (`[ok]`, `[watch]`, `[act]`).
 *
 * Deliberately a closed vocabulary of *judgments*, not of colours or glyphs:
 * the server serves the token, the renderer decides what it looks like. A
 * token outside this set is not a status — it stays the literal text it was
 * written as, which is a degradation a reader can still read.
 */
enum class StatusLevel { OK, WATCH, ACT }

/**
 * A run of text inside a Markdown block.
 *
 * There is deliberately **no HTML node**. Report and assistant bodies are
 * model-produced and could carry `<img onerror=…>`; nothing in Compose can
 * interpret markup, so raw HTML arrives as [Text] carrying its own source
 * lexeme — visible, inert, and *unescaped*.
 */
sealed interface MarkdownInline {
    data class Text(val text: String) : MarkdownInline
    data class Code(val text: String) : MarkdownInline
    data class Strong(val children: List<MarkdownInline>) : MarkdownInline
    data class Emphasis(val children: List<MarkdownInline>) : MarkdownInline

    /**
     * A status marker, as judgment rather than as characters.
     *
     * Drawn in Logbook's notation as an ink mark and a mono word (see
     * `docs/ARCHITECTURE.md`, "Status marker vocabulary").
     */
    data class Status(val status: StatusLevel) : MarkdownInline

    /**
     * A link, with its destination kept.
     *
     * Rendered as `label (destination)` rather than as a tap target so source
     * citations remain legible without launching external URLs.
     */
    data class Link(val children: List<MarkdownInline>, val destination: String) : MarkdownInline
}

/** A block-level element of rendered Markdown. */
sealed interface MarkdownBlock {
    /** Levels 1–6 all render. */
    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock

    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock

    /** Items are block lists, so a list can contain a list. */
    data class BulletList(val items: List<List<MarkdownBlock>>) : MarkdownBlock

    data class OrderedList(val start: Int, val items: List<List<MarkdownBlock>>) : MarkdownBlock

    data class Quote(val children: List<MarkdownBlock>) : MarkdownBlock

    data class CodeBlock(val text: String) : MarkdownBlock

    /** GFM tables. Cells are inline lists — bold, code, and status tokens inside them survive. */
    data class Table(
        val header: List<List<MarkdownInline>>,
        val rows: List<List<List<MarkdownInline>>>,
    ) : MarkdownBlock

    data object Rule : MarkdownBlock
}
