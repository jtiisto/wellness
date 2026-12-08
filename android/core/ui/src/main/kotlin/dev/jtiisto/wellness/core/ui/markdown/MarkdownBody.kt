package dev.jtiisto.wellness.core.ui.markdown

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.jtiisto.wellness.core.ui.theme.LogbookPalette
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.core.ui.theme.StatusMarkGlyph
import dev.jtiisto.wellness.core.ui.theme.bottomRule
import dev.jtiisto.wellness.core.ui.theme.topAndBottomRule
import dev.jtiisto.wellness.core.ui.theme.verticalStartRule

/**
 * Parsed Markdown blocks drawn in Logbook's paper-and-ink grammar.
 *
 * Shared by Analysis reports and Assistant turns: no HTML path, no `WebView`,
 * top heading ranked to a Logbook section head, quotes set as marginalia, code
 * blocks between hairlines, GFM tables set like the Coach set table, and
 * `[ok]`/`[watch]`/`[act]` drawn as `InkJudgment` marks beside mono words.
 */
@Composable
fun MarkdownBody(blocks: List<MarkdownBlock>, modifier: Modifier = Modifier) {
    val topLevel = remember(blocks) { MarkdownParser.topHeadingLevel(blocks) }
    Blocks(
        blocks = blocks,
        topLevel = topLevel,
        marginalia = false,
        inListItem = false,
        modifier = modifier,
    )
}

/**
 * A run of sibling blocks. The spacer between two of them is [blockGap]'s
 * (a thematic break adds its own padding); nothing is drawn above the first.
 */
@Composable
private fun Blocks(
    blocks: List<MarkdownBlock>,
    topLevel: Int,
    marginalia: Boolean,
    inListItem: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        blocks.forEachIndexed { index, block ->
            if (index > 0) {
                Spacer(Modifier.height(blockGap(blocks[index - 1], block, topLevel, inListItem)))
            }
            Block(block, topLevel, marginalia)
        }
    }
}

@Composable
private fun Block(block: MarkdownBlock, topLevel: Int, marginalia: Boolean) {
    val palette = LogbookTheme.palette
    val type = LogbookTheme.type
    when (block) {
        is MarkdownBlock.Heading -> Heading(block, topLevel)

        is MarkdownBlock.Paragraph -> Text(
            text = inlineText(block.inlines),
            style = if (marginalia) type.body.copy(fontStyle = FontStyle.Italic) else type.body,
            color = if (marginalia) palette.inkSoft else palette.ink,
            inlineContent = statusMarks(),
        )

        is MarkdownBlock.BulletList -> Column(
            verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid),
        ) {
            block.items.forEach { item ->
                ListRow(marker = EN_DASH, mono = false, gutter = BULLET_GUTTER) {
                    Blocks(item, topLevel, marginalia, inListItem = true)
                }
            }
        }

        is MarkdownBlock.OrderedList -> lastOrderedMarker(block)?.let { lastMarker ->
            val gutter = orderedGutter(lastMarker)
            Column(verticalArrangement = Arrangement.spacedBy(LogbookSpace.grid)) {
                block.items.forEachIndexed { index, item ->
                    ListRow(marker = "${block.start + index}.", mono = true, gutter = gutter) {
                        Blocks(item, topLevel, marginalia, inListItem = true)
                    }
                }
            }
        }

        is MarkdownBlock.Quote -> Row(
            modifier = Modifier
                .fillMaxWidth()
                .verticalStartRule(palette.ruleStrong, MARGINALIA_RAIL)
                .padding(start = MARGINALIA_INSET, top = 2.dp, bottom = 2.dp),
        ) {
            Blocks(block.children, topLevel, marginalia = true, inListItem = false)
        }

        is MarkdownBlock.CodeBlock -> Column(
            modifier = Modifier
                .fillMaxWidth()
                .topAndBottomRule(palette.rule)
                .padding(vertical = CODE_BLOCK_PADDING),
        ) {
            Text(
                text = block.text,
                style = type.data,
                color = palette.inkSoft,
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
            )
        }

        is MarkdownBlock.Table -> MarkdownTable(block)

        MarkdownBlock.Rule -> HorizontalDivider(
            modifier = Modifier.padding(vertical = LogbookSpace.grid * 2),
            thickness = LogbookSpace.hairline,
            color = palette.ruleStrong,
        )
    }
}

@Composable
private fun Heading(heading: MarkdownBlock.Heading, topLevel: Int) {
    val palette = LogbookTheme.palette
    val type = LogbookTheme.type
    when (MarkdownParser.headingRank(heading.level, topLevel)) {
        0 -> Text(
            text = inlineText(heading.inlines, caps = true),
            style = type.section.copy(fontSize = TOP_HEADING_SIZE, lineHeight = TOP_HEADING_LEADING),
            color = palette.ink,
            inlineContent = statusMarks(),
            modifier = Modifier
                .fillMaxWidth()
                .bottomRule(palette.ruleStrong)
                .padding(bottom = LogbookSpace.grid),
        )

        1 -> Text(
            text = inlineText(heading.inlines),
            style = type.name,
            color = palette.ink,
            inlineContent = statusMarks(),
        )

        2 -> Text(
            text = inlineText(heading.inlines),
            style = type.body.copy(fontWeight = FontWeight.SemiBold),
            color = palette.ink,
            inlineContent = statusMarks(),
        )

        else -> Text(
            text = inlineText(heading.inlines, caps = true),
            style = type.eyebrow,
            color = palette.inkSoft,
            inlineContent = statusMarks(),
        )
    }
}

/**
 * One gutter per ordered list: the measured width of its widest marker (the
 * last; the digits are mono) in the marker's own style, plus 8dp. Measured, not
 * a fixed `sp`, because non-linear font scaling and long numbers both outgrow
 * any fixed width.
 */
@Composable
private fun orderedGutter(lastMarker: String): Dp {
    val style = LogbookTheme.type.data
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    return remember(lastMarker, style, density) {
        val width = measurer.measure(
            text = lastMarker,
            style = style,
            maxLines = 1,
            softWrap = false,
            density = density,
        ).size.width
        with(density) { width.toDp() } + LogbookSpace.grid * 2
    }
}

/** `inline` so Kover's `@Composable` filter sees through the capturing content lambda. */
@Composable
private inline fun ListRow(
    marker: String,
    mono: Boolean,
    gutter: Dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = marker,
            style = if (mono) LogbookTheme.type.data else LogbookTheme.type.body,
            color = LogbookTheme.palette.inkSoft,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(gutter),
        )
        Column(content = content)
    }
}

@Composable
private fun MarkdownTable(table: MarkdownBlock.Table) {
    val palette = LogbookTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
    ) {
        if (table.header.isNotEmpty()) {
            Row(modifier = Modifier.bottomRule(palette.ruleStrong)) {
                table.header.forEachIndexed { index, cell ->
                    Cell(
                        inlines = cell,
                        index = index,
                        style = LogbookTheme.type.tableHeader,
                        color = palette.inkSoft,
                        caps = true,
                    )
                }
            }
        }
        table.rows.forEach { row ->
            Row(modifier = Modifier.bottomRule(palette.rule)) {
                row.forEachIndexed { index, cell ->
                    Cell(
                        inlines = cell,
                        index = index,
                        style = if (index == 0) LogbookTheme.type.body else LogbookTheme.type.data,
                        color = palette.ink,
                        caps = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun Cell(
    inlines: List<MarkdownInline>,
    index: Int,
    style: TextStyle,
    color: Color,
    caps: Boolean,
) {
    val first = index == 0
    Text(
        text = inlineText(inlines, caps = caps),
        style = style.copy(textAlign = if (first) TextAlign.Start else TextAlign.End),
        color = color,
        inlineContent = statusMarks(),
        modifier = Modifier
            .width(if (first) NAME_CELL_WIDTH else DATA_CELL_WIDTH)
            .padding(end = LogbookSpace.grid * 2, top = CELL_PADDING, bottom = CELL_PADDING),
    )
}

@Composable
private fun inlineText(inlines: List<MarkdownInline>, caps: Boolean = false): AnnotatedString =
    buildMarkdownAnnotatedString(
        inlines = inlines,
        palette = LogbookTheme.palette,
        mono = LogbookTheme.type.data.fontFamily,
        caps = caps,
    )

internal fun buildMarkdownAnnotatedString(
    inlines: List<MarkdownInline>,
    palette: LogbookPalette,
    mono: FontFamily?,
    caps: Boolean = false,
): AnnotatedString = buildAnnotatedString {
    appendInlines(inlines, palette, mono, caps)
}

/**
 * The spacer between two sibling blocks (logbook-design-system.md, "Report
 * renderer"; a thematic break adds its own padding on top). First match
 * wins: a top-rank heading opens a group, any other heading a sub-section;
 * blocks inside one list item sit tight; a sub-heading binds to what it heads.
 */
internal fun blockGap(
    prev: MarkdownBlock,
    next: MarkdownBlock,
    topLevel: Int,
    inListItem: Boolean,
): Dp = when {
    next is MarkdownBlock.Heading && MarkdownParser.headingRank(next.level, topLevel) == 0 ->
        LogbookSpace.group
    next is MarkdownBlock.Heading -> SUB_SECTION_GAP
    inListItem -> LogbookSpace.grid
    prev is MarkdownBlock.Heading && MarkdownParser.headingRank(prev.level, topLevel) >= 1 ->
        LogbookSpace.grid
    else -> LogbookSpace.grid * 2
}

/** The last, and so widest, marker of an ordered list; `null` for a list with no items. */
internal fun lastOrderedMarker(list: MarkdownBlock.OrderedList): String? =
    if (list.items.isEmpty()) null else "${list.start + list.items.size - 1}."

private fun AnnotatedString.Builder.appendInlines(
    inlines: List<MarkdownInline>,
    palette: LogbookPalette,
    mono: FontFamily?,
    caps: Boolean,
) {
    inlines.forEach { inline ->
        when (inline) {
            is MarkdownInline.Text -> append(if (caps) inline.text.uppercase() else inline.text)
            is MarkdownInline.Status -> {
                appendInlineContent(MarkdownParser.statusMarkId(inline.status), STATUS_MARK_ALT)
                withStyle(
                    SpanStyle(
                        fontFamily = mono,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = STATUS_TRACKING,
                    ),
                ) {
                    append(MarkdownParser.statusWord(inline.status))
                }
            }

            is MarkdownInline.Code -> withStyle(
                SpanStyle(fontFamily = mono, textDecoration = TextDecoration.Underline),
            ) { append(inline.text) }

            is MarkdownInline.Strong -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                appendInlines(inline.children, palette, mono, caps)
            }

            is MarkdownInline.Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendInlines(inline.children, palette, mono, caps)
            }

            is MarkdownInline.Link -> {
                appendInlines(inline.children, palette, mono, caps)
                if (inline.destination.isNotBlank()) {
                    withStyle(SpanStyle(color = palette.inkSoft, fontFamily = mono)) {
                        append(" (${inline.destination})")
                    }
                }
            }
        }
    }
}

@Composable
private fun statusMarks(): Map<String, InlineTextContent> {
    val palette = LogbookTheme.palette
    return StatusLevel.entries.associate { status ->
        MarkdownParser.statusMarkId(status) to InlineTextContent(
            Placeholder(STATUS_MARK_BOX, STATUS_MARK_SIZE, PlaceholderVerticalAlign.TextCenter),
        ) { _ ->
            StatusMarkGlyph(judgment = MarkdownParser.judgmentOf(status), palette = palette)
        }
    }
}

private const val EN_DASH = "–"
private const val STATUS_MARK_ALT = " "
private val STATUS_MARK_SIZE = 10.sp
private val STATUS_MARK_BOX = 14.sp
private val STATUS_TRACKING = 0.5.sp

private val TOP_HEADING_SIZE = 15.sp
private val TOP_HEADING_LEADING = 18.sp

private val SUB_SECTION_GAP = 12.dp
private val BULLET_GUTTER = 16.dp
private val MARGINALIA_RAIL = 2.dp
private val MARGINALIA_INSET = 12.dp
private val CODE_BLOCK_PADDING = 9.dp
private val CELL_PADDING = 7.dp
private val NAME_CELL_WIDTH = 150.dp
private val DATA_CELL_WIDTH = 92.dp
