package dev.jtiisto.wellness.core.ui.markdown

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.jtiisto.wellness.core.ui.theme.InkJudgment
import dev.jtiisto.wellness.core.ui.theme.LogbookLight
import dev.jtiisto.wellness.core.ui.theme.LogbookSpace
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Shared CommonMark + GFM tables + status-marker parser and inline text
 * formatter in `:core:ui`.
 */
class MarkdownParserTest {

    private fun render(markdown: String) = parseMarkdown(markdown)

    private fun statusInlines(text: String) = MarkdownParser.statusInlines(text)

    private fun inlinesOf(blocks: List<MarkdownBlock>): List<MarkdownInline> =
        blocks.flatMap { block ->
            when (block) {
                is MarkdownBlock.Heading -> flattenInlines(block.inlines)
                is MarkdownBlock.Paragraph -> flattenInlines(block.inlines)
                is MarkdownBlock.BulletList -> block.items.flatMap(::inlinesOf)
                is MarkdownBlock.OrderedList -> block.items.flatMap(::inlinesOf)
                is MarkdownBlock.Quote -> inlinesOf(block.children)
                is MarkdownBlock.Table ->
                    flattenInlines(block.header.flatten()) +
                        flattenInlines(block.rows.flatten().flatten())
                is MarkdownBlock.CodeBlock -> emptyList()
                MarkdownBlock.Rule -> emptyList()
            }
        }

    private fun flattenInlines(inlines: List<MarkdownInline>): List<MarkdownInline> =
        inlines.flatMap { inline ->
            when (inline) {
                is MarkdownInline.Strong -> listOf(inline) + flattenInlines(inline.children)
                is MarkdownInline.Emphasis -> listOf(inline) + flattenInlines(inline.children)
                is MarkdownInline.Link -> listOf(inline) + flattenInlines(inline.children)
                else -> listOf(inline)
            }
        }

    private fun allText(blocks: List<MarkdownBlock>): String {
        val fromInlines = inlinesOf(blocks).joinToString(" ") { inline ->
            when (inline) {
                is MarkdownInline.Text -> inline.text
                is MarkdownInline.Code -> inline.text
                else -> ""
            }
        }
        val fromCode = blocks.filterIsInstance<MarkdownBlock.CodeBlock>().joinToString(" ") { it.text }
        return "$fromInlines $fromCode"
    }

    // ---- raw HTML vectors (inert unescaped text, zero markup nodes) --------

    @Test
    @DisplayName("vector 1: block-level raw HTML becomes inert text, unescaped, and no markup node exists")
    fun blockLevelRawHtmlIsInert() {
        val blocks = render("<img src=x onerror=\"alert(1)\">\n\ntext")

        val text = allText(blocks)
        assertTrue(text.contains("<img src=x onerror=\"alert(1)\">"), text)
        assertFalse(text.contains("&lt;"))
        assertTrue(text.contains("text"))
        assertTrue(
            inlinesOf(blocks).all { it is MarkdownInline.Text || it is MarkdownInline.Code },
        )
    }

    @Test
    @DisplayName("vector 2: inline raw HTML becomes inert text and the markdown around it survives")
    fun inlineRawHtmlIsInert() {
        val blocks = render("before <b onmouseover=\"alert(1)\">bold</b> after")

        val text = allText(blocks)
        assertTrue(text.contains("<b onmouseover=\"alert(1)\">"), text)
        assertTrue(text.contains("</b>"), text)
        assertTrue(text.contains("before"), text)
        assertTrue(text.contains("after"), text)
        assertFalse(text.contains("&lt;"), text)
    }

    @Test
    @DisplayName("vector 3: svg, script and iframe payloads are text like everything else")
    fun scriptPayloadsAreInert() {
        for (payload in listOf(
            "<svg onload=\"alert(1)\"></svg>",
            "<script>alert(1)</script>",
            "<iframe src=\"javascript:alert(1)\"></iframe>",
        )) {
            val blocks = render(payload)
            val text = allText(blocks)
            assertTrue(text.contains(payload.substringBefore('>')), "$payload -> $text")
            assertTrue(inlinesOf(blocks).all { it is MarkdownInline.Text })
        }
    }

    @Test
    @DisplayName("vector 4: markdown features still render — h1, strong, code and a table")
    fun markdownFeaturesStillRender() {
        val blocks = render("# Title\n\n**bold** and `code`\n\n| a | b |\n|---|---|\n| 1 | 2 |")

        val heading = blocks.filterIsInstance<MarkdownBlock.Heading>().single()
        assertEquals(1, heading.level)
        assertEquals("Title", (heading.inlines.single() as MarkdownInline.Text).text)

        val inlines = inlinesOf(blocks)
        assertTrue(inlines.any { it is MarkdownInline.Strong })
        assertTrue(inlines.any { it is MarkdownInline.Code && it.text == "code" })

        val table = blocks.filterIsInstance<MarkdownBlock.Table>().single()
        assertEquals(2, table.header.size)
        assertEquals(1, table.rows.size)
        assertEquals(2, table.rows.single().size)
    }

    // ---- status markers: wire tokens + legacy cache grammar ----------------

    @Test
    @DisplayName("each token becomes the status node it names, case-insensitively, splitting runs")
    fun tokensAndRunSplitting() {
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.OK)), statusInlines("[ok]"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.WATCH)), statusInlines("[watch]"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.ACT)), statusInlines("[act]"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.OK)), statusInlines("[OK]"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.WATCH)), statusInlines("[Watch]"))
        assertEquals(
            listOf(
                MarkdownInline.Text("Recovery is "),
                MarkdownInline.Status(StatusLevel.OK),
                MarkdownInline.Text(" and load is "),
                MarkdownInline.Status(StatusLevel.ACT),
                MarkdownInline.Text("."),
            ),
            statusInlines("Recovery is [ok] and load is [act]."),
        )
        assertEquals(listOf(MarkdownInline.Text("[flag] and [ok2]")), statusInlines("[flag] and [ok2]"))
    }

    @Test
    @DisplayName("legacy emoji, redundant word pairs, contradiction priority, and word boundaries")
    fun legacyEmojiAndBoundaries() {
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.OK)), statusInlines("✅"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.OK)), statusInlines("🟢"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.WATCH)), statusInlines("🟡"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.WATCH)), statusInlines("⚠️"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.WATCH)), statusInlines("⚠"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.ACT)), statusInlines("🔴"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.ACT)), statusInlines("❌"))

        for (pair in listOf("✅ OK", "OK ✅", "✅ PASS", "✅ green", "GREEN ✅")) {
            assertEquals(listOf(MarkdownInline.Status(StatusLevel.OK)), statusInlines(pair), pair)
        }
        for (pair in listOf("🔴 RED", "RED 🔴", "🔴 FAIL", "FAIL 🔴", "🔴 Red")) {
            assertEquals(listOf(MarkdownInline.Status(StatusLevel.ACT)), statusInlines(pair), pair)
        }
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.WATCH)), statusInlines("🟡 YELLOW"))
        assertEquals(listOf(MarkdownInline.Status(StatusLevel.WATCH)), statusInlines("⚠️ GREEN"))

        assertEquals(
            listOf(MarkdownInline.Status(StatusLevel.OK), MarkdownInline.Text(" OKAY")),
            statusInlines("✅ OKAY"),
        )
        assertEquals(
            listOf(MarkdownInline.Text("REDACTED "), MarkdownInline.Status(StatusLevel.ACT)),
            statusInlines("REDACTED 🔴"),
        )

        val prose = "The session went well, readiness is OK and the numbers held."
        assertEquals(listOf(MarkdownInline.Text(prose)), statusInlines(prose))
        assertEquals(listOf(MarkdownInline.Text("✓ Zone 2 held")), statusInlines("✓ Zone 2 held"))
        assertEquals(listOf(MarkdownInline.Text("🚩 flagged")), statusInlines("🚩 flagged"))
    }

    @Test
    @DisplayName("status tokens survive in tables, emphasis, and prose, never in code spans, and map to Logbook marks")
    fun statusPipelineAndPresentationMappings() {
        val tableBlocks = render("| Metric | Status |\n|---|---|\n| Sleep | [ok] |\n| Load | 🔴 RED |")
        val rows = tableBlocks.filterIsInstance<MarkdownBlock.Table>().single().rows
        assertEquals(MarkdownInline.Status(StatusLevel.OK), rows[0][1].single())
        assertEquals(MarkdownInline.Status(StatusLevel.ACT), rows[1][1].single())

        val emphasisBlocks = render("**[watch]** readiness, and load is [act].")
        val strong = inlinesOf(emphasisBlocks).filterIsInstance<MarkdownInline.Strong>().single()
        assertEquals(MarkdownInline.Status(StatusLevel.WATCH), strong.children.single())
        assertTrue(inlinesOf(emphasisBlocks).contains(MarkdownInline.Status(StatusLevel.ACT)))

        val codeBlocks = render("Write `[ok]` in the cell.")
        assertEquals("[ok]", inlinesOf(codeBlocks).filterIsInstance<MarkdownInline.Code>().single().text)
        assertTrue(inlinesOf(codeBlocks).none { it is MarkdownInline.Status })

        assertEquals("OK", MarkdownParser.statusWord(StatusLevel.OK))
        assertEquals("WATCH", MarkdownParser.statusWord(StatusLevel.WATCH))
        assertEquals("! ACT", MarkdownParser.statusWord(StatusLevel.ACT))
        assertEquals("status-OK", MarkdownParser.statusMarkId(StatusLevel.OK))
        assertEquals(InkJudgment.SETTLED, MarkdownParser.judgmentOf(StatusLevel.OK))
        assertEquals(InkJudgment.PARTIAL, MarkdownParser.judgmentOf(StatusLevel.WATCH))
        assertEquals(InkJudgment.ATTENTION, MarkdownParser.judgmentOf(StatusLevel.ACT))
    }

    // ---- inline & block mapping + pure AnnotatedString formatting ----------

    @Test
    @DisplayName("links, images, nested cell inlines, nested emphasis, breaks, nested lists, quotes, code, rules, fallback")
    fun inlineAndBlockMapping() {
        val linkBlocks = render("See [the source](https://example.invalid/fixture) for detail.")
        val link = inlinesOf(linkBlocks).filterIsInstance<MarkdownInline.Link>().single()
        assertEquals("https://example.invalid/fixture", link.destination)
        assertEquals("the source", (link.children.single() as MarkdownInline.Text).text)

        val imageBlocks = render("![a `code` *chart*](https://example.invalid/fx.png)")
        val imageText = allText(imageBlocks)
        assertTrue(imageText.contains("[image: a code chart]"), imageText)
        assertTrue(imageText.contains("(https://example.invalid/fx.png)"), imageText)

        val cellNested = render("| Metric | Note |\n|---|---|\n| **Zone 2** | `fx-1` |")
        val cellRow = cellNested.filterIsInstance<MarkdownBlock.Table>().single().rows.single()
        val cellStrong = cellRow[0].single() as MarkdownInline.Strong
        assertEquals("Zone 2", (cellStrong.children.single() as MarkdownInline.Text).text)
        assertEquals("fx-1", (cellRow[1].single() as MarkdownInline.Code).text)

        val nestedStrong = render("**bold with *italic* inside**")
        val strong = inlinesOf(nestedStrong).filterIsInstance<MarkdownInline.Strong>().single()
        assertTrue(strong.children.any { it is MarkdownInline.Emphasis })

        val soft = allText(render("first\nsecond"))
        assertTrue(soft.contains("first") && soft.contains("second"))
        val hard = render("first  \nsecond")
        assertTrue((hard.single() as MarkdownBlock.Paragraph).inlines.any { it is MarkdownInline.Text && it.text == "\n" })

        val headingMarkdown = (1..6).joinToString("\n\n") { "${"#".repeat(it)} Level $it" }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), render(headingMarkdown).filterIsInstance<MarkdownBlock.Heading>().map { it.level })

        val listBlocks = render("- one\n  - one a\n- two\n\n3. third\n4. fourth")
        val bullets = listBlocks.filterIsInstance<MarkdownBlock.BulletList>().single()
        assertEquals(2, bullets.items.size)
        val nestedBullet = bullets.items[0].filterIsInstance<MarkdownBlock.BulletList>().single()
        assertEquals("one a", allText(nestedBullet.items.single()).trim())
        val ordered = listBlocks.filterIsInstance<MarkdownBlock.OrderedList>().single()
        assertEquals(3, ordered.start)
        assertEquals(2, ordered.items.size)

        val quote = render("> quoted line\n>\n> second paragraph").filterIsInstance<MarkdownBlock.Quote>().single()
        assertEquals(2, quote.children.size)
        assertTrue(allText(quote.children).contains("quoted line"))

        assertEquals("fixture body", render("```text\nfixture body\n```").filterIsInstance<MarkdownBlock.CodeBlock>().single().text)
        assertEquals("indented body", render("    indented body").filterIsInstance<MarkdownBlock.CodeBlock>().single().text)
        assertTrue(render("above\n\n---\n\nbelow").contains(MarkdownBlock.Rule))

        val refFallback = render("[fixture]: https://example.invalid/ref\n\nbody")
        assertEquals(2, refFallback.size)
        assertEquals(
            "[fixture]: https://example.invalid/ref",
            ((refFallback[0] as MarkdownBlock.Paragraph).inlines.single() as MarkdownInline.Text).text,
        )
        assertTrue(allText(refFallback).contains("body"))
    }

    @Test
    @DisplayName("buildMarkdownAnnotatedString preserves code case in caps headings, keeps link destinations, and inserts status placeholders")
    fun pureAnnotatedStringBuilder() {
        val headingInlines = listOf(
            MarkdownInline.Text("Section "),
            MarkdownInline.Code("camelCaseId"),
            MarkdownInline.Text(" "),
            MarkdownInline.Status(StatusLevel.ACT),
        )
        val capsStyled = buildMarkdownAnnotatedString(
            inlines = headingInlines,
            palette = LogbookLight,
            mono = FontFamily.Monospace,
            caps = true,
        )
        // Prose uppercases in top headings while code span identifiers keep exact case.
        assertEquals("SECTION camelCaseId  ! ACT", capsStyled.text)

        val linkInlines = listOf(
            MarkdownInline.Strong(listOf(MarkdownInline.Text("Ref"))),
            MarkdownInline.Text(": "),
            MarkdownInline.Link(
                children = listOf(MarkdownInline.Emphasis(listOf(MarkdownInline.Text("study")))),
                destination = "https://example.invalid/ref",
            ),
            MarkdownInline.Text(" / "),
            MarkdownInline.Link(
                children = listOf(MarkdownInline.Text("empty")),
                destination = "",
            ),
        )
        val bodyStyled = buildMarkdownAnnotatedString(
            inlines = linkInlines,
            palette = LogbookLight,
            mono = FontFamily.Monospace,
            caps = false,
        )
        assertEquals("Ref: study (https://example.invalid/ref) / empty", bodyStyled.text)
    }

    @Test
    @DisplayName("nullable, blank, CRLF, and heading rank helpers behave identically to AnalysisUiLogic")
    fun degenerateInputsAndHeadingRanking() {
        assertTrue(parseMarkdown(null).isEmpty())
        assertTrue(parseMarkdown("").isEmpty())
        assertTrue(parseMarkdown("   \n\t  ").isEmpty())

        val crlf = render("# Title\r\n\r\nbody text\r\n")
        assertEquals(1, crlf.filterIsInstance<MarkdownBlock.Heading>().size)
        assertTrue(allText(crlf).contains("body text"))

        fun h(level: Int) = MarkdownBlock.Heading(level, listOf(MarkdownInline.Text("Heading")))
        assertEquals(1, MarkdownParser.topHeadingLevel(listOf(h(1), h(2), h(3))))
        assertEquals(2, MarkdownParser.topHeadingLevel(listOf(MarkdownBlock.Paragraph(emptyList()), h(2), h(4))))
        assertEquals(
            2,
            MarkdownParser.topHeadingLevel(
                listOf(
                    MarkdownBlock.Quote(listOf(h(3))),
                    MarkdownBlock.BulletList(listOf(listOf(h(4)))),
                    MarkdownBlock.OrderedList(1, listOf(listOf(h(2)))),
                ),
            ),
        )
        assertEquals(1, MarkdownParser.topHeadingLevel(listOf(MarkdownBlock.Paragraph(emptyList()))))

        assertEquals(0, MarkdownParser.headingRank(level = 2, topLevel = 2))
        assertEquals(1, MarkdownParser.headingRank(level = 3, topLevel = 2))
        assertEquals(2, MarkdownParser.headingRank(level = 4, topLevel = 2))
        assertEquals(3, MarkdownParser.headingRank(level = 5, topLevel = 2))
        assertEquals(3, MarkdownParser.headingRank(level = 6, topLevel = 2))
        assertEquals(0, MarkdownParser.headingRank(level = 1, topLevel = 2))
    }

    private fun heading(level: Int) = MarkdownBlock.Heading(level, listOf(MarkdownInline.Text("Heading")))

    private val paragraph = MarkdownBlock.Paragraph(listOf(MarkdownInline.Text("Fixture prose")))

    @Test
    @DisplayName("blockGap: a top-rank heading opens a group with 18dp above it")
    fun blockGapTopHeading() {
        assertEquals(18.dp, blockGap(paragraph, heading(2), topLevel = 2, inListItem = false))
        assertEquals(LogbookSpace.group, blockGap(paragraph, heading(2), topLevel = 2, inListItem = false))
    }

    @Test
    @DisplayName("blockGap: any other heading gets 12dp above it")
    fun blockGapSubHeading() {
        assertEquals(12.dp, blockGap(paragraph, heading(3), topLevel = 2, inListItem = false))
        assertEquals(12.dp, blockGap(paragraph, heading(6), topLevel = 2, inListItem = false))
    }

    @Test
    @DisplayName("blockGap: blocks inside one list item sit 4dp apart")
    fun blockGapInListItem() {
        assertEquals(4.dp, blockGap(paragraph, paragraph, topLevel = 2, inListItem = true))
    }

    @Test
    @DisplayName("blockGap: a rank 1, 2 or 3 heading binds 4dp to the block it heads")
    fun blockGapAfterSubHeading() {
        assertEquals(4.dp, blockGap(heading(3), paragraph, topLevel = 2, inListItem = false))
        assertEquals(4.dp, blockGap(heading(4), paragraph, topLevel = 2, inListItem = false))
        assertEquals(4.dp, blockGap(heading(5), paragraph, topLevel = 2, inListItem = false))
        assertEquals(4.dp, blockGap(heading(6), paragraph, topLevel = 2, inListItem = false))
    }

    @Test
    @DisplayName("blockGap: everything else is 8dp, a top-rank heading to its paragraph included")
    fun blockGapOtherwise() {
        assertEquals(8.dp, blockGap(paragraph, paragraph, topLevel = 2, inListItem = false))
        assertEquals(8.dp, blockGap(heading(2), paragraph, topLevel = 2, inListItem = false))
        assertEquals(8.dp, blockGap(MarkdownBlock.Rule, MarkdownBlock.CodeBlock("x"), topLevel = 1, inListItem = false))
    }

    @Test
    @DisplayName("blockGap: first match wins, so a heading beats the list-item and sub-heading rules")
    fun blockGapPrecedence() {
        assertEquals(18.dp, blockGap(paragraph, heading(2), topLevel = 2, inListItem = true))
        assertEquals(12.dp, blockGap(paragraph, heading(3), topLevel = 2, inListItem = true))
        assertEquals(12.dp, blockGap(heading(3), heading(4), topLevel = 2, inListItem = false))
        assertEquals(18.dp, blockGap(heading(3), heading(2), topLevel = 2, inListItem = false))
        assertEquals(4.dp, blockGap(heading(2), paragraph, topLevel = 2, inListItem = true))
    }

    @Test
    @DisplayName("lastOrderedMarker: the widest marker is the last one, and an empty list has none")
    fun lastOrderedMarkerIsTheWidest() {
        fun list(start: Int, count: Int) = MarkdownBlock.OrderedList(start, List(count) { listOf(paragraph) })
        assertEquals("11.", lastOrderedMarker(list(start = 1, count = 11)))
        assertEquals("1000.", lastOrderedMarker(list(start = 998, count = 3)))
        assertEquals("1.", lastOrderedMarker(list(start = 1, count = 1)))
        assertEquals("7.", lastOrderedMarker(list(start = 7, count = 1)))
        assertEquals(null, lastOrderedMarker(list(start = 1, count = 0)))
    }

    @Test
    @DisplayName("blockGap: rank is relative to the document's top level")
    fun blockGapRankIsRelative() {
        assertEquals(18.dp, blockGap(paragraph, heading(2), topLevel = 2, inListItem = false))
        assertEquals(12.dp, blockGap(paragraph, heading(2), topLevel = 1, inListItem = false))
        assertEquals(8.dp, blockGap(heading(2), paragraph, topLevel = 2, inListItem = false))
        assertEquals(4.dp, blockGap(heading(2), paragraph, topLevel = 1, inListItem = false))
    }

    @Test
    @DisplayName("the golden report body renders every construct with attack HTML inert")
    fun goldenReportBodyRenders() {
        val raw = requireNotNull(javaClass.getResourceAsStream("/golden/analysis/report-completed.json")) {
            "missing golden fixture golden/analysis/report-completed.json"
        }.use { it.readBytes().decodeToString() }
        val markdown = requireNotNull(GOLDEN_MARKDOWN.find(raw)) {
            "the golden report fixture no longer carries a response_markdown"
        }.groupValues[1].replace("\\n", "\n").replace("\\\"", "\"")

        val blocks = parseMarkdown(markdown)

        assertEquals(listOf(1, 2, 3), blocks.filterIsInstance<MarkdownBlock.Heading>().map { it.level })
        assertEquals(1, blocks.filterIsInstance<MarkdownBlock.Table>().size)
        assertEquals(1, blocks.filterIsInstance<MarkdownBlock.BulletList>().size)
        assertEquals(1, blocks.filterIsInstance<MarkdownBlock.OrderedList>().size)
        assertEquals(1, blocks.filterIsInstance<MarkdownBlock.Quote>().size)
        assertEquals(1, blocks.filterIsInstance<MarkdownBlock.CodeBlock>().size)
        assertTrue(blocks.contains(MarkdownBlock.Rule))

        val inlines = inlinesOf(blocks)
        assertTrue(inlines.any { it is MarkdownInline.Strong })
        assertTrue(inlines.any { it is MarkdownInline.Emphasis })
        assertTrue(inlines.any { it is MarkdownInline.Link })

        val text = allText(blocks)
        assertTrue(text.contains("<img src=x onerror=\"alert(1)\">"))
        assertTrue(text.contains("<b onmouseover=\"alert(1)\">"))
        assertFalse(text.contains("&lt;"))
        assertTrue(text.contains("[image: fixture alt]"), text)
        assertEquals(
            listOf(
                MarkdownInline.Status(StatusLevel.OK),
                MarkdownInline.Status(StatusLevel.ACT),
                MarkdownInline.Status(StatusLevel.OK),
            ),
            inlines.filterIsInstance<MarkdownInline.Status>(),
        )
        assertFalse(text.contains("[ok]"))
        assertFalse(text.contains("[act]"))
        assertFalse(text.contains("🟢"))
        assertFalse(text.contains("OK"))
    }

    private companion object {
        val GOLDEN_MARKDOWN = Regex("\"response_markdown\": \"(.*?)\",\\n", RegexOption.DOT_MATCHES_ALL)
    }
}
