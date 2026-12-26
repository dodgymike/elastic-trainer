package com.elasticninja.trainer.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.ui.SaveErrorEffect
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType
import com.elasticninja.trainer.ui.theme.WeekMarker
import com.elasticninja.trainer.ui.theme.WeekStyle
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The v2 home: header, week tabs, day strip and the selected day's items (layout from the designer page). */
@Composable
fun HomeScreen(vm: HomeViewModel, onNotDesigner: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val timer by TimerHub.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SaveErrorEffect(vm.writeError, snackbar)

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, containerColor = TrainerColors.Background) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when (val s = state) {
                HomeState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = TrainerColors.Accent)
                HomeState.NotDesigner -> { LaunchedEffect(Unit) { onNotDesigner() } }
                is HomeState.Ready -> HomeContent(s.ui, vm)
            }
            TimerPanelSlot(timer, Modifier.align(Alignment.BottomCenter).padding(12.dp))
        }
    }
}

@Composable
private fun HomeContent(ui: HomeUi, vm: HomeViewModel) {
    val fmt = rememberDayFormat()
    val weekColor = WeekStyle.forWeek(ui.weekIndex + 1).color
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        item(key = "header") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(ui.programme.title, style = MaterialTheme.typography.headlineLarge, modifier = Modifier.semantics { heading() })
                Text(HomeText.countLine(ui.completed, ui.total, ui.readyToRideFrom?.let(fmt)), style = MaterialTheme.typography.titleMedium)
                SettingsSlot(ui.programme, ui.state, vm::edit, onProgrammeChanged = vm::reload)
                TrailMapSlot(ui.programme, ui.state, ui.selectedDay.index, onSelectDay = vm::selectDay)
            }
        }
        item(key = "weeks") { WeekTabs(ui, vm::weekTap) }
        item(key = "sheet-top") {
            Column(Modifier.background(TrainerColors.Surface).padding(horizontal = 14.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(buildWeekHead(ui), style = MaterialTheme.typography.bodyLarge)
                DayStrip(ui, weekColor, vm::selectDay)
                DayHead(ui, fmt, vm::toggleMode)
            }
        }
        items(ui.items, key = { "item-${ui.selectedDay.index}-${it.position}" }) { row ->
            ItemCard(ui, row, weekColor, onTick = { vm.setTick(row.position, it) }, onEdit = vm::edit)
        }
        item(key = "sheet-bottom") {
            Column(Modifier.background(TrainerColors.Surface).padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                PainLogSlot(ui.programme, ui.selectedDay)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = vm::toggleDayDone, modifier = Modifier.heightIn(min = 48.dp)) { Text(HomeText.doneButton(ui.dayDone)) }
                    if (ui.dayDone) Text(HomeText.DONE_NOTE, color = TrainerColors.Done, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        item(key = "folds") {
            Box(Modifier.padding(16.dp)) { ScoresAchievementsSafetySlot(ui.programme, ui.state, vm::edit) }
        }
        item(key = "bottom-space") { Spacer(Modifier.heightIn(min = 96.dp)) }
    }
}

private fun buildWeekHead(ui: HomeUi): String =
    listOf(ui.week.name.let { if (it.isBlank()) "" else "$it." }, ui.week.text).filter { it.isNotBlank() }.joinToString(" ")

/** Four tabs, each with the week's coloured shape; the selected tab joins the sheet below it. */
@Composable
private fun WeekTabs(ui: HomeUi, onTap: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ui.weeks.forEach { tab ->
            Column(
                Modifier.weight(1f).heightIn(min = 60.dp)
                    .background(if (tab.selected) TrainerColors.Surface else TrainerColors.SurfaceHigh, RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                    .selectable(selected = tab.selected, role = Role.Tab) { onTap(tab.index) }
                    .semantics { contentDescription = "Week ${tab.number} of ${ui.weeks.size}" + if (tab.done) ", done" else "" }
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                WeekMarker(tab.number, filled = true, size = 18.dp)
                Text("Week ${tab.number}", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** Seven dots: the day number, or a tick once done; the selected day is shaded. */
@Composable
private fun DayStrip(ui: HomeUi, color: Color, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        ui.days.forEach { d ->
            Box(
                Modifier.weight(1f).heightIn(min = 52.dp)
                    .background(if (d.selected) TrainerColors.SurfaceHigh else TrainerColors.Surface, RoundedCornerShape(8.dp))
                    .selectable(selected = d.selected, role = Role.Tab) { onSelect(d.day.index) }
                    .clearAndSetSemantics { contentDescription = HomeText.dayTabLabel(d.number, d.day.title, d.done) },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(32.dp).then(
                        if (d.done) Modifier.background(color, CircleShape) else Modifier.border(2.dp, color, CircleShape),
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (d.done) "✓" else "${d.number}", fontWeight = FontWeight.Bold,
                        color = if (d.done) TrainerColors.OnAccent else TrainerColors.Text, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun DayHead(ui: HomeUi, fmt: (LocalDate) -> String, onToggleMode: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(ui.selectedDay.title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        Text(HomeText.dayLine(ui.weekIndex + 1, ui.dayNumber, ui.selectedDate?.let(fmt), ui.selectedDay.minutes),
            color = TrainerColors.TextMuted)
        SingleChoiceSegmentedButtonRow(Modifier.semantics { contentDescription = "Where are you training?" }) {
            listOf(Mode.HOME to "Home", Mode.GYM to "Gym").forEachIndexed { i, (m, label) ->
                SegmentedButton(
                    selected = ui.mode == m,
                    onClick = { if (ui.mode != m) onToggleMode() },
                    shape = SegmentedButtonDefaults.itemShape(i, 2),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(label) }
            }
        }
    }
}

@Composable
private fun ItemCard(ui: HomeUi, row: ItemRow, color: Color, onTick: (Boolean) -> Unit, onEdit: ProgressEdit) {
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
            Text(name, Modifier.weight(1f), fontWeight = FontWeight.Bold,
                color = if (row.ticked) TrainerColors.TextMuted else TrainerColors.Text)
            Text(row.item.dose.replaceFirst(", ", "\n"), style = TrainerType.Stat.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize),
                textAlign = TextAlign.End, modifier = Modifier.padding(start = 8.dp))
        }
        if (row.exercise != null) {
            Column(Modifier.padding(start = 48.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (row.exercise.diagramKey != null) DiagramSlot(row.item.exerciseKey, ui.mode, ui.loaded.poses, name)
                // ET-42 wires Start timer to the timer service.
                DayCardDetailsSlot(ui.programme, ui.selectedDay, row.position, row.item, row.exercise, ui.mode, ui.state,
                    onStartTimer = {}, onEdit = onEdit)
            }
        }
    }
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
