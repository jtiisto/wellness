package dev.jtiisto.wellness.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.FitnessCenter
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavController
import dev.jtiisto.wellness.core.data.shell.ShellModulesStore

internal const val JOURNAL_ROUTE = "journal"
internal const val COACH_ROUTE = "coach"
internal const val ANALYSIS_ROUTE = "analysis"
internal const val TRENDS_ROUTE = "trends"
internal const val ASSISTANT_ROUTE = "assistant"
internal const val TOOLS_ROUTE = "tools"

@Immutable
internal data class TopLevelDestination(
    val route: String,
    val label: String,
    val icon: ImageVector,
)

internal val TOOLS_DESTINATION = TopLevelDestination(
    route = TOOLS_ROUTE,
    label = "Tools",
    icon = Icons.Outlined.Settings,
)

/**
 * Compiled server-backed feature tabs in canonical order (matching
 * `src/config.py`'s `MODULES` list).
 */
internal val COMPILED_FEATURE_DESTINATIONS: Map<String, TopLevelDestination> = linkedMapOf(
    JOURNAL_ROUTE to TopLevelDestination(
        route = JOURNAL_ROUTE,
        label = "Journal",
        icon = Icons.Outlined.Checklist,
    ),
    COACH_ROUTE to TopLevelDestination(
        route = COACH_ROUTE,
        label = "Coach",
        icon = Icons.Outlined.FitnessCenter,
    ),
    ANALYSIS_ROUTE to TopLevelDestination(
        route = ANALYSIS_ROUTE,
        label = "Analysis",
        icon = Icons.Outlined.Analytics,
    ),
    TRENDS_ROUTE to TopLevelDestination(
        route = TRENDS_ROUTE,
        label = "Trends",
        icon = Icons.Outlined.Insights,
    ),
    ASSISTANT_ROUTE to TopLevelDestination(
        route = ASSISTANT_ROUTE,
        label = "Assistant",
        icon = Icons.Outlined.ChatBubbleOutline,
    ),
)

/** Every route registered on the `NavHost` graph (each guarded by `enabledRoutes` inside its body). */
internal val ALL_REGISTERED_DESTINATIONS: List<TopLevelDestination> =
    COMPILED_FEATURE_DESTINATIONS.values + TOOLS_DESTINATION

private val ALL_KNOWN_ROUTES: Set<String> =
    ALL_REGISTERED_DESTINATIONS.mapTo(linkedSetOf()) { it.route }

/**
 * Filter [serverIds] to [compiled] in server order, deduplicate, and always
 * append [TOOLS_DESTINATION]. Empty [serverIds] resolves to `[TOOLS_DESTINATION]`.
 */
internal fun resolveDestinations(
    serverIds: List<String>,
    compiled: Map<String, TopLevelDestination> = COMPILED_FEATURE_DESTINATIONS,
): List<TopLevelDestination> = buildList {
    val seen = HashSet<String>()
    for (id in serverIds) {
        if (id == TOOLS_ROUTE || !seen.add(id)) continue
        compiled[id]?.let(::add)
    }
    add(TOOLS_DESTINATION)
}

internal val defaultDestinations: List<TopLevelDestination> =
    resolveDestinations(ShellModulesStore.COMPILED_DEFAULT_MODULE_IDS)

/** Default start tab on a fresh install. */
internal val startTab: TopLevelDestination = defaultDestinations.first()

/**
 * Public-API seam over [NavController] so single-owner per-tab saved stacks,
 * exact `[newStart]` / `[newStart, targetRoute]` live leaf ordering, duplicate
 * restoration peeling, and legacy `null`/aliased `backStackMap` normalization
 * are unit-tested faithfully.
 */
internal interface ShellNavHandle {
    val hasGraph: Boolean
    val currentRoute: String?
    val previousRoute: String?
    val startDestinationRoute: String?
    var normalizedOnce: Boolean
    fun setStartDestination(route: String)
    fun clearBackStack(route: String)
    fun hasLiveEntry(route: String): Boolean
    fun popBackStack(route: String, inclusive: Boolean, saveState: Boolean): Boolean
    fun navigateResettingGraph(route: String, restoreState: Boolean = true)
    fun navigateSingleTab(route: String, restoreState: Boolean = true)
}

internal fun NavController.asShellNavHandle(): ShellNavHandle = object : ShellNavHandle {
    override var normalizedOnce: Boolean = false

    override val hasGraph: Boolean
        get() = runCatching { graph }.isSuccess

    override val currentRoute: String?
        get() = currentDestination?.route

    override val previousRoute: String?
        get() = previousBackStackEntry?.destination?.route

    override val startDestinationRoute: String?
        get() = graph.startDestinationRoute

    override fun setStartDestination(route: String) {
        graph.setStartDestination(route)
    }

    override fun clearBackStack(route: String) {
        this@asShellNavHandle.clearBackStack(route)
    }

    override fun hasLiveEntry(route: String): Boolean =
        runCatching { getBackStackEntry(route) }.isSuccess

    override fun popBackStack(route: String, inclusive: Boolean, saveState: Boolean): Boolean =
        this@asShellNavHandle.popBackStack(route, inclusive = inclusive, saveState = saveState)

    override fun navigateResettingGraph(route: String, restoreState: Boolean) {
        navigate(route) {
            popUpTo(graph.id) {
                inclusive = true
                saveState = false
            }
            launchSingleTop = true
            this.restoreState = restoreState
        }
    }

    override fun navigateSingleTab(route: String, restoreState: Boolean) {
        navigate(route) {
            launchSingleTop = true
            this.restoreState = restoreState
        }
    }
}

private fun isExactLiveShape(
    handle: ShellNavHandle,
    startRoute: String,
    targetRoute: String,
    knownRoutes: Set<String>,
): Boolean {
    if (!handle.normalizedOnce) return false
    if (targetRoute == startRoute) {
        if (handle.currentRoute != startRoute || handle.previousRoute != null) return false
        return knownRoutes.none { it != startRoute && handle.hasLiveEntry(it) }
    }
    if (handle.currentRoute != targetRoute || handle.previousRoute != startRoute) return false
    return knownRoutes.none { it != startRoute && it != targetRoute && handle.hasLiveEntry(it) }
}

private fun peelAllLiveEntries(handle: ShellNavHandle, enabledRoutes: Set<String>) {
    while (true) {
        val top = handle.currentRoute ?: break
        val keepState = top in enabledRoutes
        if (!handle.popBackStack(top, inclusive = true, saveState = keepState)) break
    }
}

private fun seatBaseAndTarget(
    handle: ShellNavHandle,
    newStart: String,
    targetRoute: String,
    enabledRoutes: Set<String>,
) {
    handle.navigateResettingGraph(newStart, restoreState = true)
    if (handle.currentRoute != newStart || handle.previousRoute != null) {
        peelAllLiveEntries(handle, enabledRoutes)
        handle.navigateResettingGraph(newStart, restoreState = false)
    }
    if (targetRoute != newStart) {
        handle.navigateSingleTab(targetRoute, restoreState = true)
        if (handle.currentRoute != targetRoute || handle.previousRoute != newStart) {
            while (true) {
                val top = handle.currentRoute ?: break
                if (top == newStart) break
                val keepState = top in enabledRoutes
                if (!handle.popBackStack(top, inclusive = true, saveState = keepState)) break
            }
            handle.navigateSingleTab(targetRoute, restoreState = false)
        }
    }
}

/**
 * Switch top-level tabs while guaranteeing the live leaf stack is `[startRoute]`
 * or `[startRoute, route]` and giving each popped non-start tab exclusive 1-to-1
 * saved-state ownership (`popBackStack(top, inclusive = true, saveState = true)`).
 */
internal fun navigateToTopLevelTab(
    handle: ShellNavHandle,
    route: String,
    startRoute: String,
    knownRoutes: Set<String> = ALL_KNOWN_ROUTES,
) {
    if (!handle.hasGraph) return
    if (handle.currentRoute == route && isExactLiveShape(handle, startRoute, route, knownRoutes)) {
        return
    }

    val baseIsClean = handle.normalizedOnce && if (handle.currentRoute == startRoute) {
        handle.previousRoute == null && knownRoutes.none { it != startRoute && handle.hasLiveEntry(it) }
    } else {
        handle.previousRoute == startRoute &&
            knownRoutes.none { it != startRoute && it != handle.currentRoute && handle.hasLiveEntry(it) }
    }

    if (!baseIsClean) {
        peelAllLiveEntries(handle, knownRoutes)
        seatBaseAndTarget(handle, startRoute, route, knownRoutes)
        handle.normalizedOnce = true
        return
    }

    while (true) {
        val top = handle.currentRoute ?: break
        if (top == startRoute) break
        if (!handle.popBackStack(top, inclusive = true, saveState = true)) break
    }
    if (route != startRoute) {
        handle.navigateSingleTab(route, restoreState = true)
        if (handle.currentRoute != route || handle.previousRoute != startRoute) {
            while (true) {
                val top = handle.currentRoute ?: break
                if (top == startRoute) break
                if (!handle.popBackStack(top, inclusive = true, saveState = true)) break
            }
            handle.navigateSingleTab(route, restoreState = false)
        }
    }
}

internal fun navigateToTopLevelTab(
    navController: NavController,
    route: String,
    startRoute: String,
) {
    val handle = navController.asShellNavHandle().also { it.normalizedOnce = true }
    navigateToTopLevelTab(handle, route, startRoute)
}

internal fun reconcileNavigation(
    navController: NavController,
    destinations: List<TopLevelDestination>,
    compiledRoutes: Set<String> = COMPILED_FEATURE_DESTINATIONS.keys,
) {
    reconcileNavigation(navController.asShellNavHandle(), destinations, compiledRoutes)
}

/**
 * Reconciles `startDestination`, saved per-tab backstacks (including legacy
 * `null` and aliased `backStackMap` entries across both enabled and disabled
 * routes), duplicate restored live entries, and the ordered live stack
 * (`[newStart]` or `[newStart, targetRoute]`).
 */
internal fun reconcileNavigation(
    handle: ShellNavHandle,
    destinations: List<TopLevelDestination>,
    compiledRoutes: Set<String> = COMPILED_FEATURE_DESTINATIONS.keys,
) {
    if (!handle.hasGraph || destinations.isEmpty()) return

    val enabledRoutes = destinations.mapTo(linkedSetOf()) { it.route }
    val allRoutes = compiledRoutes + enabledRoutes + TOOLS_ROUTE
    val newStart = destinations.first().route
    val priorCurrent = handle.currentRoute
    val priorWasEnabled = priorCurrent != null && priorCurrent in enabledRoutes
    val targetRoute = if (priorWasEnabled) priorCurrent else newStart

    if (handle.startDestinationRoute != newStart) {
        handle.setStartDestination(newStart)
    }

    val disabledRoutes = compiledRoutes - enabledRoutes
    if (priorCurrent == null) {
        for (disabledRoute in disabledRoutes) {
            handle.clearBackStack(disabledRoute)
            peelAllLiveEntries(handle, enabledRoutes)
        }
        handle.normalizedOnce = true
        return
    }

    if (isExactLiveShape(handle, newStart, targetRoute, allRoutes)) {
        for (disabledRoute in disabledRoutes) {
            if (!handle.hasLiveEntry(disabledRoute)) {
                handle.clearBackStack(disabledRoute)
            }
        }
        if (isExactLiveShape(handle, newStart, targetRoute, allRoutes)) {
            return
        }
    }

    peelAllLiveEntries(handle, enabledRoutes)
    for (disabledRoute in disabledRoutes) {
        handle.clearBackStack(disabledRoute)
        peelAllLiveEntries(handle, enabledRoutes)
    }
    seatBaseAndTarget(handle, newStart, targetRoute, enabledRoutes)
    handle.normalizedOnce = true
}
