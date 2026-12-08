package dev.jtiisto.wellness.core.ui.markdown

import dev.jtiisto.wellness.core.ui.theme.InkJudgment
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/**
 * Parse CommonMark + GFM tables + status markers into Compose [MarkdownBlock]s.
 *
 * Returns `emptyList()` on `null` or blank input. **No HTML is produced at any
 * point** — raw HTML blocks and inline tags pass through as unescaped inert
 * [MarkdownInline.Text] nodes, and unknown AST nodes fall back to their
 * source-span text so nothing silently disappears.
 */
fun parseMarkdown(source: String?): List<MarkdownBlock> = MarkdownParser.parse(source)

object MarkdownParser {

    private val parser: Parser = Parser.builder()
        .extensions(listOf(TablesExtension.create()))
        .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
        .build()

    fun parse(source: String?): List<MarkdownBlock> {
        if (source.isNullOrBlank()) return emptyList()
        val normalized = source.replace("\r\n", "\n")
        val document = parser.parse(normalized)
        return Mapper(SourceText(normalized)).blocks(document)
    }

    /**
     * Split a text run into prose and `[ok]`/`[watch]`/`[act]` (plus legacy
     * emoji+word) [MarkdownInline.Status] nodes. Code spans never enter here.
     */
    fun statusInlines(text: String): List<MarkdownInline> {
        val markers = MARKER.findAll(text).toList()
        if (markers.isEmpty()) return listOf(MarkdownInline.Text(text))
        val inlines = mutableListOf<MarkdownInline>()
        var cursor = 0
        for (marker in markers) {
            if (marker.range.first > cursor) {
                inlines += MarkdownInline.Text(text.substring(cursor, marker.range.first))
            }
            inlines += MarkdownInline.Status(statusOf(marker))
            cursor = marker.range.last + 1
        }
        if (cursor < text.length) inlines += MarkdownInline.Text(text.substring(cursor))
        return inlines
    }

    /**
     * The shallowest heading level in [blocks] (including nested quotes/lists),
     * or `1` when the document has no headings.
     */
    fun topHeadingLevel(blocks: List<MarkdownBlock>): Int =
        headingLevels(blocks).minOrNull() ?: 1

    /**
     * Relative rank below [topLevel]: `0` renders display caps over a rule,
     * `1` the name face, `2` body semibold, `3` and deeper ink-soft eyebrow
     * caps. The ramp bottoms out at `3`.
     */
    fun headingRank(level: Int, topLevel: Int): Int =
        (level - topLevel).coerceIn(0, DEEPEST_HEADING_RANK)

    internal fun statusWord(status: StatusLevel): String = when (status) {
        StatusLevel.OK -> "OK"
        StatusLevel.WATCH -> "WATCH"
        StatusLevel.ACT -> "! ACT"
    }

    internal fun statusMarkId(status: StatusLevel): String = "status-${status.name}"

    internal fun judgmentOf(status: StatusLevel): InkJudgment = when (status) {
        StatusLevel.OK -> InkJudgment.SETTLED
        StatusLevel.WATCH -> InkJudgment.PARTIAL
        StatusLevel.ACT -> InkJudgment.ATTENTION
    }

    private fun headingLevels(blocks: List<MarkdownBlock>): List<Int> = blocks.flatMap { block ->
        when (block) {
            is MarkdownBlock.Heading -> listOf(block.level)
            is MarkdownBlock.Quote -> headingLevels(block.children)
            is MarkdownBlock.BulletList -> block.items.flatMap(::headingLevels)
            is MarkdownBlock.OrderedList -> block.items.flatMap(::headingLevels)
            else -> emptyList()
        }
    }

    private fun statusOf(marker: MatchResult): StatusLevel {
        val token = marker.groupValues[1]
        if (token.isNotEmpty()) {
            return when (token.lowercase()) {
                "ok" -> StatusLevel.OK
                "watch" -> StatusLevel.WATCH
                else -> StatusLevel.ACT
            }
        }
        return when (marker.groupValues[2]) {
            "✅", "🟢" -> StatusLevel.OK
            "🟡", "⚠" -> StatusLevel.WATCH
            else -> StatusLevel.ACT
        }
    }

    private const val DEEPEST_HEADING_RANK = 3
    private const val WORD = "(?:OK|RED|YELLOW|GREEN|PASS|FAIL)"
    private const val DOT = "(?:🟢|🟡|🔴|✅|❌|⚠)"
    private const val VARIATION_SELECTOR = "\\uFE0F"

    private val MARKER = Regex(
        "\\[(ok|watch|act)]" +
            "|(?:\\b$WORD\\s+)?($DOT)$VARIATION_SELECTOR?(?:\\s+$WORD\\b)?",
        RegexOption.IGNORE_CASE,
    )
}

private class SourceText(source: String) {
    private val lines = source.split("\n")

    fun of(node: Node): String = node.sourceSpans.joinToString("\n") { span ->
        val line = lines.getOrNull(span.lineIndex).orEmpty()
        val start = span.columnIndex.coerceIn(0, line.length)
        val end = (start + span.length).coerceIn(start, line.length)
        line.substring(start, end)
    }
}

private class Mapper(private val source: SourceText) {

    fun blocks(parent: Node): List<MarkdownBlock> = parent.children().mapNotNull(::block)

    private fun block(node: Node): MarkdownBlock? = when (node) {
        is Heading -> MarkdownBlock.Heading(node.level.coerceIn(1, MAX_HEADING), inlines(node))
        is Paragraph -> MarkdownBlock.Paragraph(inlines(node))
        is BulletList -> MarkdownBlock.BulletList(items(node))
        is OrderedList -> MarkdownBlock.OrderedList(node.markerStartNumber ?: 1, items(node))
        is BlockQuote -> MarkdownBlock.Quote(blocks(node))
        is FencedCodeBlock -> MarkdownBlock.CodeBlock(node.literal.trimEnd('\n'))
        is IndentedCodeBlock -> MarkdownBlock.CodeBlock(node.literal.trimEnd('\n'))
        is ThematicBreak -> MarkdownBlock.Rule
        is TableBlock -> table(node)
        is HtmlBlock -> MarkdownBlock.Paragraph(
            listOf(MarkdownInline.Text(node.literal.trimEnd('\n'))),
        )
        else -> fallbackBlock(node)
    }

    private fun fallbackBlock(node: Node): MarkdownBlock? =
        source.of(node).takeIf { it.isNotBlank() }
            ?.let { MarkdownBlock.Paragraph(listOf(MarkdownInline.Text(it))) }

    private fun items(list: Node): List<List<MarkdownBlock>> =
        list.children().filterIsInstance<ListItem>().map(::blocks)

    private fun table(node: TableBlock): MarkdownBlock.Table {
        val header = mutableListOf<List<MarkdownInline>>()
        val rows = mutableListOf<List<List<MarkdownInline>>>()
        for (section in node.children()) {
            when (section) {
                is TableHead -> section.children().filterIsInstance<TableRow>()
                    .forEach { row -> header += cells(row) }
                is TableBody -> section.children().filterIsInstance<TableRow>()
                    .forEach { row -> rows += cells(row) }
                else -> Unit
            }
        }
        return MarkdownBlock.Table(header, rows)
    }

    private fun cells(row: TableRow): List<List<MarkdownInline>> =
        row.children().filterIsInstance<TableCell>().map(::inlines)

    fun inlines(parent: Node): List<MarkdownInline> = parent.children().flatMap(::inline)

    private fun inline(node: Node): List<MarkdownInline> = when (node) {
        is Text -> MarkdownParser.statusInlines(node.literal)
        is Code -> listOf(MarkdownInline.Code(node.literal))
        is StrongEmphasis -> listOf(MarkdownInline.Strong(inlines(node)))
        is Emphasis -> listOf(MarkdownInline.Emphasis(inlines(node)))
        is Link -> listOf(MarkdownInline.Link(inlines(node), node.destination.orEmpty()))
        is Image -> listOf(
            MarkdownInline.Text("[image: ${plainText(node)}] (${node.destination.orEmpty()})"),
        )
        is SoftLineBreak -> listOf(MarkdownInline.Text(" "))
        is HardLineBreak -> listOf(MarkdownInline.Text("\n"))
        is HtmlInline -> listOf(MarkdownInline.Text(node.literal))
        else -> listOfNotNull(
            source.of(node).takeIf { it.isNotBlank() }?.let(MarkdownInline::Text),
        )
    }

    private fun plainText(node: Node): String = buildString {
        for (child in node.children()) {
            when (child) {
                is Text -> append(child.literal)
                is Code -> append(child.literal)
                else -> append(plainText(child))
            }
        }
    }

    private companion object {
        const val MAX_HEADING = 6
    }
}

private fun Node.children(): List<Node> {
    val result = mutableListOf<Node>()
    var child = firstChild
    while (child != null) {
        result += child
        child = child.next
    }
    return result
}
