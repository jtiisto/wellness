package dev.jtiisto.wellness.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.createGraph
import dev.jtiisto.wellness.bootWellness
import dev.jtiisto.wellness.core.ble.capture.HrCaptureState
import dev.jtiisto.wellness.core.ble.di.HrCaptureStateQualifier
import dev.jtiisto.wellness.core.data.analysis.AnalysisEvents
import dev.jtiisto.wellness.core.data.assistant.AssistantEvents
import dev.jtiisto.wellness.core.data.network.ServerBootstrap
import dev.jtiisto.wellness.core.data.network.ServerResolution
import dev.jtiisto.wellness.core.data.shell.ShellModulesStore
import dev.jtiisto.wellness.core.data.sync.SyncErrorEvents
import dev.jtiisto.wellness.core.ui.motion.WellnessMotion
import dev.jtiisto.wellness.core.ui.theme.LogbookDark
import dev.jtiisto.wellness.core.ui.theme.LogbookLight
import dev.jtiisto.wellness.core.ui.theme.LogbookTheme
import dev.jtiisto.wellness.core.ui.theme.selectionUnderline
import dev.jtiisto.wellness.core.ui.theme.topRule
import dev.jtiisto.wellness.feature.analysis.ui.AnalysisScreen
import dev.jtiisto.wellness.feature.assistant.ui.AssistantScreen
import dev.jtiisto.wellness.feature.coach.CoachScreen
import dev.jtiisto.wellness.feature.journal.JournalTab
import dev.jtiisto.wellness.feature.trends.ui.TrendsScreen
import dev.jtiisto.wellness.hr.CaptureNotices
import dev.jtiisto.wellness.ui.tools.ToolsScreen
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.compose.getKoin
import org.koin.compose.koinInject

/**
 * What the Scaffold paints behind a destination.
 */
@Immutable
internal data class ShellChrome(val canvas: Color, val content: Color)

/**
 * Floor for the bar label's `TextAutoSize.StepBased`, stated explicitly against
 * its ceiling: the floor never exceeds the eyebrow size ([maxFontSize]). Below a
 * font scale of about 0.67 the 7dp floor converts to more than the eyebrow's
 * 10.5sp, and the label then stays at the eyebrow size.
 */
internal fun navLabelMinFontSize(floor: TextUnit, maxFontSize: TextUnit): TextUnit =
    if (floor.value > maxFontSize.value) maxFontSize else floor

internal fun shellChrome(isDark: Boolean): ShellChrome = ShellChrome(
    canvas = if (isDark) LogbookDark.paper else LogbookLight.paper,
    content = if (isDark) LogbookDark.ink else LogbookLight.ink,
)

@Composable
fun WellnessApp() {
    LogbookTheme {
        val koin = getKoin()
        val resolution by koin.get<ServerBootstrap>().state.collectAsStateWithLifecycle()
        (resolution as? ServerResolution.Failed)?.let { failure ->
            ServerRecoveryScreen(message = failure.message, onRetry = { bootWellness(koin) })
            return@LogbookTheme
        }

        val shellModulesStore = koinInject<ShellModulesStore>()
        val shellState by shellModulesStore.state.collectAsStateWithLifecycle()
        val destinations = remember(shellState.ids) { resolveDestinations(shellState.ids) }
        val enabledRoutes = remember(destinations) { destinations.mapTo(linkedSetOf()) { it.route } }

        // Remembered unconditionally so a restored SavedState bundle survives an
        // initial unresolved Tools fallback without being dropped or mutated.
        val navController = rememberNavController()
        val snackbarHostState = remember { SnackbarHostState() }
        val palette = LogbookTheme.palette

        val syncErrors = koinInject<SyncErrorEvents>()
        LaunchedEffect(syncErrors) {
            syncErrors.messages.collect { message ->
                snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Long)
            }
        }

        val analysisEvents = koinInject<AnalysisEvents>()
        LaunchedEffect(analysisEvents) {
            analysisEvents.events.collect { event ->
                snackbarHostState.showSnackbar(
                    message = event.message,
                    duration = SnackbarDuration.Short,
                )
            }
        }

        val assistantEvents = koinInject<AssistantEvents>()
        LaunchedEffect(assistantEvents) {
            assistantEvents.events.collect { event ->
                snackbarHostState.showSnackbar(
                    message = event.message,
                    duration = SnackbarDuration.Short,
                )
            }
        }

        val captureState = koin.get<MutableStateFlow<HrCaptureState>>(HrCaptureStateQualifier)
        LaunchedEffect(captureState, syncErrors) {
            val notices = CaptureNotices()
            captureState.collect { state ->
                notices.noticeFor(state)?.let(syncErrors::postMessage)
            }
        }

        val chrome = shellChrome(palette.isDark)

        // Unresolved fail-safe fallback (2s Room timeout or ReadFailed while
        // async recovery is still in flight): render a selected [Tools] bar and
        // standalone ToolsScreen without mounting NavHost or mutating
        // navController, so Frame 1 is never blank and restored navigation
        // stacks stay untouched until authoritative resolution.
        if (!shellState.isAuthoritative) {
            Scaffold(
                containerColor = chrome.canvas,
                contentColor = chrome.content,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    StandardNavigationBar(
                        destinations = listOf(TOOLS_DESTINATION),
                        currentDestination = null,
                        selectedRouteOverride = TOOLS_ROUTE,
                        onSelect = {},
                    )
                },
            ) { innerPadding ->
                Box(modifier = Modifier.padding(innerPadding)) {
                    ToolsScreen(snackbarHostState)
                }
            }
            return@LogbookTheme
        }

        val backStackEntry by navController.currentBackStackEntryAsState()
        val currentDestination = backStackEntry?.destination
        val initialStartRoute = remember { destinations.first().route }
        val currentEnabledRoutes by rememberUpdatedState(enabledRoutes)
        val currentSnackbarHostState by rememberUpdatedState(snackbarHostState)
        val shellNavHandle = remember(navController) { navController.asShellNavHandle() }

        val navGraph = remember(navController) {
            navController.createGraph(startDestination = initialStartRoute) {
                ALL_REGISTERED_DESTINATIONS.forEach { destination ->
                    composable(destination.route) {
                        if (destination.route !in currentEnabledRoutes) return@composable
                        DestinationScreen(destination, currentSnackbarHostState)
                    }
                }
            }
        }

        LaunchedEffect(shellNavHandle, destinations, backStackEntry?.id) {
            reconcileNavigation(shellNavHandle, destinations)
        }

        val startRoute = destinations.first().route

        Scaffold(
            containerColor = chrome.canvas,
            contentColor = chrome.content,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (destinations.size <= MAX_STANDARD_NAV_TABS) {
                    StandardNavigationBar(
                        destinations = destinations,
                        currentDestination = currentDestination,
                        onSelect = { destination ->
                            navigateToTopLevelTab(shellNavHandle, destination.route, startRoute)
                        },
                    )
                } else {
                    ScrollableNavigationBar(
                        destinations = destinations,
                        currentDestination = currentDestination,
                        onSelect = { destination ->
                            navigateToTopLevelTab(shellNavHandle, destination.route, startRoute)
                        },
                    )
                }
            },
        ) { innerPadding ->
            NavHost(
                navController = navController,
                graph = navGraph,
                modifier = Modifier.padding(innerPadding),
                enterTransition = { WellnessMotion.enterFadeThrough },
                exitTransition = { WellnessMotion.exitFadeThrough },
                popEnterTransition = { WellnessMotion.enterFadeThrough },
                popExitTransition = { WellnessMotion.exitFadeThrough },
            )
        }
    }
}

@Composable
private fun StandardNavigationBar(
    destinations: List<TopLevelDestination>,
    currentDestination: NavDestination?,
    onSelect: (TopLevelDestination) -> Unit,
    selectedRouteOverride: String? = null,
) {
    val palette = LogbookTheme.palette
    NavigationBar(
        containerColor = palette.paper,
        contentColor = palette.ink,
        modifier = Modifier
            .topRule(palette.rule)
            .semantics {
                collectionInfo = CollectionInfo(rowCount = 1, columnCount = destinations.size)
            },
    ) {
        destinations.forEachIndexed { index, destination ->
            val selected = if (selectedRouteOverride != null) {
                destination.route == selectedRouteOverride
            } else {
                currentDestination?.hierarchy?.any { it.route == destination.route } == true
            }
            NavigationBarItem(
                selected = selected,
                onClick = { onSelect(destination) },
                icon = { Icon(destination.icon, contentDescription = null) },
                label = {
                    // Single line: a long label such as ASSISTANT steps down from
                    // the eyebrow size instead of wrapping or clipping. The floor is
                    // a physical 7dp so it does not grow with the system font scale
                    // (shell-modules §2: at 360dp and 1.3x an 8sp floor clipped the T).
                    val eyebrow = LogbookTheme.type.eyebrow
                    val minLabelSize = with(LocalDensity.current) { LABEL_MIN_HEIGHT.toSp() }
                    Text(
                        text = destination.label.uppercase(),
                        style = eyebrow,
                        maxLines = 1,
                        softWrap = false,
                        autoSize = TextAutoSize.StepBased(
                            minFontSize = navLabelMinFontSize(minLabelSize, eyebrow.fontSize),
                            maxFontSize = eyebrow.fontSize,
                            stepSize = LABEL_FONT_STEP,
                        ),
                        modifier = Modifier.clearAndSetSemantics { },
                    )
                },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = palette.ink,
                    selectedTextColor = palette.ink,
                    unselectedIconColor = palette.inkSoft,
                    unselectedTextColor = palette.inkSoft,
                    indicatorColor = Color.Transparent,
                ),
                modifier = Modifier
                    .selectionUnderline(selected, palette.ink)
                    .semantics {
                        contentDescription = destination.label
                        collectionItemInfo = CollectionItemInfo(
                            rowIndex = 0,
                            rowSpan = 1,
                            columnIndex = index,
                            columnSpan = 1,
                        )
                    },
            )
        }
    }
}

@Composable
private fun ScrollableNavigationBar(
    destinations: List<TopLevelDestination>,
    currentDestination: NavDestination?,
    onSelect: (TopLevelDestination) -> Unit,
) {
    val palette = LogbookTheme.palette
    val scrollState = rememberScrollState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.paper)
            .topRule(palette.rule)
            .navigationBarsPadding()
            .semantics {
                collectionInfo = CollectionInfo(rowCount = 1, columnCount = destinations.size)
            }
            .selectableGroup()
            .horizontalScroll(scrollState),
    ) {
        destinations.forEachIndexed { index, destination ->
            key(destination.route) {
                val selected = currentDestination?.hierarchy?.any { it.route == destination.route } == true
                ScrollableNavigationTabItem(
                    index = index,
                    destination = destination,
                    selected = selected,
                    onSelect = { onSelect(destination) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScrollableNavigationTabItem(
    index: Int,
    destination: TopLevelDestination,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val palette = LogbookTheme.palette
    val configuration = LocalConfiguration.current
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    var layoutGeometry by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) }

    LaunchedEffect(
        selected,
        layoutGeometry,
        configuration.fontScale,
        configuration.screenWidthDp,
    ) {
        if (selected && layoutGeometry != null) {
            bringIntoViewRequester.bringIntoView()
        }
    }

    Column(
        modifier = Modifier
            .bringIntoViewRequester(bringIntoViewRequester)
            .onGloballyPositioned { coords ->
                val pos = coords.positionInParent()
                val snapshot = Triple(pos.x.toInt(), coords.size.width, coords.size.height)
                if (layoutGeometry != snapshot) {
                    layoutGeometry = snapshot
                }
            }
            .widthIn(min = SCROLLABLE_TAB_MIN_WIDTH)
            .heightIn(min = SCROLLABLE_TAB_MIN_HEIGHT)
            .selectable(
                selected = selected,
                role = Role.Tab,
                onClick = onSelect,
            )
            .clearAndSetSemantics {
                contentDescription = destination.label
                this.selected = selected
                role = Role.Tab
                collectionItemInfo = CollectionItemInfo(
                    rowIndex = 0,
                    rowSpan = 1,
                    columnIndex = index,
                    columnSpan = 1,
                )
            }
            .selectionUnderline(selected, palette.ink)
            .padding(horizontal = SCROLLABLE_TAB_H_PADDING, vertical = SCROLLABLE_TAB_V_PADDING),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(SCROLLABLE_TAB_ICON_GAP, Alignment.CenterVertically),
    ) {
        Icon(
            imageVector = destination.icon,
            contentDescription = null,
            tint = if (selected) palette.ink else palette.inkSoft,
        )
        Text(
            text = destination.label.uppercase(),
            style = LogbookTheme.type.eyebrow,
            color = if (selected) palette.ink else palette.inkSoft,
            maxLines = 1,
        )
    }
}

@Composable
private fun DestinationScreen(
    destination: TopLevelDestination,
    snackbarHostState: SnackbarHostState,
) {
    when (destination.route) {
        JOURNAL_ROUTE -> JournalTab()
        COACH_ROUTE -> CoachScreen()
        ANALYSIS_ROUTE -> AnalysisScreen()
        TRENDS_ROUTE -> TrendsScreen()
        ASSISTANT_ROUTE -> AssistantScreen()
        TOOLS_ROUTE -> ToolsScreen(snackbarHostState)
        else -> error("No screen for route '${destination.route}'")
    }
}

private const val MAX_STANDARD_NAV_TABS = 5
private val SCROLLABLE_TAB_MIN_WIDTH = 76.dp
private val SCROLLABLE_TAB_MIN_HEIGHT = 56.dp
private val SCROLLABLE_TAB_H_PADDING = 12.dp
private val SCROLLABLE_TAB_V_PADDING = 8.dp
private val SCROLLABLE_TAB_ICON_GAP = 4.dp

private val LABEL_MIN_HEIGHT = 7.dp
private val LABEL_FONT_STEP = 0.25.sp
