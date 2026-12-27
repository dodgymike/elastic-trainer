package com.elasticninja.trainer.ui.home

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.timer.TimerService
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType

/** The run panel's words that name a day; the post-run routine provides its own (D40). */
data class RunWords(
    @StringRes val over: Int = R.string.dayrun_over,
    @StringRes val endTitle: Int = R.string.dayrun_end_title,
    @StringRes val restart: Int = R.string.dayrun_restart,
    @StringRes val restartTitle: Int = R.string.dayrun_restart_title,
    @StringRes val someDone: Int = R.string.dayrun_some_done,
    @StringRes val noneDone: Int = R.string.dayrun_none_done,
)

val LocalRunWords = staticCompositionLocalOf { RunWords() }

/** The day's one secondary action (D22): outlined, so it never competes with a card's filled Start. */
@Composable
fun DayRunButton(count: Int, minutes: Int, onClick: () -> Unit, modifier: Modifier = Modifier, again: Boolean = false) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        border = BorderStroke(1.dp, TrainerColors.Text),
    ) {
        Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = TrainerColors.Text, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        // [again]: some of the run is ticked, and the run still starts from its first exercise (D25).
        RunButtonText(stringResource(if (again) R.string.pager_dayrun_again else R.string.dayrun_button),
            pluralStringResource(R.plurals.dayrun_button_sub, count, count, minutes))
    }
}

/** A run button's two lines: the bold action, then what it takes (shared with the post-run screen, D40). */
@Composable
fun RunButtonText(title: String, sub: String) {
    Column {
        Text(title, color = TrainerColors.Text, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
        Text(sub, color = TrainerColors.Text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Where the button was while stop advice shows: says why there is no whole-day run today. */
@Composable
fun DayRunOffNote(modifier: Modifier = Modifier) {
    Text(stringResource(R.string.dayrun_off), modifier, color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyLarge)
}

/** The spoken text of the day run's one live region, from [DayRunAnnounce] only: it changes once per exercise and at the end. */
@Composable
fun dayRunAnnouncement(a: DayRunAnnounce): String =
    if (a.phase == DayRunPhase.DONE) stringResource(LocalRunWords.current.over) + ". " + endingText(DayRunPanelModel.ending(a.count, a.ticked), a.count, a.ticked)
    else stringResource(R.string.dayrun_announce, a.number, a.count, a.name)

private enum class Ask { NONE, END, RESTART }

/**
 * The timer panel of a whole-day run (D22): the exercise's place and name come first, then its timer, its tip and the
 * whole session's time. Controls go to TimerService, which keeps the run going with the screen locked. [frames] is the
 * current exercise's figure (the next one, still, during a get-ready), moving with the timer (D26).
 */
@Composable
fun DayRunPanel(timer: TimerState, keepScreenOn: Boolean, modifier: Modifier = Modifier, frames: List<PoseFrame>? = null) {
    val ui = DayRunPanelModel.from(timer) ?: return
    val item = TimerPanelModel.from(timer) // the exercise's own pace and rest steppers
    val context = LocalContext.current
    KeepScreenOn(timer, ui.paused, keepScreenOn)
    var asking by remember(timer.tag) { mutableStateOf(Ask.NONE) }

    val config = LocalConfiguration.current
    val landscape = config.screenWidthDp > config.screenHeightDp
    val largeFont = LocalDensity.current.fontScale >= 1.5f
    val compact = landscape || largeFont
    val region = stringResource(R.string.home_timer_region)
    val announcement = dayRunAnnouncement(ui.announce)
    Column(
        modifier.fillMaxWidth().heightIn(max = (config.screenHeightDp * 0.92f).dp)
            .clip(RoundedCornerShape(12.dp)).background(Ink)
            .then(if (ui.paused) Modifier.border(3.dp, BarFill, RoundedCornerShape(12.dp)) else Modifier)
            .semantics { paneTitle = region }
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (landscape) 4.dp else 8.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            // The run's one live region: the place and name, announced once per exercise (never per second).
            val position = ui.phase != DayRunPhase.DONE
            val countText = if (position) stringResource(if (ui.phase == DayRunPhase.READY) R.string.dayrun_next_up else R.string.dayrun_position, ui.number, ui.count) else ""
            // One live node for every phase. In landscape the chip is laid over the count line as a sibling, so a long name
            // keeps the full width (ET-66) and the chip stays outside the cleared semantics.
            Box(Modifier.weight(1f)) {
                Column(
                    Modifier.padding(top = 8.dp)
                        .clearAndSetSemantics { contentDescription = announcement; liveRegion = LiveRegionMode.Polite; heading() },
                ) {
                    if (position) Text(countText, color = OnInk, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (position) ui.name else stringResource(LocalRunWords.current.over),
                        color = OnInk, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                        maxLines = if (!landscape) Int.MAX_VALUE else if (LocalDensity.current.fontScale > 1.15f) 1 else 2, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (landscape && position && ui.paused) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(countText, Modifier.alpha(0f).clearAndSetSemantics { }, style = MaterialTheme.typography.titleMedium)
                    PausedChip()
                }
            }
            // The done screen has no count line to lay the chip over, so a paused done screen keeps it beside Close.
            if (landscape && !position && ui.paused) PausedChip(Modifier.padding(top = 8.dp))
            // The done screen has one way out, its Close button.
            if (ui.phase != DayRunPhase.DONE) {
                IconButton(onClick = { if (ui.closeAsk == CloseAsk.NONE) TimerService.close(context) else asking = Ask.END }, Modifier.size(48.dp)) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.home_timer_close), tint = OnInk)
                }
            }
        }
        if (landscape) {
            Row(Modifier.weight(1f, fill = false).padding(end = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                HintedScrollColumn(Modifier.weight(1f)) {
                    // 4dp, not the hint column's 8dp (and 4dp under the header): the time left then clears the fade at
                    // font 2.0 on a 360dp-tall screen (ET-60).
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { Figures(ui, compact, largeFont, chip = false) { PanelFigure(frames, timer, it) } }
                }
                HintedScrollColumn(Modifier.weight(1f)) {
                    if (ui.phase == DayRunPhase.EXERCISE) key(ui.number) { Adjusters(item) }
                    Actions(ui) { asking = Ask.RESTART }
                }
            }
        } else {
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { Figures(ui, compact, largeFont, chip = true) { PanelFigure(frames, timer, it) } }
            Column(Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Keyed per exercise, so a new exercise's values never speak as if a stepper was pressed.
                if (ui.phase == DayRunPhase.EXERCISE) key(ui.number) { Adjusters(item) }
                Actions(ui) { asking = Ask.RESTART }
            }
        }
    }

    when (asking) {
        Ask.END -> AlertDialog(
            onDismissRequest = { asking = Ask.NONE },
            title = { Text(stringResource(LocalRunWords.current.endTitle)) },
            text = { Text(stringResource(R.string.dayrun_end_text)) },
            confirmButton = { Button(onClick = { asking = Ask.NONE }) { Text(stringResource(R.string.home_timer_keep_going)) } },
            dismissButton = {
                TextButton(onClick = { asking = Ask.NONE; TimerService.close(context) }) { Text(stringResource(R.string.home_timer_end)) }
            },
        )
        Ask.RESTART -> AlertDialog(
            onDismissRequest = { asking = Ask.NONE },
            title = { Text(stringResource(LocalRunWords.current.restartTitle)) },
            text = { Text(stringResource(R.string.dayrun_restart_text)) },
            confirmButton = { Button(onClick = { asking = Ask.NONE }) { Text(stringResource(R.string.dayrun_restart_cancel)) } },
            dismissButton = {
                TextButton(onClick = { asking = Ask.NONE; TimerService.reset(context); TimerService.toggle(context) }) {
                    Text(stringResource(R.string.dayrun_restart_confirm))
                }
            },
        )
        Ask.NONE -> Unit
    }
}

@Composable
private fun ColumnScope.Figures(ui: DayRunUi, compact: Boolean, largeFont: Boolean, chip: Boolean, figure: @Composable (Modifier) -> Unit) {
    val color = if (ui.paused) OnInkMuted else OnInk
    if (ui.paused && chip) PausedChip()
    when (ui.phase) {
        DayRunPhase.DONE -> {
            val total = TimerPanelModel.clock(ui.bigSeconds)
            val spoken = stringResource(R.string.dayrun_total_spoken, total)
            Text(stringResource(R.string.dayrun_total), Modifier.clearAndSetSemantics { }, color = OnInkMuted, style = MaterialTheme.typography.labelLarge)
            Text(total, Modifier.clearAndSetSemantics { contentDescription = spoken }, style = TrainerType.Big, color = OnInk, maxLines = 1, softWrap = false)
            // Read as part of the live region above; shown here for sight.
            Text(endingText(ui.ending, ui.count, ui.ticked), Modifier.clearAndSetSemantics { }, color = OnInk, style = MaterialTheme.typography.titleMedium)
            return
        }
        DayRunPhase.READY -> {
            val left = TimerPanelModel.clock(ui.bigSeconds)
            val spoken = stringResource(R.string.dayrun_get_ready_spoken, left)
            Text(
                // Smaller than the exercise's name above, which matters more; large fonts scale sizes closer, so one more step.
                stringResource(R.string.dayrun_get_ready, left), Modifier.clearAndSetSemantics { contentDescription = spoken },
                style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge, color = color,
            )
        }
        DayRunPhase.EXERCISE -> ExerciseFigure(ui, color)
    }
    Bar(ui.progress)
    // Time left above the tip, so it shows without scrolling in compact landscape (ET-60); the tip may scroll.
    // The totals keep their width (the figure shrinks) unless the font is large, so "About 16:57 left" stays on one line.
    TotalsWithFigure(largeFont, { Session(ui, largeFont) }, figure)
    ui.tip?.let { Text(it, color = OnInk, style = MaterialTheme.typography.bodyLarge) }
}

/** "PAUSED" on the timer colour; read by TalkBack as it is. */
@Composable
private fun PausedChip(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.home_timer_paused).uppercase(),
        modifier.background(BarFill, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
        color = Ink, fontWeight = FontWeight.Black, style = MaterialTheme.typography.labelLarge,
        maxLines = 1, softWrap = false,
    )
}

/** The big figure (rep or seconds left) and the step line, without a live region of its own. */
@Composable
private fun ExerciseFigure(ui: DayRunUi, color: androidx.compose.ui.graphics.Color) {
    val time = TimerPanelModel.clock(ui.bigSeconds)
    val bigSpoken = if (ui.bigIsRep) stringResource(R.string.home_timer_rep, ui.rep, ui.targetReps)
    else stringResource(R.string.home_timer_seconds_left, time)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.widthIn(min = 112.dp).clearAndSetSemantics { contentDescription = bigSpoken }, verticalAlignment = Alignment.Bottom) {
            Text(if (ui.bigIsRep) ui.rep.toString() else time, style = TrainerType.Big, color = color, maxLines = 1, softWrap = false)
            if (ui.bigIsRep) Text(
                "\u00A0" + stringResource(R.string.home_timer_rep_of, ui.targetReps), Modifier.padding(bottom = 8.dp),
                style = TrainerType.Stat, color = color, maxLines = 1, softWrap = false,
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(ui.stepLabel ?: kindWord(ui.kind), color = OnInk, style = MaterialTheme.typography.titleMedium)
            if (ui.bigIsRep) Text(
                stringResource(R.string.home_timer_step_left, TimerPanelModel.clock(ui.bigSeconds)),
                color = OnInkMuted, style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

/** The whole session's time: "About 14:10 left" leads, "0:03 done" under it, smaller and muted. Read as one phrase. */
@Composable
private fun Session(ui: DayRunUi, largeFont: Boolean) {
    val (done, left) = DayRunPanelModel.sessionClocks(ui)
    val spoken = stringResource(R.string.dayrun_time_spoken, spokenSpan(DayRunPanelModel.spokenLeftParts(ui.leftSeconds)),
        spokenSpan(DayRunPanelModel.spokenParts(ui.sessionSeconds)))
    // Not a live region: the description is read when focused, never as the clock ticks.
    Column(Modifier.clearAndSetSemantics { contentDescription = spoken }) {
        Text(
            stringResource(R.string.dayrun_left, left), color = OnInk,
            // Large fonts scale big sizes less, so a step down there keeps it on one line beside the figure.
            style = if (largeFont) MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold) else TrainerType.Stat,
        )
        Text(
            stringResource(R.string.dayrun_done, done), color = OnInkMuted, style = MaterialTheme.typography.bodyLarge,
        )
    }
}

/** "14 minutes 10 seconds" for TalkBack, from [DayRunPanelModel.spokenParts] or its sibling. */
@Composable
private fun spokenSpan(parts: List<Pair<SpanUnit, Int>>): String =
    parts.map { (unit, n) ->
        val id = when (unit) {
            SpanUnit.HOURS -> R.plurals.dayrun_span_hours
            SpanUnit.MINUTES -> R.plurals.dayrun_span_minutes
            SpanUnit.SECONDS -> R.plurals.dayrun_span_seconds
        }
        pluralStringResource(id, n, n)
    }.joinToString(" ")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(ui: DayRunUi, onRestart: () -> Unit) {
    val context = LocalContext.current
    Button(
        onClick = { if (ui.primary == DayRunPrimary.CLOSE) TimerService.close(context) else TimerService.toggle(context) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = TrainerColors.AccentFill, contentColor = TrainerColors.OnAccent),
    ) {
        Text(
            stringResource(
                when (ui.primary) {
                    DayRunPrimary.START -> R.string.home_timer_start
                    DayRunPrimary.PAUSE -> R.string.home_timer_pause
                    DayRunPrimary.RESUME -> R.string.home_timer_resume
                    DayRunPrimary.CLOSE -> R.string.dayrun_close
                },
            ),
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
        )
    }
    if (ui.showRestart || ui.showSkip) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ui.showRestart) InkButton(stringResource(LocalRunWords.current.restart), onRestart)
            if (ui.showSkip) InkButton(stringResource(R.string.dayrun_skip)) { TimerService.skip(context) }
        }
    }
}

@Composable
private fun endingText(ending: DayRunEnding?, count: Int, ticked: Int): String = when (ending) {
    DayRunEnding.ALL -> pluralStringResource(R.plurals.dayrun_all_done, count, count)
    DayRunEnding.SOME -> stringResource(LocalRunWords.current.someDone, ticked, count)
    DayRunEnding.NONE, null -> stringResource(LocalRunWords.current.noneDone)
}
