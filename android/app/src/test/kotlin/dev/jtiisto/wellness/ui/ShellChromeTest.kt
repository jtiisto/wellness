package dev.jtiisto.wellness.ui

import dev.jtiisto.wellness.core.ui.theme.LogbookDark
import dev.jtiisto.wellness.core.ui.theme.LogbookLight
import androidx.compose.ui.unit.sp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Shell canvas tokens and compiled default tab ordering.
 */
class ShellChromeTest {

    @Test
    @DisplayName("every destination is drawn on Logbook paper with Logbook ink, in both modes")
    fun chromeIsPaperAndInk() {
        assertEquals(LogbookLight.paper, shellChrome(isDark = false).canvas)
        assertEquals(LogbookLight.ink, shellChrome(isDark = false).content)
        assertEquals(LogbookDark.paper, shellChrome(isDark = true).canvas)
        assertEquals(LogbookDark.ink, shellChrome(isDark = true).content)
    }

    @Test
    @DisplayName("default compiled tabs match server MODULES order followed by Tools")
    fun theDefaultRouteSet() {
        assertEquals(
            listOf("journal", "coach", "analysis", "trends", "assistant", "tools"),
            defaultDestinations.map { it.route },
        )
    }

    @Test
    @DisplayName("the shell opens on Journal by default, and the nav graph starts there too")
    fun startTabIsJournal() {
        assertEquals("journal", startTab.route)
        assertEquals(defaultDestinations.first(), startTab)
    }

    @Test
    @DisplayName("the bar label's autosize floor never exceeds the eyebrow size")
    fun navLabelFloorClampedToMax() {
        assertEquals(5.5.sp, navLabelMinFontSize(5.5.sp, 10.5.sp))
        assertEquals(10.5.sp, navLabelMinFontSize(10.5.sp, 10.5.sp))
        assertEquals(10.5.sp, navLabelMinFontSize(11.2.sp, 10.5.sp))
    }
}
