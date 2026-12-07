package dev.jtiisto.wellness.core.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** A hairline along the top edge, matching [bottomRule] without layout height. */
fun Modifier.topRule(color: Color, thickness: Dp = LogbookSpace.hairline): Modifier =
    drawBehind {
        val stroke = thickness.toPx()
        drawLine(
            color = color,
            start = Offset(0f, stroke / 2f),
            end = Offset(size.width, stroke / 2f),
            strokeWidth = stroke,
        )
    }

/** A vertical ink rail down the start edge (marginalia / block quotes). */
fun Modifier.verticalStartRule(color: Color, thickness: Dp): Modifier =
    drawBehind {
        drawRect(
            color = color,
            size = Size(thickness.toPx(), size.height),
        )
    }

/** Hairlines on both top and bottom edges (code blocks set on paper without a box). */
fun Modifier.topAndBottomRule(color: Color, thickness: Dp = LogbookSpace.hairline): Modifier =
    drawBehind {
        val stroke = thickness.toPx()
        drawRect(color = color, size = Size(size.width, stroke))
        drawRect(
            color = color,
            topLeft = Offset(0f, size.height - stroke),
            size = Size(size.width, stroke),
        )
    }

/**
 * The 14x3dp bar under the active bottom-bar tab, shared by stock M3
 * `NavigationBarItem` (`<= 5` tabs) and `ScrollableNavigationBar` (`> 5` tabs).
 */
fun Modifier.selectionUnderline(selected: Boolean, color: Color): Modifier =
    drawWithContent {
        drawContent()
        if (!selected) return@drawWithContent
        val width = SELECTION_UNDERLINE_WIDTH.toPx()
        val height = SELECTION_UNDERLINE_HEIGHT.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset((size.width - width) / 2f, size.height - height),
            size = Size(width, height),
            cornerRadius = CornerRadius(height / 2f),
        )
    }

/** Inline status mark glyph drawn inside an `InlineTextContent` placeholder box. */
@Composable
internal fun StatusMarkGlyph(judgment: InkJudgment, palette: LogbookPalette) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
        Canvas(modifier = Modifier.fillMaxHeight().aspectRatio(1f)) {
            drawInkJudgment(judgment, palette)
        }
    }
}

private val SELECTION_UNDERLINE_WIDTH = 14.dp
private val SELECTION_UNDERLINE_HEIGHT = 3.dp
