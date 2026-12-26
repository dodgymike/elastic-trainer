package com.elasticninja.trainer.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.timer.TimerService
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType
import java.util.Locale

private val Ink = TrainerColors.Text
private val OnInk = Color.White
private val OnInkMuted = Color(0xFFC9D6DF)
private val BarTrack = Color(0xFF3B5367)
private val BarFill = Color(0xFFFF8A5C)

/**
 * The timer panel over the home screen while TimerHub has a timer open (ET-42, D19). Controls go to TimerService,
 * which keeps counting with the screen locked. [keepScreenOn] is the user's toggle; the screen stays on only while
 * the timer runs. [onSaveTest] stores a stopped count-up's seconds; the panel then closes the timer.
 */
@Composable
fun TimerPanel(timer: TimerState, keepScreenOn: Boolean, onSaveTest: (Int) -> Unit, modifier: Modifier = Modifier) {
    val ui = TimerPanelModel.from(timer)
    val context = LocalContext.current
    val view = LocalView.current
    val keep = TimerPanelModel.keepScreenOn(keepScreenOn, timer)
    DisposableEffect(view, keep) {
        if (keep) view.keepScreenOn = true
        onDispose { if (keep) view.keepScreenOn = false }
    }
    val region = stringResource(R.string.home_timer_region)
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.7f).dp
    Column(
        modifier.fillMaxWidth().heightIn(max = maxHeight)
            .clip(RoundedCornerShape(12.dp)).background(Ink)
            .then(if (ui.paused) Modifier.border(3.dp, BarFill, RoundedCornerShape(12.dp)) else Modifier)
            .semantics { paneTitle = region }
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(ui.title, Modifier.weight(1f).semantics { heading() }, color = OnInk, style = MaterialTheme.typography.titleMedium)
            IconButton(onClick = { TimerService.close(context) }, Modifier.size(48.dp)) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.home_timer_close), tint = OnInk)
            }
        }
        // The figures scroll with large fonts; the controls below stay in view.
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Status(ui)
            Bar(ui.progress)
            Overall(ui)
            if (ui.showPace) Stepper(
                label = stringResource(R.string.home_timer_pace),
                value = stringResource(R.string.home_timer_pace_value, String.format(Locale.getDefault(), "%.1f", ui.repSeconds)),
                less = stringResource(R.string.home_timer_pace_less), more = stringResource(R.string.home_timer_pace_more),
                onStep = { TimerService.adjustPace(context, it) },
            )
            if (ui.showRest) Stepper(
                label = stringResource(R.string.home_timer_rest),
                value = stringResource(R.string.home_timer_rest_value, ui.restSeconds),
                less = stringResource(R.string.home_timer_rest_less), more = stringResource(R.string.home_timer_rest_more),
                onStep = { TimerService.adjustRest(context, it * TimerPanelModel.REST_STEP_SECONDS) },
            )
        }
        Box(Modifier.padding(end = 12.dp)) { Controls(ui, onSave = { s -> onSaveTest(s); TimerService.close(context) }) }
    }
}

/** The big number and the step line. Only the step line is a live region, and it changes per step or pause. */
@Composable
private fun Status(ui: TimerPanelUi) {
    val number = TimerPanelModel.clock(ui.bigSeconds)
    val numberSpoken = stringResource(
        if (ui.style == PanelStyle.COUNT_UP) R.string.home_timer_seconds_counted else R.string.home_timer_seconds_left, number,
    )
    val base = when {
        ui.finished -> stringResource(if (ui.style == PanelStyle.COUNT_UP) R.string.home_timer_finished_test else R.string.home_timer_finished)
        ui.style == PanelStyle.COUNT_UP -> stringResource(R.string.home_timer_counting)
        else -> ui.stepLabel ?: kindWord(ui.kind)
    }
    val label = if (ui.paused) stringResource(R.string.home_timer_paused_label, base) else base
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            number, Modifier.widthIn(min = 120.dp).clearAndSetSemantics { contentDescription = numberSpoken },
            style = TrainerType.Big, color = if (ui.paused) OnInkMuted else OnInk, maxLines = 1, softWrap = false,
        )
        Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (ui.paused) Text(
                stringResource(R.string.home_timer_paused).uppercase(),
                Modifier.background(BarFill, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp)
                    .clearAndSetSemantics { },
                color = Ink, fontWeight = FontWeight.Black, style = MaterialTheme.typography.labelLarge,
            )
            // Announced on change only: the text never holds the seconds or the rep count.
            Text(label, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = OnInk, style = MaterialTheme.typography.titleMedium)
            if (ui.targetReps > 0 && !ui.finished) Text(
                stringResource(R.string.home_timer_rep, ui.rep, ui.targetReps), style = TrainerType.Stat, color = OnInk,
            )
        }
    }
}

@Composable
private fun kindWord(kind: StepKind?): String = stringResource(
    when (kind) {
        StepKind.GET_READY -> R.string.timer_kind_get_ready
        StepKind.SWITCH -> R.string.timer_kind_switch
        StepKind.REST -> R.string.timer_kind_rest
        StepKind.EASY -> R.string.timer_kind_easy
        StepKind.WORK, null -> R.string.timer_kind_work
    },
)

@Composable
private fun Bar(progress: Float) {
    Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(BarTrack).clearAndSetSemantics { }) {
        Box(Modifier.fillMaxWidth(progress).height(6.dp).background(BarFill))
    }
}

/** Elapsed and time left for the whole item, read as one line by TalkBack. */
@Composable
private fun Overall(ui: TimerPanelUi) {
    val elapsed = TimerPanelModel.clock(ui.elapsedSeconds)
    val left = TimerPanelModel.clock(ui.remainingSeconds)
    val spoken = stringResource(R.string.home_timer_overall, elapsed, left)
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken }, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Figure(stringResource(R.string.home_timer_elapsed), elapsed)
        if (ui.style != PanelStyle.COUNT_UP) Figure(stringResource(R.string.home_timer_left), left)
    }
}

@Composable
private fun Figure(label: String, value: String) {
    Column {
        Text(label, color = OnInkMuted, style = MaterialTheme.typography.labelLarge)
        Text(value, color = OnInk, style = TrainerType.Stat)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Stepper(label: String, value: String, less: String, more: String, onStep: (Int) -> Unit) {
    FlowRow(verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.align(Alignment.CenterVertically).widthIn(min = 120.dp), color = OnInk, style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            StepButton(Icons.Filled.Remove, less) { onStep(-1) }
            Text(value, Modifier.widthIn(min = 88.dp), color = OnInk, style = TrainerType.Stat, textAlign = TextAlign.Center, maxLines = 1, softWrap = false)
            StepButton(Icons.Filled.Add, more) { onStep(1) }
        }
    }
}

@Composable
private fun StepButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, modifier = Modifier.size(56.dp), shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, OnInkMuted), contentPadding = ButtonDefaults.TextButtonContentPadding,
    ) { Icon(icon, contentDescription = description, tint = OnInk) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Controls(ui: TimerPanelUi, onSave: (Int) -> Unit) {
    val context = LocalContext.current
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            onClick = { TimerService.toggle(context) },
            modifier = Modifier.heightIn(min = 52.dp).widthIn(min = 112.dp),
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = TrainerColors.AccentFill, contentColor = TrainerColors.OnAccent),
        ) {
            Text(
                stringResource(
                    when (ui.primary) {
                        PrimaryAction.STOP -> R.string.timer_action_stop
                        PrimaryAction.START -> R.string.timer_action_start
                        PrimaryAction.AGAIN -> R.string.timer_action_again
                    },
                ),
                fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium,
            )
        }
        InkButton(stringResource(R.string.home_timer_reset)) { TimerService.reset(context) }
        if (ui.showSkip) InkButton(stringResource(R.string.home_timer_skip)) { TimerService.skip(context) }
        ui.saveSeconds?.let { s -> InkButton(stringResource(R.string.home_timer_save, s)) { onSave(s) } }
    }
}

@Composable
private fun InkButton(text: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, modifier = Modifier.heightIn(min = 52.dp), shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, OnInkMuted),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = OnInk),
    ) { Text(text, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium) }
}
