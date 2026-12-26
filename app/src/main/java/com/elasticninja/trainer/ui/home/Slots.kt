package com.elasticninja.trainer.ui.home

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.domain.progress.Achievements
import com.elasticninja.trainer.domain.progress.PainLog
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.progress.TestScores
import com.elasticninja.trainer.domain.safety.DayAdvice
import com.elasticninja.trainer.domain.safety.SafetyPanel
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.how
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.ui.components.AchievementsSection
import com.elasticninja.trainer.ui.components.ExerciseDiagram
import com.elasticninja.trainer.ui.components.PainAdviceBanner
import com.elasticninja.trainer.ui.components.PainLogCard
import com.elasticninja.trainer.ui.components.PainStopAnnouncer
import com.elasticninja.trainer.ui.components.SafetySection
import com.elasticninja.trainer.ui.components.ScoreTable
import com.elasticninja.trainer.ui.components.TrailMap
import com.elasticninja.trainer.ui.components.autoAchievementLabel
import com.elasticninja.trainer.ui.components.diagramFor
import com.elasticninja.trainer.ui.theme.TrainerColors

/** Edits progress through [HomeViewModel.edit], which saves. */
typealias ProgressEdit = ((ProgressState) -> ProgressState) -> Unit

// Placeholders for components other tasks build. Each takes the parameters the real one needs.

/**
 * ET-38: ui/components/ExerciseDiagram for [diagramKey] (gym variant in GYM mode), static. Decorative for TalkBack:
 * the card already names the exercise and the pose has no words. [label] is kept for the hosts' call shape.
 */
@Composable
fun DiagramSlot(diagramKey: String, mode: Mode, poses: HandoverPoses?, label: String, modifier: Modifier = Modifier) {
    val frames = diagramFor(poses, diagramKey, mode) ?: return
    ExerciseDiagram(frames, modifier, animate = false, contentDescription = null)
}

/** ET-39's trail map; the rider position is computed inside. Capped at its default 260dp height. */
@Composable
fun TrailMapSlot(programme: Programme, done: Set<Int>, selectedDayIndex: Int, onSelectDay: (Int) -> Unit, modifier: Modifier = Modifier) {
    TrailMap(programme, done, selectedDay = selectedDayIndex, onDayTap = onSelectDay, modifier = modifier.fillMaxWidth())
}

/**
 * ET-40: a card's tip, "Last time", the Start timer / Count reps action, and the How to sheet (easier option, weight
 * box). The action is hidden while [onStartTimer] is null and drawn outlined while [stopActive]. Hosts clear focus
 * before replacing progress (Clear all, programme switch): a focused weight box keeps showing what was typed.
 */
@Composable
fun DayCardDetailsSlot(
    programme: Programme,
    day: Day,
    position: Int,
    item: Item,
    exercise: Exercise,
    mode: Mode,
    state: ProgressState,
    onEdit: ProgressEdit,
    modifier: Modifier = Modifier,
    onStartTimer: (() -> Unit)? = null,
    stopActive: Boolean = false,
) {
    val details = DayCardRules.details(state, day, item, exercise, mode)
    DayCardDetails(details, exercise.how(mode).name, day, position, exercise, mode, onEdit, modifier, onStartTimer, stopActive)
}

/** The day's advice lines (generic stop line and heading when [copy] is missing); empty when none. */
@Composable
fun dayAdviceLines(copy: PainCopy?, state: ProgressState, day: Day): List<PainAdviceLine> {
    val stop = stringResource(R.string.safety_generic_stop)
    val heading = stringResource(R.string.pain_generic_heading)
    val advice = PainLog.adviceFor(state, day.index, copy, stop) { area, score -> String.format(heading, area, score) }
    return (advice as? DayAdvice.Lines)?.lines.orEmpty()
}

/**
 * ET-41: PainAdviceBanner above the items, without its own announcement: it can scroll out of the list's
 * composition, so the host runs [DayStopAnnouncer] outside the LazyColumn.
 */
@Composable
fun PainAdviceSlot(lines: List<PainAdviceLine>, modifier: Modifier = Modifier, stopModifier: Modifier = Modifier) {
    PainAdviceBanner(lines, modifier, announce = false, stopModifier = stopModifier)
}

/** Announces new stop advice wherever the user is scrolled. Keyed by day, so one day's state never carries over. */
@Composable
fun DayStopAnnouncer(lines: List<PainAdviceLine>, dayIndex: Int) {
    key(dayIndex) { PainStopAnnouncer(lines) }
}

/** ET-41: PainLogCard(copy, PainLog.entry(state, day.index), PainLog.previous(state, day.index)) { onEdit { PainLog.setPain(...) } }. */
@Composable
fun PainLogSlot(copy: PainCopy?, state: ProgressState, day: Day, onEdit: ProgressEdit, modifier: Modifier = Modifier) {
    key(day.index) {
        PainLogCard(copy, PainLog.entry(state, day.index), PainLog.previous(state, day.index),
            onChange = { entry -> onEdit { PainLog.setPain(it, day.index, entry) } }, modifier, dayIndex = day.index)
    }
}

/** ET-42: the timer panel over the screen while [timer] is open (from TimerHub.state). [keepScreenOn] is ET-44's toggle. */
@Composable
fun TimerPanelSlot(
    timer: TimerState?,
    modifier: Modifier = Modifier,
    keepScreenOn: Boolean = true,
    tickedOff: Boolean = false,
    saveState: TimerSaveState = TimerSaveState(),
    onSaveTest: (Int) -> Unit = {},
) {
    val chain = timer?.snapshot?.chain
    // A whole-day run (D22) has its own panel: the exercise's place and name first, and a summary at the end.
    if (chain != null) DayRunPanel(timer, keepScreenOn, modifier)
    else if (timer != null) TimerPanel(timer, keepScreenOn, tickedOff, saveState, onSaveTest, modifier)
}

/**
 * ET-43's sections: the score table, the safety [panel] straight after it, then achievements. Removing a goal
 * offers Undo on [snackbar]. The programme has no scores intro text, so none is shown. The four-screen home (D24)
 * shows them apart: [ScoresSlot] and [AchievementsSlot] on How it went, [SafetySlot] on Progress.
 */
@Composable
fun ScoresAchievementsSafetySlot(
    programme: Programme,
    state: ProgressState,
    panel: SafetyPanel,
    onEdit: ProgressEdit,
    modifier: Modifier = Modifier,
    snackbar: SnackbarHostState? = null,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        ScoresSlot(programme, state, onEdit)
        SafetySlot(panel)
        AchievementsSlot(programme, state, onEdit, snackbar = snackbar)
    }
}

/** The score table; nothing when the programme has no tests. */
@Composable
fun ScoresSlot(programme: Programme, state: ProgressState, onEdit: ProgressEdit, modifier: Modifier = Modifier) {
    if (programme.tests.isEmpty()) return
    Box(modifier.fillMaxWidth()) {
        ScoreTable(TestScores.scoreTable(programme, state), onEdit = { key, column, text ->
            onEdit { TestScores.setScore(it, key, column, text) }
        })
    }
}

/** The programme's safety notes. */
@Composable
fun SafetySlot(panel: SafetyPanel, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth()) { SafetySection(panel) }
}

/** Automatic, programme and custom achievements; removing a custom goal offers Undo on [snackbar]. */
@Composable
fun AchievementsSlot(programme: Programme, state: ProgressState, onEdit: ProgressEdit, modifier: Modifier = Modifier, snackbar: SnackbarHostState? = null) {
    Box(modifier.fillMaxWidth()) {
        AchievementsSection(
            auto = Achievements.autoAchievements(programme, state),
            autoLabel = { autoAchievementLabel(it) },
            own = programme.ownAchievements,
            ownTicked = state.own,
            custom = state.custom,
            onToggleOwn = { i -> onEdit { Achievements.toggleOwn(it, programme, i) } },
            onAddCustom = { text -> onEdit { Achievements.addCustom(it, text) } },
            onToggleCustom = { i -> onEdit { Achievements.toggleCustom(it, i) } },
            onRemoveCustom = { i -> onEdit { Achievements.removeCustom(it, i) } },
            snackbar = snackbar,
            onUndoRemove = { i, goal -> onEdit { Achievements.restoreCustom(it, i, goal) } },
        )
    }
}

/** ET-44, the Settings screen (D24): programme choice and file import, start date, keep screen on, name, "Clear all" (confirmed), Done. */
@Composable
fun SettingsSlot(programme: Programme, state: ProgressState, onEdit: ProgressEdit, onProgrammeChanged: () -> Unit, modifier: Modifier = Modifier) {
    val host = LocalSettingsHost.current
    if (host == null) Placeholder(R.string.home_slot_settings, modifier, minHeight = 48)
    else SettingsPanel(host, programme, state, onEdit, onProgrammeChanged, modifier)
}

@Composable
private fun Placeholder(@StringRes name: Int, modifier: Modifier, minHeight: Int) {
    Box(
        modifier.fillMaxWidth().heightIn(min = minHeight.dp)
            .drawBehind {
                drawRoundRect(
                    TrainerColors.Outline, cornerRadius = CornerRadius(8.dp.toPx()),
                    style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))),
                )
            }.padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(stringResource(R.string.home_coming_soon, stringResource(name)), style = MaterialTheme.typography.bodyMedium, color = TrainerColors.TextMuted)
    }
}
