package com.elasticninja.trainer.ui.home

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import com.elasticninja.trainer.ui.components.diagramFor
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.timer.NotificationPermission
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.timer.TimerService
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType
import com.elasticninja.trainer.ui.theme.WeekMarker
import com.elasticninja.trainer.ui.theme.WeekStyle
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * The v2 home: header, week tabs, day strip and the selected day's items (layout from the designer page).
 * [onSelectionChanged] asks the app to pick the start screen again (the selection is no longer this programme).
 */
@Composable
fun HomeScreen(vm: HomeViewModel, onSelectionChanged: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val timer by TimerHub.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LifecycleResumeEffect(vm) { vm.onResume(); onPauseOrDispose { } }
    val context = LocalContext.current
    // The lock-screen notice is offered once (remembered in user.json); the timer runs either way.
    val noticeAsked by vm.timerNoticeAsked.collectAsStateWithLifecycle()
    val tickedTag by vm.tickedTimerTag.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val keepOn by vm.keepScreenOn.collectAsStateWithLifecycle()
    val go: (Int) -> Unit = { position ->
        if (position == DAY_RUN) vm.startDayRun { r -> TimerService.start(context, r.title, r.core(), r.programmeId, r.tag, r.record) }
        else vm.startTimer(position) { r -> TimerService.start(context, r.title, r.core(), r.programmeId, r.tag, r.record) }
    }
    // The item waiting on the lock-screen notice; the timer starts only once the notice (and any request) returns.
    var noticeFor by rememberSaveable { mutableStateOf<Int?>(null) }
    // The sheet hides once Allow is tapped; [noticeFor] stays for the permission callback.
    var noticeVisible by rememberSaveable { mutableStateOf(false) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        noticeFor?.let(go); noticeFor = null
    }
    val startTimer: (Int) -> Unit = { position ->
        if (!noticeAsked && NotificationPermission.shouldRequest(context)) { noticeFor = position; noticeVisible = true } else go(position)
    }

    val ready = (state as? HomeState.Ready)?.ui
    val failed = stringResource(R.string.home_save_failed)
    val retry = stringResource(R.string.home_retry)
    val dropped = stringResource(R.string.home_change_dropped)
    LaunchedEffect(ready?.dropped) {
        if ((ready?.dropped ?: 0) > 0) snackbar.showSnackbar(dropped, withDismissAction = true, duration = SnackbarDuration.Long)
    }
    LaunchedEffect(ready?.failures) {
        if (ready?.unsaved == true && ready.failures > 0) {
            val r = snackbar.showSnackbar(failed, actionLabel = retry, withDismissAction = true, duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) vm.retrySave()
        }
    }

    noticeFor?.takeIf { noticeVisible }?.let { position ->
        TimerNoticeSheet(
            onAllow = { vm.markTimerNoticeAsked(); noticeVisible = false; notifications.launch(NotificationPermission.PERMISSION) },
            onNotNow = { vm.markTimerNoticeAsked(); noticeVisible = false; noticeFor = null; go(position) },
        )
    }

    // A test save that finished, even after a rotation: close the timer and confirm it.
    val testSave by vm.testSave.collectAsStateWithLifecycle()
    val appContext = context.applicationContext
    LaunchedEffect(testSave) {
        val seconds = testSave.savedSeconds ?: return@LaunchedEffect
        if (timer?.tag == testSave.tag) TimerService.close(appContext)
        val saved = appContext.resources.getQuantityString(R.plurals.home_timer_saved, seconds, seconds)
        // The screen's scope, since consuming the result restarts this effect.
        scope.launch { snackbar.showSnackbar(saved, withDismissAction = true, duration = SnackbarDuration.Long) }
        vm.consumeTestSaved()
    }

    Scaffold(containerColor = TrainerColors.Background) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when (val s = state) {
                HomeState.Loading -> {
                    val label = stringResource(R.string.home_loading)
                    CircularProgressIndicator(Modifier.align(Alignment.Center).semantics { contentDescription = label }, color = TrainerColors.Accent)
                }
                HomeState.NotDesigner -> LaunchedEffect(Unit) { onSelectionChanged() }
                HomeState.Empty -> Text(stringResource(R.string.home_empty), Modifier.align(Alignment.Center).padding(24.dp),
                    style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                HomeState.Unreadable -> Column(
                    Modifier.align(Alignment.Center).padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(stringResource(R.string.home_unreadable), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                    Button(onClick = vm::tryAgain, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_try_again)) }
                }
                is HomeState.Ready -> HomeContent(s.ui, vm, onSelectionChanged, snackbar, scope, startTimer, dayRunActive = timer?.snapshot?.chain != null)
            }
            // The snackbar sits above the timer panel, so neither hides the other.
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                SnackbarHost(snackbar)
                TimerPanelSlot(
                    timer, Modifier.padding(12.dp), keepScreenOn = keepOn,
                    tickedOff = timer?.tag?.let { it.isNotEmpty() && it == tickedTag } == true,
                    saveState = testSave,
                    onSaveTest = { seconds -> vm.saveTimerTest(seconds) },
                )
            }
        }
    }
}

/** The start key for "Run whole day" (D22); card items use their position (0 and up). */
private const val DAY_RUN = -1

/** Asked once before the first timer: the notification lets the timer be paused or ended from the lock screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimerNoticeSheet(onAllow: () -> Unit, onNotNow: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onNotNow, containerColor = TrainerColors.Surface) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.home_timer_notice_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.home_timer_notice_text), style = MaterialTheme.typography.bodyLarge)
            Button(onClick = onAllow, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(stringResource(R.string.home_timer_notice_allow)) }
            OutlinedButton(onClick = onNotNow, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(stringResource(R.string.home_timer_notice_not_now)) }
        }
    }
}

@Composable
private fun HomeContent(
    ui: HomeUi, vm: HomeViewModel, onSelectionChanged: () -> Unit, snackbar: SnackbarHostState, scope: CoroutineScope,
    onStartTimer: (Int) -> Unit,
    dayRunActive: Boolean,
) {
    val fmt = rememberDayFormat()
    val weekColor = WeekStyle.forWeek(ui.weekIndex + 1).color
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    val settings by vm.settings.collectAsStateWithLifecycle()
    val choices by vm.programmes.collectAsStateWithLifecycle()
    val name = settings.name.trim()
    val title = if (name.isEmpty()) ui.programme.title else stringResource(R.string.settings_title_with_name, name, ui.programme.title)
    val focus = LocalFocusManager.current
    // Advice is worked out once; the announcer sits outside the list so it runs wherever the user is scrolled.
    val advice = dayAdviceLines(ui.safety.copy, ui.state, ui.selectedDay)
    val stopActive = advice.any { it.stop }
    DayStopAnnouncer(advice, ui.selectedDay.index)
    val listState = rememberLazyListState()
    val overrides by vm.timingOverrides.collectAsStateWithLifecycle()
    val run = remember(ui.programme, ui.selectedDay, ui.mode, overrides) { DayRun.estimate(ui.programme, ui.selectedDay, ui.mode, overrides) }
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        item(key = "header") {
            Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    val gearState = stringResource(if (settingsOpen) R.string.home_settings_open else R.string.home_settings_closed)
                    IconButton(onClick = { settingsOpen = !settingsOpen }, Modifier.size(48.dp).semantics { stateDescription = gearState }) {
                        Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.home_settings), tint = TrainerColors.Text)
                    }
                }
                Column(Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CautionBanner(choices.firstOrNull { it.selected }, R.string.settings_caution_banner_home)
                    if (ui.setAside) Text(
                        stringResource(R.string.home_set_aside),
                        Modifier.fillMaxWidth().border(2.dp, TrainerColors.Accent, RoundedCornerShape(8.dp)).padding(12.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    // Not live during a day run: the run's header is then the one thing that speaks at a change (D22, D23).
                    Text(countLine(ui, fmt), if (dayRunActive) Modifier else Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.titleMedium)
                    if (settingsOpen) CompositionLocalProvider(LocalSettingsHost provides remember(vm, snackbar, scope) { SettingsHost(vm, snackbar, scope) { settingsOpen = false } }) {
                        SettingsSlot(ui.programme, ui.state, vm::edit, onProgrammeChanged = {
                            focus.clearFocus() // a focused score cell would ignore the new programme's values
                            onSelectionChanged()
                        })
                    }
                    TrailMapSlot(ui.programme, ui.state.done, ui.selectedDay.index, onSelectDay = vm::selectDay)
                }
            }
        }
        item(key = "weeks") { WeekTabs(ui, vm::weekTap) }
        item(key = "sheet-top") {
            Column(Modifier.background(TrainerColors.Surface).padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(weekHead(ui), Modifier.padding(horizontal = 14.dp), style = MaterialTheme.typography.bodyLarge)
                DayStrip(ui, weekColor, vm::selectDay)
                DayHead(ui, fmt, vm::toggleMode, Modifier.padding(horizontal = 14.dp))
                // Advice sits above the items, as on the page; its height changes animate.
                PainAdviceSlot(advice, Modifier.padding(horizontal = 14.dp).animateContentSize())
                // Hidden for a done day; while stop advice shows a note takes its place (D22). DAY_RUN starts the run.
                if (DayRun.shows(ui.selectedDay, ui.dayDone) && run != null) {
                    if (stopActive) DayRunOffNote(Modifier.padding(horizontal = 14.dp))
                    else DayRunButton(run.count, run.minutes, { onStartTimer(DAY_RUN) }, Modifier.padding(horizontal = 14.dp))
                }
            }
        }
        items(ui.items, key = { "item-${ui.selectedDay.index}-${it.position}" }) { row ->
            ItemCard(ui, row, weekColor, onTick = { vm.setTick(row.position, it) }, onEdit = vm::edit, stopActive = stopActive,
                onStartTimer = { onStartTimer(row.position) }, wide = wide)
        }
        item(key = "sheet-bottom") {
            Column(Modifier.background(TrainerColors.Surface).padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                PainLogSlot(ui.safety.copy, ui.state, ui.selectedDay, vm::edit)
                // Index 2 is the "sheet-top" item (after header and weeks), where the advice is.
                if (stopActive) StopAdviceNotice(onShow = { scope.launch { listState.animateScrollToItem(2) } })
                DoneSection(ui.dayDone, vm::toggleDayDone)
            }
        }
        item(key = "folds") {
            Box(Modifier.padding(16.dp)) { ScoresAchievementsSafetySlot(ui.programme, ui.state, ui.safety.panel, vm::edit, snackbar = snackbar) }
        }
        item(key = "bottom-space") { Spacer(Modifier.height(96.dp)) }
    }
}

@Composable
private fun countLine(ui: HomeUi, fmt: (LocalDate) -> String): String = when {
    ui.total > 0 && ui.completed == ui.total -> stringResource(R.string.home_count_all, ui.total)
    ui.readyToRideFrom != null -> stringResource(R.string.home_count_ready, ui.completed, ui.total, fmt(ui.readyToRideFrom))
    else -> stringResource(R.string.home_count, ui.completed, ui.total)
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
                    if (tab.done) Text(
                        buildAnnotatedString {
                            append(stringResource(R.string.home_week_done)); append(' ')
                            withStyle(SpanStyle(color = TrainerColors.Done, fontWeight = FontWeight.Bold)) { append('✓') }
                        },
                        style = MaterialTheme.typography.labelMedium, color = TrainerColors.Text,
                    )
                }
            }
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

@Composable
private fun DayHead(ui: HomeUi, fmt: (LocalDate) -> String, onToggleMode: () -> Unit, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(ui.selectedDay.title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        val line = stringResource(if (ui.selectedIsToday) R.string.home_day_line_today else R.string.home_day_line, ui.weekIndex + 1, ui.dayNumber) +
            (ui.selectedDate?.let { stringResource(R.string.home_day_line_date, fmt(it)) } ?: "") +
            (if (ui.selectedDay.minutes > 0) stringResource(R.string.home_day_line_minutes, ui.selectedDay.minutes) else "")
        Text(line, color = TrainerColors.TextMuted)
        Text(stringResource(R.string.home_training_at), style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow {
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

@Composable
private fun DoneSection(done: Boolean, onToggle: () -> Unit) {
    if (done) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.home_day_done), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleLarge, color = TrainerColors.Done)
            OutlinedButton(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_undo)) }
        }
    } else {
        Button(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_mark_done)) }
    }
}

@Composable
private fun ItemCard(
    ui: HomeUi, row: ItemRow, color: Color, onTick: (Boolean) -> Unit, onEdit: ProgressEdit, stopActive: Boolean, onStartTimer: () -> Unit,
    wide: Boolean,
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
                    Box(Modifier.weight(1f)) { DiagramSlot(row.exercise.diagramKey!!, ui.mode, ui.loaded.poses, name) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) { details() }
                }
            } else {
                Column(Modifier.padding(start = 48.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.exercise.diagramKey?.let { DiagramSlot(it, ui.mode, ui.loaded.poses, name) }
                    details()
                }
            }
        }
    }
}

/** [style], shrunk just enough for the longest word of [text] to fit [maxWidth] on one line. */
@Composable
private fun fitWords(text: String, style: TextStyle, maxWidth: Dp): TextStyle {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val widest = remember(text, style, density.density, density.fontScale) {
        text.split(' ').filter { it.isNotEmpty() }.maxOfOrNull { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width } ?: 0
    }
    val room = with(density) { maxWidth.toPx() }
    if (widest <= 0 || widest <= room) return style
    val k = room / widest * 0.97f // a little slack for rounding
    return style.copy(fontSize = style.fontSize * k, lineHeight = if (style.lineHeight.isSp) style.lineHeight * k else style.lineHeight)
}

/** Short weekday, day and month in the phone's locale, like the page's toLocaleDateString. */
@Composable
private fun rememberDayFormat(): (LocalDate) -> String {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    return remember(locale) {
        val f = DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "EEEdMMM"), locale)
        val g: (LocalDate) -> String = { it.format(f) }
        g
    }
}
