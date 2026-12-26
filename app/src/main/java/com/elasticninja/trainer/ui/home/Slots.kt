package com.elasticninja.trainer.ui.home

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.safety.SafetyPanel
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.ui.theme.TrainerColors

/** Edits progress through [HomeViewModel.edit], which saves. */
typealias ProgressEdit = ((ProgressState) -> ProgressState) -> Unit

// Placeholders for components other tasks build. Each takes the parameters the real one needs.

/** ET-38: ui/components/ExerciseDiagram for [diagramKey] (gym variant in GYM mode). [label] is the exercise name, for TalkBack. */
@Composable
fun DiagramSlot(diagramKey: String, mode: Mode, poses: HandoverPoses?, label: String, modifier: Modifier = Modifier) {
    Placeholder(R.string.home_slot_diagram, modifier.semantics { contentDescription = label }, minHeight = 96)
}

/** ET-39: TrailMap(programme, done, selectedDay, onDayTap); the rider position is computed inside. */
@Composable
fun TrailMapSlot(programme: Programme, done: Set<Int>, selectedDayIndex: Int, onSelectDay: (Int) -> Unit, modifier: Modifier = Modifier) {
    Placeholder(R.string.home_slot_trail_map, modifier, minHeight = 120)
}

/** ET-40: a card's tip, Start timer, How to, easier option and the weight/reps box with "Last time". */
@Composable
fun DayCardDetailsSlot(
    programme: Programme,
    day: Day,
    position: Int,
    item: Item,
    exercise: Exercise,
    mode: Mode,
    state: ProgressState,
    onStartTimer: () -> Unit,
    onEdit: ProgressEdit,
    modifier: Modifier = Modifier,
) {
    Placeholder(R.string.home_slot_details, modifier, minHeight = 40)
}

/** ET-41: PainAdviceBanner(DayAdvice lines from PainLog.adviceFor(state, day.index, copy, ...)); sits above the items. */
@Composable
fun PainAdviceSlot(copy: PainCopy?, state: ProgressState, day: Day, modifier: Modifier = Modifier) {
    Placeholder(R.string.home_slot_pain_advice, modifier, minHeight = 40)
}

/** ET-41: PainLogCard(copy, PainLog.entry(state, day.index), PainLog.previous(state, day.index)) { onEdit { PainLog.setPain(...) } }. */
@Composable
fun PainLogSlot(copy: PainCopy?, state: ProgressState, day: Day, onEdit: ProgressEdit, modifier: Modifier = Modifier) {
    Placeholder(R.string.home_slot_pain_log, modifier, minHeight = 64)
}

/** ET-42: the timer panel over the screen while [timer] is open (from TimerHub.state). */
@Composable
fun TimerPanelSlot(timer: TimerState?, modifier: Modifier = Modifier) {
    if (timer != null) Placeholder(R.string.home_slot_timer, modifier, minHeight = 64)
}

/** ET-43: test scores, achievements (automatic, own and custom) and the safety [panel]. */
@Composable
fun ScoresAchievementsSafetySlot(programme: Programme, state: ProgressState, panel: SafetyPanel, onEdit: ProgressEdit, modifier: Modifier = Modifier) {
    Placeholder(R.string.home_slot_scores, modifier, minHeight = 64)
}

/** ET-44: opened from the header's gear: start date, programme choice, keep-screen-on and "Clear all" (confirmed). */
@Composable
fun SettingsSlot(programme: Programme, state: ProgressState, onEdit: ProgressEdit, onProgrammeChanged: () -> Unit, modifier: Modifier = Modifier) {
    val vm = LocalHomeViewModel.current
    if (vm == null) Placeholder(R.string.home_slot_settings, modifier, minHeight = 48)
    else SettingsPanel(vm, programme, state, onEdit, onProgrammeChanged, modifier)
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
