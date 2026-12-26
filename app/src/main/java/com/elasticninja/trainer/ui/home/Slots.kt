package com.elasticninja.trainer.ui.home

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.ui.theme.TrainerColors

/** Edits progress through [HomeViewModel.edit], which saves. */
typealias ProgressEdit = ((ProgressState) -> ProgressState) -> Unit

// Placeholders for components other tasks build. Each keeps the parameters the real one needs.

/** ET-38 replaces this with ui/components/ExerciseDiagram. [label] is the exercise name, for TalkBack. */
@Composable
fun DiagramSlot(exerciseKey: String, mode: Mode, poses: HandoverPoses?, label: String, modifier: Modifier = Modifier) {
    Placeholder("Diagram", modifier.semantics { contentDescription = label }, minHeight = 96)
}

/** ET-39 replaces this with ui/components/TrailMap: one marker per day; tapping one opens that day. */
@Composable
fun TrailMapSlot(programme: Programme, state: ProgressState, selectedDayIndex: Int, onSelectDay: (Int) -> Unit, modifier: Modifier = Modifier) {
    Placeholder("Trail map", modifier, minHeight = 120)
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
    Placeholder("Details", modifier, minHeight = 40)
}

/** ET-41: the day's pain log and its advice. */
@Composable
fun PainLogSlot(programme: Programme, day: Day, modifier: Modifier = Modifier) {
    Placeholder("Pain log", modifier, minHeight = 64)
}

/** ET-42: the timer panel over the screen while [timer] is open (from TimerHub.state). */
@Composable
fun TimerPanelSlot(timer: TimerState?, modifier: Modifier = Modifier) {
    if (timer != null) Placeholder("Timer", modifier, minHeight = 64)
}

/** ET-43: test scores, achievements (automatic, own and custom) and the safety panel. */
@Composable
fun ScoresAchievementsSafetySlot(programme: Programme, state: ProgressState, onEdit: ProgressEdit, modifier: Modifier = Modifier) {
    Placeholder("Scores, achievements and safety", modifier, minHeight = 64)
}

/** ET-44: start date, programme choice, keep-screen-on and "Clear all" (with confirmation). */
@Composable
fun SettingsSlot(programme: Programme, state: ProgressState, onEdit: ProgressEdit, onProgrammeChanged: () -> Unit, modifier: Modifier = Modifier) {
    Placeholder("Settings", modifier, minHeight = 48)
}

@Composable
private fun Placeholder(label: String, modifier: Modifier, minHeight: Int) {
    Box(
        modifier.fillMaxWidth().heightIn(min = minHeight.dp)
            .border(1.dp, TrainerColors.Outline, RoundedCornerShape(8.dp)).padding(8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = MaterialTheme.typography.bodyMedium, color = TrainerColors.TextMuted) }
}
