package com.elasticninja.trainer.ui.home

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Mood
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.FitnessCenter
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Mood
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.ui.components.fitWords
import com.elasticninja.trainer.ui.theme.TrainerColors
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/**
 * The v2 home's frame (D24): the four-tab bar (a rail at the side in landscape, so the day keeps its height),
 * system back to Progress, and one bottom column with the shared snackbar host above the timer or day-run
 * [panels], so both stay in view on every tab. The panels' measured height plus 16dp reaches [content] as the
 * bottom room each tab leaves, so nothing ends up under an open timer. The bar shows once a plan is [ready].
 * [onChooseActivity], when given, adds a top row with the way back to the start chooser (ET-69).
 */
@Composable
internal fun HomeScaffold(
    tab: HomeTab,
    onTab: (HomeTab) -> Unit,
    ready: Boolean,
    snackbar: SnackbarHostState,
    panels: @Composable () -> Unit,
    onChooseActivity: (() -> Unit)? = null,
    content: @Composable BoxScope.(bottom: Dp) -> Unit,
) {
    BackHandler(enabled = ready && HomeNav.back(tab) != null) { HomeNav.back(tab)?.let(onTab) }
    val config = LocalConfiguration.current
    val rail = config.screenWidthDp > config.screenHeightDp
    var panelPx by remember { mutableIntStateOf(0) }
    val bottom = with(LocalDensity.current) { panelPx.toDp() } + 16.dp
    Scaffold(
        containerColor = TrainerColors.Background,
        topBar = { onChooseActivity?.let { ChooseActivityBar(it) } },
        bottomBar = { if (ready && !rail) HomeNavBar(tab, onTab) },
    ) { pad ->
        Row(Modifier.fillMaxSize().padding(pad)) {
            if (ready && rail) HomeNavRail(tab, onTab)
            Box(Modifier.weight(1f).fillMaxHeight()) {
                content(bottom)
                // The snackbar sits above the timer panel, so neither hides the other.
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                    SnackbarHost(snackbar)
                    Box(Modifier.fillMaxWidth().onSizeChanged { panelPx = it.height }) { panels() }
                }
            }
        }
    }
}

/**
 * The selected tab's screen. Stop advice is worked out and announced here, once, outside every tab's scrolling
 * content, so it is heard whichever tab shows and never twice (ET-41, D24). Each tab keeps its scroll and fields
 * while another shows, except that opening a day from outside Exercises starts Exercises at its top. Entering How
 * it went on a day after today snaps back to today (only on a real entry, not after rotation or a restore).
 */
@Composable
internal fun HomeTabHost(
    tab: HomeTab, onTab: (HomeTab) -> Unit, ui: HomeUi, vm: HomeViewModel, onSelectionChanged: () -> Unit,
    snackbar: SnackbarHostState, scope: CoroutineScope, onStartTimer: (Int) -> Unit, dayRunActive: Boolean, bottom: Dp,
    initialPage: Int = -1, openToday: Boolean = false, onOpenedToday: () -> Unit = {},
) {
    val advice = dayAdviceLines(ui.safety.copy, ui.state, ui.selectedDay)
    DayStopAnnouncer(advice, ui.selectedDay.index)
    val holder = rememberSaveableStateHolder()
    // The preview's first page applies until a day is opened afresh (then it opens at the first unticked item).
    var firstPage by rememberSaveable { mutableIntStateOf(initialPage) }
    // A move that asked for focus on the new tab's day heading; not saved, so rotation never moves focus.
    var pendingFocus by remember { mutableStateOf<NavMove?>(null) }
    val go: (NavMove?) -> Unit = { move ->
        if (move != null) {
            pendingFocus = move.takeIf { it.focusDay }
            // Exercises is not composed while another tab shows, so its saved scroll can be dropped here.
            if (move.freshExercises && tab != HomeTab.EXERCISES) { holder.removeState(HomeTab.EXERCISES.name); firstPage = -1 }
            onTab(move.tab)
        }
    }
    // The tab last shown, saved: rotation or a process restore composes the same tab again, which is not an entry.
    var shown by rememberSaveable { mutableStateOf(tab.name) }
    LaunchedEffect(tab) {
        pendingFocus = HomeNav.keepFocusRequest(pendingFocus, tab)
        val last = HomeTab.from(shown)
        shown = tab.name
        HomeNav.enterWent(last, tab, ui.programme, ui.selectedDay.index, HomeNav.calendarToday(ui.programme, ui.state, ui.today))?.let {
            vm.selectDay(it)
            holder.removeState(HomeTab.EXERCISES.name) // a new day: Exercises opens at its top, as after a map tap
            firstPage = -1
        }
    }
    // "Today's training" on the start chooser: what Progress' button does, once (the flag is saved by the caller).
    if (openToday) LaunchedEffect(Unit) { onOpenedToday(); go(HomeNav.openToday(ui.programme, ui.state, ui.today, vm::selectDay)) }
    val focusDay = HomeNav.takesDayFocus(pendingFocus, tab)
    val dayFocused = { pendingFocus = null }
    holder.SaveableStateProvider(tab.name) {
        when (tab) {
            HomeTab.PROGRESS -> ProgressTab(
                ui, vm, dayRunActive, bottom,
                onOpenDay = { day -> go(HomeNav.trailTap(day, vm::selectDay)) },
                onOpenToday = { go(HomeNav.openToday(ui.programme, ui.state, ui.today, vm::selectDay)) },
            )
            HomeTab.EXERCISES -> ExercisesTab(ui, vm, advice, scope, onStartTimer, bottom, onLogWent = { go(HomeNav.logWent()) }, initialPage = firstPage,
                focusDay = focusDay, onDayFocused = dayFocused)
            HomeTab.WENT -> HowItWentTab(ui, vm, advice, snackbar, bottom, focusDay = focusDay, onDayFocused = dayFocused)
            HomeTab.SETTINGS -> SettingsTab(ui, vm, snackbar, scope, onSelectionChanged, bottom)
        }
    }
}

/** The top row's one action: back to "What do you want to do?" (a 48dp target with a visible label). */
@Composable
private fun ChooseActivityBar(onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(TrainerColors.Background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = 4.dp),
    ) {
        TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = TrainerColors.Text, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.start_choose_activity), style = MaterialTheme.typography.labelLarge, color = TrainerColors.Text)
        }
    }
}

/** Material 3 bar: icon plus label; the selected tab has a filled icon, a bold label and the indicator. */
@Composable
private fun HomeNavBar(selected: HomeTab, onSelect: (HomeTab) -> Unit) {
    val labels = tabLabels(barLabelRoom(LocalConfiguration.current.screenWidthDp.dp, HomeTab.entries.size))
    NavigationBar(containerColor = TrainerColors.Surface, contentColor = TrainerColors.Text) {
        HomeTab.entries.forEach { tab ->
            val on = tab == selected
            NavigationBarItem(
                selected = on,
                onClick = { if (!on) onSelect(HomeNav.tabTap(tab).tab) },
                icon = { TabIcon(tab, on) },
                label = { TabLabel(tab, on, labels) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = TrainerColors.Text, selectedTextColor = TrainerColors.Text, indicatorColor = TrainerColors.SurfaceHigh,
                    unselectedIconColor = TrainerColors.TextMuted, unselectedTextColor = TrainerColors.TextMuted,
                ),
            )
        }
    }
}

/** The same four destinations as a Material 3 rail, for landscape. */
@Composable
private fun HomeNavRail(selected: HomeTab, onSelect: (HomeTab) -> Unit) {
    val labels = tabLabels(railLabelRoom())
    // Measured with every label shown; when that is taller than the room, only the selected item keeps its label.
    val fontScale = LocalDensity.current.fontScale
    var fullPx by remember(fontScale) { mutableIntStateOf(0) }
    var roomPx by remember { mutableIntStateOf(0) }
    val hide = railHidesLabels(fullPx, roomPx)
    // Still scrolls, in case even that is taller than a landscape screen.
    Box(
        Modifier.fillMaxHeight().background(TrainerColors.Surface).onSizeChanged { roomPx = it.height }
            .verticalScroll(rememberScrollState()),
    ) {
        NavigationRail(
            Modifier.onSizeChanged { if (!hide) fullPx = it.height },
            containerColor = TrainerColors.Surface, contentColor = TrainerColors.Text, windowInsets = WindowInsets(0),
        ) {
            HomeTab.entries.forEach { tab ->
                val on = tab == selected
                NavigationRailItem(
                    selected = on,
                    onClick = { if (!on) onSelect(HomeNav.tabTap(tab).tab) },
                    icon = { TabIcon(tab, on, named = hide && !on) },
                    // No label slot at all when hidden, so the item shrinks to its icon height.
                    label = if (hide && !on) null else { { TabLabel(tab, on, labels, Modifier.padding(horizontal = 4.dp)) } },
                    colors = NavigationRailItemDefaults.colors(
                        selectedIconColor = TrainerColors.Text, selectedTextColor = TrainerColors.Text, indicatorColor = TrainerColors.SurfaceHigh,
                        unselectedIconColor = TrainerColors.TextMuted, unselectedTextColor = TrainerColors.TextMuted,
                    ),
                )
            }
        }
    }
}

/** [named]: the label is hidden, so the icon carries the tab's name for TalkBack. */
@Composable
private fun TabIcon(tab: HomeTab, on: Boolean, named: Boolean = false) = Icon(
    if (on) tab.icon.first else tab.icon.second,
    contentDescription = if (named) stringResource(tab.label) else null,
)

/** The one style and line mode shared by all four labels. */
private class TabLabels(val style: TextStyle, val twoLines: Boolean)

/**
 * Full size on one line while every whole label fits [room] (measured, bold as when selected). Otherwise all four
 * go to two lines, shrunk only as far as the longest single word needs, so no word is ever broken (D23).
 */
@Composable
private fun tabLabels(room: Dp): TabLabels {
    val base = MaterialTheme.typography.labelMedium
    val bold = base.copy(fontWeight = FontWeight.Bold)
    val names = HomeTab.entries.map { stringResource(it.label) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val widths = remember(names, bold, density.density, density.fontScale) {
        names.map { measurer.measure(it, bold, softWrap = false, maxLines = 1).size.width }
    }
    if (!tabLabelsNeedTwoLines(widths, with(density) { room.toPx() })) return TabLabels(base, false)
    return TabLabels(fitWords(names.joinToString(" "), bold, room).copy(fontWeight = null), true)
}

/**
 * A bar label's room: Material 3's internal 8dp side padding and 8dp item gaps (BOM 2024.12.01, not public API),
 * less 6dp (a label gets about 4dp less than its item, measured, plus 2dp slack). Re-measure after a BOM bump.
 */
internal fun barLabelRoom(screenWidth: Dp, items: Int): Dp = (screenWidth - 16.dp - 8.dp * (items - 1)) / items - 6.dp

/** A rail label's room: the 80dp item, our 4dp padding each side, and 2dp slack for rounding (D23 part three). */
internal fun railLabelRoom(): Dp = 80.dp - 8.dp - 2.dp

/** True when any label, on one line, is wider than its item's room: then every label gets two lines. */
internal fun tabLabelsNeedTwoLines(labelWidthsPx: List<Int>, roomPx: Float): Boolean =
    roomPx > 0f && labelWidthsPx.any { it > roomPx }

/** True when the rail with every label shown ([fullPx]) is taller than its room: then only the selected keeps one. */
internal fun railHidesLabels(fullPx: Int, roomPx: Int): Boolean = fullPx > 0 && roomPx > 0 && fullPx > roomPx

@Composable
private fun TabLabel(tab: HomeTab, on: Boolean, labels: TabLabels, modifier: Modifier = Modifier) {
    val two = labels.twoLines
    Text(
        stringResource(tab.label), modifier, style = labels.style,
        fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, textAlign = TextAlign.Center,
        // Two lines tall for every label when one needs them, so the icons line up.
        maxLines = if (two) 2 else 1, minLines = if (two) 2 else 1, softWrap = two,
    )
}

@get:StringRes
private val HomeTab.label: Int get() = when (this) {
    HomeTab.PROGRESS -> R.string.home_tab_progress
    HomeTab.EXERCISES -> R.string.home_tab_exercises
    HomeTab.WENT -> R.string.home_tab_went
    HomeTab.SETTINGS -> R.string.home_settings
}

/** Filled (selected) and outlined icons. */
private val HomeTab.icon: Pair<ImageVector, ImageVector> get() = when (this) {
    HomeTab.PROGRESS -> Icons.Filled.Map to Icons.Outlined.Map
    HomeTab.EXERCISES -> Icons.Filled.FitnessCenter to Icons.Outlined.FitnessCenter
    HomeTab.WENT -> Icons.Filled.Mood to Icons.Outlined.Mood
    HomeTab.SETTINGS -> Icons.Filled.Settings to Icons.Outlined.Settings
}

/** Short weekday, day and month in the phone's locale, like the page's toLocaleDateString. */
@Composable
internal fun rememberDayFormat(): (LocalDate) -> String {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    return remember(locale) {
        val f = DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "EEEdMMM"), locale)
        val g: (LocalDate) -> String = { it.format(f) }
        g
    }
}
