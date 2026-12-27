package com.elasticninja.trainer.ui.home

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.pluralStringResource
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.timer.TimerService
import kotlinx.coroutines.delay
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.ui.components.DiagramMotion
import com.elasticninja.trainer.ui.components.FigureMotion
import com.elasticninja.trainer.ui.components.diagramFor
import com.elasticninja.trainer.ui.components.fitWords
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType
import com.elasticninja.trainer.ui.theme.WeekMarker
import com.elasticninja.trainer.ui.theme.WeekStyle
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Exercises (D24, D25): week tabs (a week stepper at large fonts), day strip, "Back to today", day head with Home/Gym,
 * "Run whole day" and the stop advice, then the pager indicator and one page per exercise with a summary page last.
 * Dragging a page up first scrolls the head away, so the indicator ends up pinned over the page. [advice] is worked
 * out (and announced) by the tab host. [bottom] is the room left for an open timer. [onLogWent] opens How it went.
 * [initialPage] (debug preview) opens that page of the first day shown.
 */
@OptIn(ExperimentalFoundationApi::class) // BringIntoViewRequester
@Composable
internal fun ExercisesTab(
    ui: HomeUi, vm: HomeViewModel, advice: List<PainAdviceLine>, scope: CoroutineScope, onStartTimer: (Int) -> Unit, bottom: Dp,
    onLogWent: () -> Unit, initialPage: Int = -1, focusDay: Boolean = false, onDayFocused: () -> Unit = {},
) {
    val fmt = rememberDayFormat()
    val weekColor = WeekStyle.forWeek(ui.weekIndex + 1).color
    val stopActive = advice.any { it.stop }
    val overrides by vm.timingOverrides.collectAsStateWithLifecycle()
    val timer by TimerHub.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val tickedTag by vm.tickedTimerTag.collectAsStateWithLifecycle()
    val run = remember(ui.programme, ui.selectedDay, ui.mode, overrides) { DayRun.estimate(ui.programme, ui.selectedDay, ui.mode, overrides) }
    val itemMs = remember(ui.programme, ui.selectedDay, ui.mode, overrides) { ExercisePager.itemMs(ui.programme, ui.selectedDay, ui.mode, overrides) }
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    val large = LocalDensity.current.fontScale >= 1.5f
    val calendarToday = HomeNav.calendarToday(ui.programme, ui.state, ui.today)
    val day = ui.selectedDay.index
    val positions = ui.items.map { it.position }
    val ticked = ui.items.map { it.ticked }
    val names = ui.items.map { it.text?.name ?: it.item.exerciseKey }
    val pageList = ExercisePager.pages(day, positions)
    val counts = ExercisePager.counts(ticked, itemMs)
    // The page each day was left on, by programme and day, kept across rotation and tab changes (dropped when a day
    // is opened afresh).
    val pageKey = "${ui.programme.id}:$day"
    val pages = rememberSaveable(saver = PageMapSaver) { mutableStateMapOf<String, Int>().apply { if (initialPage >= 0) put(pageKey, initialPage) } }
    val outer = rememberScrollState()
    val adviceFocus = remember { FocusRequester() }
    val titleFocus = remember { DayFocus() }
    // A day opened afresh (Progress' button, a map tap): focus, and TalkBack, go to its title, not the week tabs.
    LaunchedEffect(focusDay) { if (focusDay) { awaitDayFocus(titleFocus); onDayFocused() } }
    val adviceView = remember { BringIntoViewRequester() }
    val showAdvice: () -> Unit = {
        scope.launch {
            outer.animateScrollTo(0)
            adviceView.bringIntoView()
            // Moves focus, and TalkBack with it, to the advice; it can only fail if the advice just went away.
            runCatching { adviceFocus.requestFocus() }
        }
    }
    // A page dragged up scrolls the head away first, then its own content.
    val collapse = remember(outer) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y >= 0f) return Offset.Zero
                return Offset(0f, -outer.dispatchRawDelta(-available.y))
            }
        }
    }
    val t = timer
    val chain = t?.snapshot?.chain
    val ref = t?.let { vm.timerItem(it.tag) }
    val runHere = chain != null && ref != null && ref.position == null && ref.dayIndex == day
    // The card whose own timer is open on this day moves its figure with it (D26); a finished run goes back to still.
    val cardPos = ref?.position?.takeIf { ref.dayIndex == day && ref.programmeId == ui.programme.id }
    val cardMotion = if (t == null || cardPos == null || t.snapshot.finished) null else {
        val frames = ui.items.getOrNull(cardPos)?.exercise?.diagramKey?.let { diagramFor(ui.loaded.poses, it, ui.mode) }?.size ?: 0
        cardPos to FigureMotion.from(t.snapshot, frames)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewport = maxHeight
        var headPx by remember { mutableIntStateOf(0) }
        val headDp = with(LocalDensity.current) { headPx.toDp() }
        Column(Modifier.fillMaxSize().verticalScroll(outer)) {
            Box(Modifier.padding(top = 8.dp)) { if (large) WeekStepper(ui, vm::weekTap) else WeekTabs(ui, vm::weekTap) }
            Column(
                Modifier.fillMaxWidth().background(TrainerColors.Surface).padding(top = 16.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(weekHead(ui), Modifier.padding(horizontal = 14.dp), style = MaterialTheme.typography.bodyLarge)
                DayStrip(ui, weekColor, vm::selectDay)
                if (calendarToday != null && calendarToday.index != ui.selectedDay.index) OutlinedButton(
                    onClick = { vm.selectDay(calendarToday.index) },
                    modifier = Modifier.padding(horizontal = 14.dp).heightIn(min = 48.dp),
                    border = BorderStroke(1.dp, TrainerColors.Text),
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = TrainerColors.Text, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.home_back_to_today), color = TrainerColors.Text, style = MaterialTheme.typography.titleMedium)
                }
                DayHead(ui, fmt, vm::toggleMode, Modifier.padding(horizontal = 14.dp), titleFocus)
                // Advice stays above the pager, never inside a page, and above the run note that points to it; its height changes animate.
                PainAdviceSlot(advice, Modifier.padding(horizontal = 14.dp).animateContentSize(),
                    stopModifier = Modifier.bringIntoViewRequester(adviceView).focusRequester(adviceFocus).focusable())
                // Hidden for a done day; while stop advice shows a note takes its place (D22). DAY_RUN starts the run.
                if (DayRun.shows(ui.selectedDay, ui.dayDone) && run != null) {
                    if (stopActive) DayRunOffNote(Modifier.padding(horizontal = 14.dp))
                    else DayRunButton(run.count, run.minutes, { onStartTimer(DAY_RUN) }, Modifier.padding(horizontal = 14.dp),
                        again = ExercisePager.runAgain(DayRun.positions(ui.selectedDay), ticked))
                }
            }
            key(pageKey) {
                val pager = rememberPagerState(initialPage = ExercisePager.start(pages[pageKey], ticked)) { pageList.size }
                LaunchedEffect(pager) { snapshotFlow { pager.settledPage }.collect { pages[pageKey] = it } }
                val focusers = remember(pageList.size) { List(pageList.size) { FocusRequester() } }
                // The page an auto-advance went to: it is not spoken; focus moves to the page instead (D25).
                var autoPage by remember { mutableIntStateOf(-1) }
                LaunchedEffect(pager.settledPage) { if (pager.settledPage != autoPage) autoPage = -1 }
                // A single card's timer that ticked its item moves on to the next unticked one, once per run, and only
                // while that item's page is still shown.
                var handled by rememberSaveable { mutableStateOf(tickedTag) }
                LaunchedEffect(tickedTag) {
                    val tag = tickedTag ?: return@LaunchedEffect
                    val target = ExercisePager.advanceAfterTimer(tag, handled, vm.timerItem(tag), day, positions, ticked, pager.currentPage)
                    handled = tag
                    if (target != null) {
                        autoPage = target
                        pager.animateScrollToPage(target)
                        // Close the finished panel, so the only filled button is the shown page's; the tick stays.
                        val shown = TimerHub.state.value
                        if (ExercisePager.closeAfterAdvance(tag, shown?.tag, shown?.snapshot?.finished == true)) TimerService.close(context)
                        runCatching { focusers[target].requestFocus() }
                    }
                }
                // A whole-day run on this day: the pager follows its exercise, then shows the summary at the end.
                val follow = if (runHere) ExercisePager.followRun(positions, chain!!.position, t!!.snapshot.finished) else null
                LaunchedEffect(follow) { if (follow != null && follow != pager.currentPage) pager.animateScrollToPage(follow) }
                PagerIndicator(
                    names, ticked, counts, page = pager.currentPage, settled = pager.settledPage,
                    live = !runHere && pager.settledPage != autoPage, showMinutes = !runHere, compact = viewport < 480.dp,
                    onGo = { scope.launch { pager.animateScrollToPage(it) } },
                    modifier = Modifier.onSizeChanged { headPx = it.height },
                )
                HorizontalPager(
                    pager,
                    // At least 40% of the screen, so a tall head at large fonts still leaves a page to read.
                    Modifier.fillMaxWidth().height((viewport - headDp).coerceAtLeast(viewport * 0.4f)).nestedScroll(collapse),
                    // The next card peeks in at the right edge, a hint that the pages swipe; none after the summary.
                    contentPadding = PaddingValues(end = if (pager.currentPage >= pageList.size - 1) 0.dp else 24.dp),
                    pageSpacing = 8.dp,
                    key = { pageList.getOrNull(it)?.key ?: "page-$it" },
                    verticalAlignment = Alignment.Top,
                ) { page ->
                    Column(
                        // A faint outline, so the peeking sliver reads as a card.
                        Modifier.fillMaxSize().focusRequester(focusers[page]).background(TrainerColors.Surface)
                            .border(1.dp, TrainerColors.Outline.copy(alpha = 0.35f))
                            .verticalScroll(rememberScrollState()).padding(bottom = bottom),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // The advice itself is above the pager; each page says so while it says stop.
                        if (stopActive) StopAdviceNotice(onShow = showAdvice, Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
                        when (val p = pageList.getOrNull(page)) {
                            is ExercisePage.Card -> ui.items.getOrNull(p.position)?.let { item ->
                                ItemCard(ui, item, weekColor, onTick = { vm.setTick(item.position, it) }, onEdit = vm::edit, stopActive = stopActive,
                                    onStartTimer = { onStartTimer(item.position) }, wide = wide,
                                    motion = cardMotion?.takeIf { it.first == item.position }?.second)
                            }
                            is ExercisePage.Summary -> {
                                val first = ticked.indexOfFirst { !it }
                                SummaryPage(ui.dayDone, names.filterIndexed { i, _ -> !ticked[i] }, names.getOrNull(first),
                                    onBack = { scope.launch { pager.animateScrollToPage(first) } }, vm::toggleDayDone, onLogWent)
                            }
                            null -> Unit
                        }
                    }
                }
            }
        }
    }
}

/** The pages remembered per programme and day, saved as a flat list of key, page pairs. */
private val PageMapSaver = listSaver<SnapshotStateMap<String, Int>, Any>(
    save = { m -> m.flatMap { listOf(it.key, it.value) } },
    restore = { l -> mutableStateMapOf<String, Int>().apply { l.chunked(2).forEach { (k, v) -> put(k as String, v as Int) } } },
)

/** The summary page's name in the indicator; the post-run routine says "Routine summary" (D40). */
internal data class PagerWords(
    @StringRes val summary: Int = R.string.pager_summary,
    @StringRes val announceSummary: Int = R.string.pager_announce_summary,
    @StringRes val toSummary: Int = R.string.pager_to_summary,
)

/**
 * "Exercise 3 of 6", "2 done · 4 left", "About 12 min to go" between 56dp previous and next buttons, then one segment
 * per exercise (filled once ticked, taller and outlined for the one shown; a tap jumps there while each is 48dp wide
 * and there are at most 6). The text is one polite live region that speaks once when a page settles, not when a tick
 * changes the counts, and not while [live] is off (a day run, whose panel speaks, D23, or an auto-advance).
 * [showMinutes] is off during a day run, whose panel owns the time.
 */
@Composable
internal fun PagerIndicator(
    names: List<String>, ticked: List<Boolean>, counts: PagerCounts, page: Int, settled: Int, live: Boolean, showMinutes: Boolean,
    compact: Boolean, onGo: (Int) -> Unit, modifier: Modifier, words: PagerWords = PagerWords(),
) {
    val n = names.size
    val summary = page >= n
    val place = if (summary) stringResource(words.summary) else stringResource(R.string.pager_place, page + 1, n)
    val left = if (counts.left == 0 && n > 0) stringResource(R.string.pager_all_done, n) else stringResource(R.string.pager_counts, counts.done, counts.left)
    val mins = counts.minutesLeft.takeIf { showMinutes && it > 0 }
    val minutes = mins?.let { stringResource(R.string.pager_minutes_left, it) }
    val announce = (if (settled >= n) stringResource(words.announceSummary)
        else stringResource(R.string.pager_announce_place, settled + 1, n, names[settled])) + " " +
        stringResource(R.string.pager_announce_counts, counts.done, counts.left) +
        (mins?.let { pluralStringResource(R.plurals.pager_announce_minutes, it, it) } ?: "")
    // Live only just after a page settles, so a tick on the same page does not speak the counts again.
    var quiet by remember { mutableIntStateOf(settled) }
    LaunchedEffect(settled) { delay(1_500); quiet = settled }
    val speaks = live && quiet != settled
    Column(
        modifier.fillMaxWidth().background(TrainerColors.Surface).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        HorizontalDivider(color = TrainerColors.Track)
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onGo(page - 1) }, enabled = page > 0, modifier = Modifier.size(56.dp)) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = stringResource(R.string.pager_prev), Modifier.size(36.dp))
            }
            Column(
                Modifier.weight(1f).clearAndSetSemantics {
                    contentDescription = announce
                    if (speaks) liveRegion = LiveRegionMode.Polite
                },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Landscape (a short screen) runs the three on one line, wrapping when it must.
                if (compact) Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Black)) { append(place) }
                        // The rest in the regular sans: the condensed family is bold whatever the weight.
                        withStyle(SpanStyle(fontFamily = FontFamily.Default, fontWeight = FontWeight.Normal)) {
                            listOfNotNull(left, minutes).forEach { append("  ·  "); append(it) }
                        }
                    },
                    style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
                )
                else {
                    Text(place, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black, textAlign = TextAlign.Center)
                    Text(left, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    minutes?.let { Text(it, style = MaterialTheme.typography.titleLarge, color = TrainerColors.Text, textAlign = TextAlign.Center) }
                }
            }
            val nextLabel = stringResource(if (page == n - 1) words.toSummary else R.string.pager_next)
            IconButton(onClick = { onGo(page + 1) }, enabled = page < n, modifier = Modifier.size(56.dp)) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = nextLabel, Modifier.size(36.dp))
            }
        }
        if (n > 0) BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
            // Tap targets only while each segment is 48dp wide and there are at most 6; otherwise the bar is a picture
            // and swipe or previous/next move between pages.
            val tappable = n <= 6 && (maxWidth - 4.dp * (n - 1)) / n >= 48.dp
            Row(
                Modifier.fillMaxWidth().then(if (tappable) Modifier.selectableGroup() else Modifier.clearAndSetSemantics { }),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                names.forEachIndexed { i, name ->
                    val current = i == page
                    val label = stringResource(R.string.pager_segment, i + 1, name) + (if (ticked[i]) stringResource(R.string.pager_segment_done) else "")
                    val shape = RoundedCornerShape(6.dp)
                    Box(
                        Modifier.weight(1f).heightIn(min = if (tappable) 48.dp else 24.dp).then(
                            if (tappable) Modifier.selectable(selected = current, role = Role.Tab) { onGo(i) }
                                .clearAndSetSemantics { contentDescription = label; selected = current }
                            else Modifier,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.fillMaxWidth().height(if (current) 22.dp else 12.dp)
                                .then(if (ticked[i]) Modifier.background(TrainerColors.Done, shape) else Modifier.border(1.5.dp, TrainerColors.Outline, shape))
                                .then(if (current) Modifier.border(3.dp, TrainerColors.Text, shape) else Modifier),
                        )
                    }
                }
            }
        }
    }
}

/**
 * The page after the last exercise: what is still to do, then the buttons. While items are left (and the day is not
 * done) the filled one goes back to the first unticked exercise and Mark day as done is outlined; otherwise Mark day
 * as done (or the done state) as before, with Log how it went.
 */
@Composable
private fun SummaryPage(
    done: Boolean, leftNames: List<String>, firstLeft: String?, onBack: () -> Unit, onToggle: () -> Unit, onLogWent: () -> Unit,
) {
    // Done, left and the minutes are in the indicator above, which reads "Day summary" here.
    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (leftNames.isNotEmpty()) Text(stringResource(R.string.pager_summary_left, leftNames.joinToString(", ")), style = MaterialTheme.typography.titleLarge)
        if (!done && firstLeft != null) {
            Button(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.pager_back_to, firstLeft)) }
            OutlinedButton(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_mark_done)) }
            OutlinedButton(onClick = onLogWent, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_log_went)) }
        } else DoneSection(done, onToggle, onLogWent)
    }
}

private fun weekHead(ui: HomeUi) = buildAnnotatedString {
    if (ui.week.name.isNotBlank()) {
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(ui.week.name); append('.') }
        if (ui.week.text.isNotBlank()) append(' ')
    }
    append(ui.week.text)
}

/** Four tabs. The selected one has a filled marker, a heavier label and a bar on top, so it reads without colour. */
@Composable
private fun WeekTabs(ui: HomeUi, onTap: (Int) -> Unit) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    // The label shrinks only as far as needed for its longest word to fit, so it never breaks mid-word (D23).
    val n = ui.weeks.size.coerceAtLeast(1)
    val inner = (maxWidth - 16.dp - 6.dp * (n - 1)) / n - 20.dp
    val labelStyle = fitWords(stringResource(R.string.home_week, ui.weeks.size), MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black), inner)
    // Equal heights, so the selected tab always meets the sheet below.
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(horizontal = 8.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ui.weeks.forEach { tab ->
            val label = stringResource(R.string.home_week_label, tab.number, ui.weeks.size) +
                if (tab.done) stringResource(R.string.home_week_done_label) else ""
            Column(
                Modifier.weight(1f).fillMaxHeight().heightIn(min = 64.dp)
                    .background(if (tab.selected) TrainerColors.Surface else TrainerColors.SurfaceHigh, RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                    .selectable(selected = tab.selected, role = Role.Tab) { onTap(tab.index) }
                    .clearAndSetSemantics { contentDescription = label; selected = tab.selected },
            ) {
                Box(Modifier.fillMaxWidth().height(3.dp).background(if (tab.selected) TrainerColors.Text else Color.Transparent))
                Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    WeekMarker(tab.number, filled = tab.selected, size = 18.dp)
                    Text(stringResource(R.string.home_week, tab.number), style = labelStyle,
                        fontWeight = if (tab.selected) FontWeight.Black else FontWeight.Medium)
                    if (tab.done) WeekDoneMark()
                }
            }
        }
    }
}

/** "Done ✓" under a week tab or beside the stepper's label, so a done week shows without TalkBack. */
@Composable
private fun WeekDoneMark() = Text(
    buildAnnotatedString {
        append(stringResource(R.string.home_week_done)); append(' ')
        withStyle(SpanStyle(color = TrainerColors.Done, fontWeight = FontWeight.Bold)) { append('✓') }
    },
    style = MaterialTheme.typography.labelMedium, color = TrainerColors.Text,
)

/** From font scale 1.5: "Week 1 of 4" between previous and next, in place of the four tabs (D24). */
@Composable
private fun WeekStepper(ui: HomeUi, onTap: (Int) -> Unit) {
    val n = ui.weeks.size
    val i = ui.weekIndex
    val label = stringResource(R.string.home_week_label, i + 1, n) + if (ui.weeks.getOrNull(i)?.done == true) stringResource(R.string.home_week_done_label) else ""
    Row(
        Modifier.fillMaxWidth().background(TrainerColors.Surface, RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { onTap(i - 1) }, enabled = i > 0, modifier = Modifier.size(56.dp)) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = stringResource(R.string.home_week_prev), Modifier.size(32.dp))
        }
        Column(
            Modifier.weight(1f).clearAndSetSemantics { contentDescription = label; liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                WeekMarker(i + 1, filled = true, size = 18.dp)
                Text(stringResource(R.string.home_week_label, i + 1, n), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Black)
            }
            if (ui.weeks.getOrNull(i)?.done == true) WeekDoneMark()
        }
        IconButton(onClick = { onTap(i + 1) }, enabled = i < n - 1, modifier = Modifier.size(56.dp)) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = stringResource(R.string.home_week_next), Modifier.size(32.dp))
        }
    }
}

/** Seven cells: the day number, or a tick once done. The selected cell is outlined; today has a dot and a label. */
@Composable
private fun DayStrip(ui: HomeUi, color: Color, onSelect: (Int) -> Unit) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    // With large fonts the circle grows up to the cell and its figure stays inside it; "Today" shrinks to fit (D23).
    val cell = (maxWidth - 20.dp) / 7
    val fontScale = LocalDensity.current.fontScale
    val circle = (32.dp * fontScale).coerceAtMost(cell - 10.dp).coerceAtLeast(32.dp)
    val figure = (circle.value * 0.5f / fontScale).coerceAtMost(16f).sp
    val todayStyle = fitWords(stringResource(R.string.home_today), TextStyle(fontSize = 12.sp, lineHeight = 14.sp), cell - 8.dp)
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp).selectableGroup()) {
        ui.days.forEach { d ->
            val label = stringResource(R.string.home_day_label, d.number, d.day.title) +
                (if (d.done) stringResource(R.string.home_day_done_label) else "") +
                (if (d.isToday) stringResource(R.string.home_day_today_label) else "")
            val shape = RoundedCornerShape(8.dp)
            Column(
                Modifier.weight(1f).heightIn(min = 60.dp)
                    .then(if (d.selected) Modifier.background(TrainerColors.SurfaceHigh, shape).border(2.dp, TrainerColors.Text, shape) else Modifier)
                    .selectable(selected = d.selected, role = Role.Tab) { onSelect(d.day.index) }
                    .clearAndSetSemantics { contentDescription = label; selected = d.selected }
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    Modifier.size(circle).then(if (d.done) Modifier.background(color, CircleShape) else Modifier.border(2.dp, color, CircleShape)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (d.done) "✓" else "${d.number}", fontWeight = FontWeight.Bold, fontSize = figure, lineHeight = figure * 1.2f,
                        color = if (d.done) TrainerColors.OnAccent else TrainerColors.Text, textAlign = TextAlign.Center)
                }
                if (d.isToday) {
                    Spacer(Modifier.height(3.dp))
                    Box(Modifier.size(4.dp).background(TrainerColors.Text, CircleShape))
                    Text(stringResource(R.string.home_today), style = todayStyle, color = TrainerColors.Text, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/** The day's title, then a short line ("Today · about 20 min") with Home/Gym beside it, wrapping when narrow. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DayHead(ui: HomeUi, fmt: (LocalDate) -> String, onToggleMode: () -> Unit, modifier: Modifier, titleFocus: DayFocus) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(ui.selectedDay.title, style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.dayFocus(titleFocus).semantics { heading() })
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(shortDayLine(ui, fmt), Modifier.align(Alignment.CenterVertically), color = TrainerColors.TextMuted)
            SingleChoiceSegmentedButtonRow(Modifier.align(Alignment.CenterVertically)) {
                listOf(Mode.HOME to R.string.home_mode_home, Mode.GYM to R.string.home_mode_gym).forEachIndexed { i, (m, label) ->
                    SegmentedButton(
                        selected = ui.mode == m,
                        onClick = { if (ui.mode != m) onToggleMode() },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = TrainerColors.Text, activeContentColor = Color.White,
                            inactiveContainerColor = TrainerColors.Surface, inactiveContentColor = TrainerColors.Text,
                        ),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(stringResource(label)) }
                }
            }
        }
    }
}

/** "Today · about 20 min", or the date (else "Week 1, day 5") instead of "Today"; no minutes on a day without them. */
@Composable
private fun shortDayLine(ui: HomeUi, fmt: (LocalDate) -> String): String {
    val head = when {
        ui.selectedIsToday -> stringResource(R.string.home_day_short_today)
        ui.selectedDate != null -> fmt(ui.selectedDate)
        else -> stringResource(R.string.home_day_line, ui.weekIndex + 1, ui.dayNumber)
    }
    return if (ui.selectedDay.minutes > 0) stringResource(R.string.home_day_short_minutes, head, ui.selectedDay.minutes) else head
}

/** "Today. Week 1, day 3, Wed 5 Mar", with ". About 20 minutes" when [minutes]; How it went's selector line. */
@Composable
internal fun dayLine(ui: HomeUi, fmt: (LocalDate) -> String, minutes: Boolean = true): String =
    stringResource(if (ui.selectedIsToday) R.string.home_day_line_today else R.string.home_day_line, ui.weekIndex + 1, ui.dayNumber) +
        (ui.selectedDate?.let { stringResource(R.string.home_day_line_date, fmt(it)) } ?: "") +
        (if (minutes && ui.selectedDay.minutes > 0) stringResource(R.string.home_day_line_minutes, ui.selectedDay.minutes) else "")

@Composable
private fun DoneSection(done: Boolean, onToggle: () -> Unit, onLogWent: () -> Unit) {
    if (done) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.home_day_done), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleLarge, color = TrainerColors.Done)
            OutlinedButton(onClick = onLogWent, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_log_went)) }
            OutlinedButton(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_undo)) }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_mark_done)) }
            OutlinedButton(onClick = onLogWent, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_log_went)) }
        }
    }
}

@Composable
private fun ItemCard(
    ui: HomeUi, row: ItemRow, color: Color, onTick: (Boolean) -> Unit, onEdit: ProgressEdit, stopActive: Boolean, onStartTimer: () -> Unit,
    wide: Boolean, motion: DiagramMotion? = null,
) {
    val name = row.text?.name ?: row.item.exerciseKey
    Column(Modifier.background(TrainerColors.Surface).padding(horizontal = 14.dp)) {
        HorizontalDivider(color = TrainerColors.Track)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .toggleable(value = row.ticked, role = Role.Checkbox, onValueChange = onTick)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = row.ticked, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = color))
            Spacer(Modifier.width(12.dp))
            val nameColor = if (row.ticked) TrainerColors.TextMuted else TrainerColors.Text
            val doseStyle = TrainerType.Stat.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize)
            // From font scale 1.5 the dose goes under the name, so long names never break mid-word.
            if (LocalDensity.current.fontScale >= 1.5f) {
                Column(Modifier.weight(1f)) {
                    Text(name, fontWeight = FontWeight.Bold, color = nameColor)
                    Text(row.item.dose, style = doseStyle)
                }
            } else {
                Text(name, Modifier.weight(1f), fontWeight = FontWeight.Bold, color = nameColor)
                Text(row.item.dose.replaceFirst(", ", "\n"), style = doseStyle, textAlign = TextAlign.End, modifier = Modifier.padding(start = 8.dp))
            }
        }
        if (row.exercise != null) {
            val details: @Composable () -> Unit = {
                DayCardDetailsSlot(ui.programme, ui.selectedDay, row.position, row.item, row.exercise, ui.mode, ui.state,
                    onEdit = onEdit, onStartTimer = onStartTimer, stopActive = stopActive)
            }
            val hasDiagram = row.exercise.diagramKey?.let { diagramFor(ui.loaded.poses, it, ui.mode) } != null
            // From 600dp wide (landscape, tablets) the diagram sits left and the tip, action and sheet right (D23).
            if (wide && hasDiagram) {
                Row(Modifier.padding(start = 48.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Box(Modifier.weight(1f)) { DiagramSlot(row.exercise.diagramKey!!, ui.mode, ui.loaded.poses, name, motion = motion) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) { details() }
                }
            } else {
                Column(Modifier.padding(start = 48.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.exercise.diagramKey?.let { DiagramSlot(it, ui.mode, ui.loaded.poses, name, motion = motion) }
                    details()
                }
            }
        }
    }
}
