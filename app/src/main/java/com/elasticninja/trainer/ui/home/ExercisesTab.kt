package com.elasticninja.trainer.ui.home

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
 * Exercises (D24): week tabs (a week stepper at large fonts), day strip, "Back to today", day head with Home/Gym,
 * "Run whole day", the stop advice, the day's cards with their timers, then "Show me" and Mark day done. [advice]
 * is worked out (and announced) by the tab host. [bottom] is the room left for an open timer. [onLogWent] opens How
 * it went, offered once the day is done.
 */
@OptIn(ExperimentalFoundationApi::class) // BringIntoViewRequester
@Composable
internal fun ExercisesTab(
    ui: HomeUi, vm: HomeViewModel, advice: List<PainAdviceLine>, scope: CoroutineScope, onStartTimer: (Int) -> Unit, bottom: Dp,
    onLogWent: () -> Unit,
) {
    val fmt = rememberDayFormat()
    val weekColor = WeekStyle.forWeek(ui.weekIndex + 1).color
    val stopActive = advice.any { it.stop }
    val listState = rememberLazyListState()
    val overrides by vm.timingOverrides.collectAsStateWithLifecycle()
    val run = remember(ui.programme, ui.selectedDay, ui.mode, overrides) { DayRun.estimate(ui.programme, ui.selectedDay, ui.mode, overrides) }
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    val large = LocalDensity.current.fontScale >= 1.5f
    val calendarToday = HomeNav.calendarToday(ui.programme, ui.state, ui.today)
    // One ordered row list: "Show me" looks its target up here (D24).
    val rows = ExercisesRow.list(ui.selectedDay.index, ui.items.map { it.position })
    val cards = ui.items.associateBy { it.position }
    val adviceFocus = remember { FocusRequester() }
    val adviceView = remember { BringIntoViewRequester() }
    val showAdvice: () -> Unit = {
        scope.launch {
            listState.animateScrollToItem(ExercisesRow.adviceIndex(rows))
            adviceView.bringIntoView()
            // Moves focus, and TalkBack with it, to the advice; it can only fail if the advice just went away.
            runCatching { adviceFocus.requestFocus() }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = bottom)) {
        items(rows, key = { it.key }, contentType = { it::class }) { row ->
            when (row) {
                ExercisesRow.Weeks -> Box(Modifier.padding(top = 8.dp)) {
                    if (large) WeekStepper(ui, vm::weekTap) else WeekTabs(ui, vm::weekTap)
                }
                ExercisesRow.SheetTop -> Column(
                    Modifier.background(TrainerColors.Surface).padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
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
                    DayHead(ui, fmt, vm::toggleMode, Modifier.padding(horizontal = 14.dp))
                    // Advice sits above the items, as on the page; its height changes animate.
                    PainAdviceSlot(advice, Modifier.padding(horizontal = 14.dp).animateContentSize(),
                        stopModifier = Modifier.bringIntoViewRequester(adviceView).focusRequester(adviceFocus).focusable())
                    // Hidden for a done day; while stop advice shows a note takes its place (D22). DAY_RUN starts the run.
                    if (DayRun.shows(ui.selectedDay, ui.dayDone) && run != null) {
                        if (stopActive) DayRunOffNote(Modifier.padding(horizontal = 14.dp))
                        else DayRunButton(run.count, run.minutes, { onStartTimer(DAY_RUN) }, Modifier.padding(horizontal = 14.dp))
                    }
                }
                is ExercisesRow.Card -> cards[row.position]?.let { item ->
                    ItemCard(ui, item, weekColor, onTick = { vm.setTick(item.position, it) }, onEdit = vm::edit, stopActive = stopActive,
                        onStartTimer = { onStartTimer(item.position) }, wide = wide)
                }
                ExercisesRow.SheetBottom -> Column(
                    Modifier.fillMaxWidth().background(TrainerColors.Surface).padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (stopActive) StopAdviceNotice(onShow = showAdvice)
                    DoneSection(ui.dayDone, vm::toggleDayDone, onLogWent)
                }
            }
        }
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
private fun DayHead(ui: HomeUi, fmt: (LocalDate) -> String, onToggleMode: () -> Unit, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(ui.selectedDay.title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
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
