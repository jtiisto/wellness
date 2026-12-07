package dev.jtiisto.wellness.ui

import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph
import androidx.navigation.NavOptionsBuilder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class ShellNavigationLogicTest {

    data class Entry(val route: String, val stateId: Int)

    /**
     * Faithful state machine mirroring AndroidX `NavControllerImpl` 2.9.8:
     * - `popBackStack(route, inclusive = true, ...)` MAY pop down to index 0.
     * - `saveBackStackInternal`: refuses to overwrite an existing key when
     *   `backStackMap.containsKey(id)` (including a legacy `null` value stored
     *   by an empty non-inclusive `popUpTo(anchor) { saveState = true }`!).
     * - `restoreBackStackInternal`: if `backStackMap.containsKey(route)` holds
     *   `null`, removes the key and consumes the `restoreState = true` navigate
     *   **without pushing any destination**!
     * - `clearBackStack(route)`: calls `restoreBackStackInternal(route)` and,
     *   only when non-empty entries were restored, calls `popBackStack(route, inclusive = true, saveState = false)`.
     */
    private class FakeNavHandle(
        initialStart: String = "journal",
        initialRoutes: List<String> = listOf("journal"),
        initialSavedRoutes: List<String> = emptyList(),
        override val hasGraph: Boolean = true,
    ) : ShellNavHandle {
        private var nextStateId = 1
        override var normalizedOnce: Boolean = false
        val liveStack = initialRoutes.mapTo(mutableListOf()) { Entry(it, nextStateId++) }
        val backStackStates = linkedMapOf<String, List<Entry>>()
        val backStackMap = linkedMapOf<String, String?>()

        init {
            for (r in initialSavedRoutes) {
                val entry = Entry(r, nextStateId++)
                backStackStates[r] = listOf(entry)
                backStackMap[r] = r
            }
        }

        override var startDestinationRoute: String? = initialStart
            private set

        override val currentRoute: String?
            get() = liveStack.lastOrNull()?.route

        override val previousRoute: String?
            get() = liveStack.getOrNull(liveStack.size - 2)?.route

        val liveRoutes: List<String>
            get() = liveStack.map { it.route }

        fun stateIdOfLive(route: String): Int? = liveStack.lastOrNull { it.route == route }?.stateId

        fun stateIdOfSaved(route: String): Int? =
            backStackMap[route]?.let { key -> backStackStates[key]?.firstOrNull { it.route == route }?.stateId }

        override fun setStartDestination(route: String) {
            startDestinationRoute = route
        }

        override fun hasLiveEntry(route: String): Boolean = liveStack.any { it.route == route }

        override fun popBackStack(route: String, inclusive: Boolean, saveState: Boolean): Boolean {
            val idx = liveStack.indexOfLast { it.route == route }
            if (idx < 0) return false
            val removeFrom = if (inclusive) idx else idx + 1
            if (removeFrom >= liveStack.size) {
                // Empty non-inclusive save in AndroidX 2.9.8 writes key -> null if absent.
                if (saveState && !inclusive && !backStackMap.containsKey(route)) {
                    backStackMap[route] = null
                }
                return false
            }
            val removed = liveStack.subList(removeFrom, liveStack.size).toList()
            liveStack.subList(removeFrom, liveStack.size).clear()
            if (saveState && removed.isNotEmpty()) {
                val firstSaved = removed.first().route
                val anchorKey = if (inclusive) firstSaved else route
                if (!backStackMap.containsKey(anchorKey)) {
                    backStackStates[firstSaved] = removed
                    backStackMap[firstSaved] = firstSaved
                    if (!inclusive) {
                        backStackMap[route] = firstSaved
                    }
                }
            }
            return true
        }

        override fun clearBackStack(route: String) {
            if (!backStackMap.containsKey(route)) return
            val stateKey = backStackMap.remove(route) ?: return
            val saved = backStackStates.remove(stateKey) ?: return
            backStackMap.entries.removeIf { it.value == stateKey }
            liveStack.addAll(saved)
            popBackStack(route, inclusive = true, saveState = false)
        }

        override fun navigateResettingGraph(route: String, restoreState: Boolean) {
            liveStack.clear()
            navigateInternal(route, restoreState)
        }

        override fun navigateSingleTab(route: String, restoreState: Boolean) {
            if (liveStack.lastOrNull()?.route == route) return
            navigateInternal(route, restoreState)
        }

        private fun navigateInternal(route: String, restoreState: Boolean) {
            if (restoreState && backStackMap.containsKey(route)) {
                val stateKey = backStackMap.remove(route)
                if (stateKey != null) {
                    val restored = backStackStates.remove(stateKey)
                    backStackMap.entries.removeIf { it.value == stateKey }
                    if (restored != null) {
                        liveStack.addAll(restored)
                    }
                }
                // Matches AndroidX 2.9.8: consuming a null key returns without pushing!
                return
            }
            liveStack += Entry(route, nextStateId++)
        }

        fun systemBack(): Boolean {
            if (liveStack.size <= 1) return false
            liveStack.removeAt(liveStack.lastIndex)
            return true
        }
    }

    @Test
    @DisplayName("resolveDestinations preserves server order, deduplicates, filters unknowns, and appends Tools")
    fun resolveDestinationsOrderingFilteringAndFallback() {
        assertEquals(
            listOf("trends", "journal", "coach", "tools"),
            resolveDestinations(listOf("trends", "unknown_future", "journal", "trends", "tools", "coach"))
                .map { it.route },
        )
        assertEquals(
            listOf("tools"),
            resolveDestinations(emptyList()).map { it.route },
        )
    }

    @Test
    @DisplayName("consecutive module updates preserve active Trends stateId and saved Coach stateId while evicting Journal then Analysis")
    fun consecutiveUpdatesPreserveStateIdsAndLiveBaseAnchor() {
        val nav = FakeNavHandle(
            initialStart = "journal",
            initialRoutes = listOf("journal"),
        )
        reconcileNavigation(nav, resolveDestinations(listOf("journal", "coach", "analysis", "trends")))

        navigateToTopLevelTab(nav, "coach", "journal")
        val coachOriginalId = nav.stateIdOfLive("coach")!!
        navigateToTopLevelTab(nav, "trends", "journal")
        val trendsOriginalId = nav.stateIdOfLive("trends")!!
        navigateToTopLevelTab(nav, "analysis", "journal")
        navigateToTopLevelTab(nav, "trends", "journal")
        assertEquals(trendsOriginalId, nav.stateIdOfLive("trends"))

        navigateToTopLevelTab(nav, "trends", "journal")
        assertEquals(trendsOriginalId, nav.stateIdOfLive("trends"))

        reconcileNavigation(nav, resolveDestinations(listOf("coach", "analysis", "trends")))
        assertEquals("coach", nav.startDestinationRoute)
        assertEquals(listOf("coach", "trends"), nav.liveRoutes)
        assertEquals(trendsOriginalId, nav.stateIdOfLive("trends"))
        assertEquals(coachOriginalId, nav.stateIdOfLive("coach"))
        assertFalse(nav.hasLiveEntry("journal"))
        assertFalse("journal" in nav.backStackStates)

        reconcileNavigation(nav, resolveDestinations(listOf("coach", "trends")))
        assertEquals("coach", nav.startDestinationRoute)
        assertEquals(listOf("coach", "trends"), nav.liveRoutes)
        assertEquals(trendsOriginalId, nav.stateIdOfLive("trends"))
        assertEquals(coachOriginalId, nav.stateIdOfLive("coach"))
        assertFalse("analysis" in nav.backStackStates)
        assertFalse("analysis" in nav.backStackMap)

        assertTrue(nav.systemBack())
        assertEquals("coach", nav.currentRoute)
        assertEquals(coachOriginalId, nav.stateIdOfLive("coach"))
        assertFalse(nav.systemBack())
    }

    @Test
    @DisplayName("M2-02/M2-03 regression: Tools-only start -> full tabs -> multi-tab taps -> disable Trends never aliases or duplicates Analysis")
    fun toolsStartThenTabSwitchesThenDisableMiddleNeverAliasesOrDuplicates() {
        val nav = FakeNavHandle(
            initialStart = "tools",
            initialRoutes = listOf("tools"),
        )
        val fullDestinations = resolveDestinations(listOf("journal", "coach", "analysis", "trends"))
        reconcileNavigation(nav, fullDestinations)
        assertEquals("journal", nav.startDestinationRoute)
        assertEquals(listOf("journal", "tools"), nav.liveRoutes)

        navigateToTopLevelTab(nav, "trends", "journal")
        navigateToTopLevelTab(nav, "coach", "journal")
        val coachId = nav.stateIdOfLive("coach")!!
        navigateToTopLevelTab(nav, "analysis", "journal")
        val analysisId = nav.stateIdOfLive("analysis")!!
        assertEquals(listOf("journal", "analysis"), nav.liveRoutes)

        reconcileNavigation(nav, resolveDestinations(listOf("journal", "coach", "analysis")))
        assertEquals(listOf("journal", "analysis"), nav.liveRoutes)
        assertEquals(analysisId, nav.stateIdOfLive("analysis"))
        assertEquals(coachId, nav.stateIdOfSaved("coach"))
        assertFalse("trends" in nav.backStackStates)
        assertFalse("trends" in nav.backStackMap)

        assertTrue(nav.systemBack())
        assertEquals("journal", nav.currentRoute)
        assertFalse(nav.systemBack())
    }

    @Test
    @DisplayName("process recreation with restored multi-entry stack and newly disabled active tab redirects to first enabled tab and purges disabled state")
    fun restoredStackWithDisabledCurrentTabRedirectsAndPurges() {
        val nav = FakeNavHandle(
            initialStart = "journal",
            initialRoutes = listOf("journal", "trends", "analysis"),
            initialSavedRoutes = listOf("coach"),
        )
        val coachSavedId = nav.stateIdOfSaved("coach")!!

        reconcileNavigation(nav, resolveDestinations(listOf("coach", "trends")))

        assertEquals("coach", nav.startDestinationRoute)
        assertEquals(listOf("coach"), nav.liveRoutes)
        assertEquals(coachSavedId, nav.stateIdOfLive("coach"))
        assertTrue("trends" in nav.backStackStates)
        assertFalse("analysis" in nav.backStackStates)
        assertFalse("journal" in nav.backStackStates)
    }

    @Test
    @DisplayName("M2-R2-01 regression: legacy saved-state alias under disabled Journal never strands Trends on live stack")
    fun legacyBackStackMapAliasUnderDisabledJournalIsNormalized() {
        val nav = FakeNavHandle(
            initialStart = "journal",
            initialRoutes = listOf("journal", "tools"),
        )
        val legacyTrends = Entry("trends", 999)
        nav.backStackStates["trends"] = listOf(legacyTrends)
        nav.backStackMap["trends"] = "trends"
        nav.backStackMap["journal"] = "trends"

        reconcileNavigation(nav, resolveDestinations(listOf("coach", "trends")))

        assertEquals("coach", nav.startDestinationRoute)
        assertEquals(listOf("coach", "tools"), nav.liveRoutes)
        assertEquals(999, nav.stateIdOfSaved("trends"))
        assertFalse("journal" in nav.backStackMap)

        assertTrue(nav.systemBack())
        assertEquals("coach", nav.currentRoute)
        assertFalse(nav.systemBack())
    }

    @Test
    @DisplayName("M2-R2-02 regression: reordered enabled modules ([Journal, Coach] -> Coach first) and extra live entries normalize to exact shape")
    fun reorderedEnabledModulesAndExtraLiveEntriesNormalizeBase() {
        val nav = FakeNavHandle(
            initialStart = "journal",
            initialRoutes = listOf("journal", "coach"),
        )
        val coachId = nav.stateIdOfLive("coach")!!
        val journalId = nav.stateIdOfLive("journal")!!

        reconcileNavigation(nav, resolveDestinations(listOf("coach", "journal", "trends")))

        assertEquals("coach", nav.startDestinationRoute)
        assertEquals(listOf("coach"), nav.liveRoutes)
        assertEquals(coachId, nav.stateIdOfLive("coach"))
        assertEquals(journalId, nav.stateIdOfSaved("journal"))
        assertFalse(nav.systemBack())

        val threeDeep = FakeNavHandle(
            initialStart = "coach",
            initialRoutes = listOf("coach", "journal", "trends"),
        )
        val trendsId = threeDeep.stateIdOfLive("trends")!!
        reconcileNavigation(threeDeep, resolveDestinations(listOf("coach", "journal", "trends")))
        assertEquals(listOf("coach", "trends"), threeDeep.liveRoutes)
        assertEquals(trendsId, threeDeep.stateIdOfLive("trends"))
        assertTrue("journal" in threeDeep.backStackStates)
    }

    @Test
    @DisplayName("M2-R3-01 regression: upgrade from previous shell with null or aliased key under enabled Journal seats Journal cleanly without blank host")
    fun upgradeWithLegacyNullOrAliasedKeyUnderEnabledJournal() {
        // Case A: previous app tapped Analysis directly from [Journal], leaving
        // live [journal, analysis] AND `backStackMap["journal"] = null`.
        val nullKeyUpgrade = FakeNavHandle(
            initialStart = "journal",
            initialRoutes = listOf("journal"),
        )
        // Simulate old shell's `popUpTo("journal") { saveState = true }` on empty stack above journal:
        nullKeyUpgrade.popBackStack("journal", inclusive = false, saveState = true)
        assertTrue(nullKeyUpgrade.backStackMap.containsKey("journal"))
        assertEquals(null, nullKeyUpgrade.backStackMap["journal"])
        nullKeyUpgrade.navigateSingleTab("analysis", restoreState = false)
        assertEquals(listOf("journal", "analysis"), nullKeyUpgrade.liveRoutes)

        // Upgrade reconciles with Analysis disabled -> Journal must be live (never empty stack!)
        reconcileNavigation(nullKeyUpgrade, resolveDestinations(listOf("journal", "coach", "trends")))
        assertEquals(listOf("journal"), nullKeyUpgrade.liveRoutes)
        assertFalse(nullKeyUpgrade.backStackMap.containsKey("journal"))

        // Case B: previous app saved Trends under Journal (`backStackMap["journal"] = "trends"`),
        // then navigated to Analysis `[journal, analysis]`; upgrade disables Analysis.
        val aliasUpgrade = FakeNavHandle(
            initialStart = "journal",
            initialRoutes = listOf("journal", "analysis"),
        )
        aliasUpgrade.backStackStates["trends"] = listOf(Entry("trends", 777))
        aliasUpgrade.backStackMap["trends"] = "trends"
        aliasUpgrade.backStackMap["journal"] = "trends"

        reconcileNavigation(aliasUpgrade, resolveDestinations(listOf("journal", "coach", "trends")))
        assertEquals(listOf("journal"), aliasUpgrade.liveRoutes)
        assertEquals(777, aliasUpgrade.stateIdOfSaved("trends"), "aliased Trends must survive under its own single-owner key")
    }

    @Test
    @DisplayName("M2-R3-02 regression: restored stack with duplicate entries ([Coach, Coach, Trends]) collapses duplicates on first reconciliation and tab tap")
    fun duplicateRestoredLiveEntriesAreCollapsed() {
        val dupReconcile = FakeNavHandle(
            initialStart = "coach",
            initialRoutes = listOf("coach", "coach", "trends"),
        )
        reconcileNavigation(dupReconcile, resolveDestinations(listOf("coach", "journal", "trends")))
        assertEquals(listOf("coach", "trends"), dupReconcile.liveRoutes)

        navigateToTopLevelTab(dupReconcile, "journal", "coach")
        assertEquals(listOf("coach", "journal"), dupReconcile.liveRoutes)
        assertTrue(dupReconcile.systemBack())
        assertEquals("coach", dupReconcile.currentRoute)
        assertFalse(dupReconcile.systemBack(), "Back must not visit duplicate Coach a second time")

        // Also verify tab tap before initial reconciliation collapses duplicates:
        val dupTapFirst = FakeNavHandle(
            initialStart = "coach",
            initialRoutes = listOf("coach", "coach", "trends"),
        )
        navigateToTopLevelTab(dupTapFirst, "journal", "coach")
        assertEquals(listOf("coach", "journal"), dupTapFirst.liveRoutes)
    }

    @Test
    @DisplayName("guard branches and NavController public-API bridge delegate cleanly")
    fun guardBranchesAndNavControllerAdapter() {
        val unattached = FakeNavHandle(hasGraph = false)
        reconcileNavigation(unattached, resolveDestinations(listOf("coach")))
        navigateToTopLevelTab(unattached, "coach", "journal")
        assertEquals("journal", unattached.startDestinationRoute)

        val emptyDest = FakeNavHandle()
        reconcileNavigation(emptyDest, emptyList())
        assertEquals("journal", emptyDest.currentRoute)

        val emptyLive = FakeNavHandle(initialRoutes = emptyList(), initialSavedRoutes = listOf("analysis"))
        reconcileNavigation(emptyLive, resolveDestinations(listOf("coach")))
        assertFalse("analysis" in emptyLive.backStackStates)

        val mockGraph = mockk<NavGraph>(relaxed = true)
        val mockDest = mockk<NavDestination>(relaxed = true)
        val mockEntry = mockk<NavBackStackEntry>(relaxed = true)
        val mockController = mockk<NavController>(relaxed = true)

        var currentMockRoute: String? = "analysis"
        every { mockGraph.startDestinationRoute } returns "journal"
        every { mockGraph.id } returns 42
        every { mockGraph.setStartDestination(any<String>()) } just runs
        every { mockDest.route } answers { currentMockRoute }
        every { mockController.graph } returns mockGraph
        every { mockController.currentDestination } answers { if (currentMockRoute != null) mockDest else null }
        every { mockController.previousBackStackEntry } returns null
        every { mockController.clearBackStack(any<String>()) } returns true
        every { mockController.getBackStackEntry("analysis") } answers {
            if (currentMockRoute == "analysis") mockEntry else throw IllegalArgumentException("popped")
        }
        every { mockController.getBackStackEntry(neq("analysis")) } throws IllegalArgumentException("not on stack")
        every { mockController.popBackStack("analysis", any(), any()) } answers {
            currentMockRoute = null
            true
        }
        every { mockController.navigate(any<String>(), any<NavOptionsBuilder.() -> Unit>()) } answers {
            val route = firstArg<String>()
            val builder = NavOptionsBuilder()
            secondArg<NavOptionsBuilder.() -> Unit>().invoke(builder)
            currentMockRoute = route
        }

        reconcileNavigation(mockController, resolveDestinations(listOf("coach", "trends")))
        verify { mockGraph.setStartDestination("coach") }
        verify { mockController.popBackStack("analysis", inclusive = true, saveState = false) }
        verify { mockController.navigate("coach", any<NavOptionsBuilder.() -> Unit>()) }

        navigateToTopLevelTab(mockController, "trends", "coach")
        verify { mockController.navigate("trends", any<NavOptionsBuilder.() -> Unit>()) }
    }
}
