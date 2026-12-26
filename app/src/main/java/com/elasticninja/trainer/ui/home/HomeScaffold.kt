package com.elasticninja.trainer.ui.home

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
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
 */
@Composable
internal fun HomeScaffold(
    tab: HomeTab,
    onTab: (HomeTab) -> Unit,
    ready: Boolean,
    snackbar: SnackbarHostState,
    panels: @Composable () -> Unit,
    content: @Composable BoxScope.(bottom: Dp) -> Unit,
) {
    BackHandler(enabled = ready && HomeNav.back(tab) != null) { HomeNav.back(tab)?.let(onTab) }
    val config = LocalConfiguration.current
    val rail = config.screenWidthDp > config.screenHeightDp
    var panelPx by remember { mutableIntStateOf(0) }
    val bottom = with(LocalDensity.current) { panelPx.toDp() } + 16.dp
    Scaffold(containerColor = TrainerColors.Background, bottomBar = { if (ready && !rail) HomeNavBar(tab, onTab) }) { pad ->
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
    initialPage: Int = -1,
) {
    val advice = dayAdviceLines(ui.safety.copy, ui.state, ui.selectedDay)
    DayStopAnnouncer(advice, ui.selectedDay.index)
    val holder = rememberSaveableStateHolder()
    // The preview's first page applies until a day is opened afresh (then it opens at the first unticked item).
    var firstPage by rememberSaveable { mutableIntStateOf(initialPage) }
    val go: (NavMove?) -> Unit = { move ->
        if (move != null) {
            // Exercises is not composed while another tab shows, so its saved scroll can be dropped here.
            if (move.freshExercises && tab != HomeTab.EXERCISES) { holder.removeState(HomeTab.EXERCISES.name); firstPage = -1 }
            onTab(move.tab)
        }
    }
    // The tab last shown, saved: rotation or a process restore composes the same tab again, which is not an entry.
    var shown by rememberSaveable { mutableStateOf(tab.name) }
    LaunchedEffect(tab) {
        val last = HomeTab.from(shown)
        shown = tab.name
        HomeNav.enterWent(last, tab, ui.programme, ui.selectedDay.index, HomeNav.calendarToday(ui.programme, ui.state, ui.today))?.let {
            vm.selectDay(it)
            holder.removeState(HomeTab.EXERCISES.name) // a new day: Exercises opens at its top, as after a map tap
            firstPage = -1
        }
    }
    holder.SaveableStateProvider(tab.name) {
        when (tab) {
            HomeTab.PROGRESS -> ProgressTab(
                ui, vm, dayRunActive, bottom,
                onOpenDay = { day -> go(HomeNav.trailTap(day, vm::selectDay)) },
                onOpenToday = { go(HomeNav.openToday(ui.programme, ui.state, ui.today, vm::selectDay)) },
            )
            HomeTab.EXERCISES -> ExercisesTab(ui, vm, advice, scope, onStartTimer, bottom, onLogWent = { go(NavMove(HomeTab.WENT)) }, initialPage = firstPage)
            HomeTab.WENT -> HowItWentTab(ui, vm, advice, snackbar, bottom)
            HomeTab.SETTINGS -> SettingsTab(ui, vm, snackbar, scope, onSelectionChanged, bottom)
        }
    }
}

/** Material 3 bar: icon plus label; the selected tab has a filled icon, a bold label and the indicator. */
@Composable
private fun HomeNavBar(selected: HomeTab, onSelect: (HomeTab) -> Unit) {
    val style = tabLabelStyle((LocalConfiguration.current.screenWidthDp.dp - 16.dp) / HomeTab.entries.size - 12.dp)
    NavigationBar(containerColor = TrainerColors.Surface, contentColor = TrainerColors.Text) {
        HomeTab.entries.forEach { tab ->
            val on = tab == selected
            NavigationBarItem(
                selected = on,
                onClick = { if (!on) onSelect(HomeNav.tabTap(tab).tab) },
                icon = { TabIcon(tab, on) },
                label = { TabLabel(tab, on, style) },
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
    val style = tabLabelStyle(80.dp)
    // Scrolls at large fonts, where four items can be taller than a landscape screen.
    Box(Modifier.fillMaxHeight().background(TrainerColors.Surface).verticalScroll(rememberScrollState())) {
        NavigationRail(containerColor = TrainerColors.Surface, contentColor = TrainerColors.Text, windowInsets = WindowInsets(0)) {
            HomeTab.entries.forEach { tab ->
                val on = tab == selected
                NavigationRailItem(
                    selected = on,
                    onClick = { if (!on) onSelect(HomeNav.tabTap(tab).tab) },
                    icon = { TabIcon(tab, on) },
                    label = { TabLabel(tab, on, style, Modifier.padding(horizontal = 4.dp)) },
                    colors = NavigationRailItemDefaults.colors(
                        selectedIconColor = TrainerColors.Text, selectedTextColor = TrainerColors.Text, indicatorColor = TrainerColors.SurfaceHigh,
                        unselectedIconColor = TrainerColors.TextMuted, unselectedTextColor = TrainerColors.TextMuted,
                    ),
                )
            }
        }
    }
}

@Composable
private fun TabIcon(tab: HomeTab, on: Boolean) = Icon(if (on) tab.icon.first else tab.icon.second, contentDescription = null)

/**
 * One label size for all four: full size on one line normally; from font scale 1.5 up to two lines, shrunk only
 * as far as the longest single word needs to fit its item, so no word is ever broken.
 */
@Composable
private fun tabLabelStyle(room: Dp): TextStyle {
    val base = MaterialTheme.typography.labelMedium
    if (LocalDensity.current.fontScale < 1.5f) return base
    val labels = HomeTab.entries.map { stringResource(it.label) }.joinToString(" ")
    return fitWords(labels, base.copy(fontWeight = FontWeight.Bold), room)
        .copy(fontWeight = null)
}

@Composable
private fun TabLabel(tab: HomeTab, on: Boolean, style: TextStyle, modifier: Modifier = Modifier) {
    val large = LocalDensity.current.fontScale >= 1.5f
    Text(
        stringResource(tab.label), modifier, style = style,
        fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, textAlign = TextAlign.Center,
        // Two lines tall for every label at large fonts, so the icons line up when one wraps.
        maxLines = if (large) 2 else 1, minLines = if (large) 2 else 1, softWrap = large,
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
