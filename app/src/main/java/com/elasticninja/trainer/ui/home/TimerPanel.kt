package com.elasticninja.trainer.ui.home

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Remove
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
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
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.timer.TimerService
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.ui.components.FigureMotion
import com.elasticninja.trainer.ui.components.FigureSizing
import com.elasticninja.trainer.ui.components.MovingFigure
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType
import java.util.Locale
import kotlinx.coroutines.delay

// Shared with the whole-day run panel (DayRunPanel.kt, D22).
internal val Ink = TrainerColors.Text
internal val OnInk = Color.White
internal val OnInkMuted = Color(0xFFC9D6DF)
// The bar track is 3:1 against the panel (ET-45), so the empty part reads as a track.
private val BarTrack = Color(0xFF5A7489)
internal val BarFill = Color(0xFFFF8A5C)

/**
 * The timer panel over the home screen while TimerHub has a timer open (ET-42, D20). Controls go to TimerService,
 * which keeps counting with the screen locked. [keepScreenOn] is the user's toggle. [tickedOff] is true once this
 * run's finish ticked its item. [onSaveTest] stores a stopped count-up's seconds; [saveState] tracks that save and
 * the caller closes the timer on success. [frames] is the exercise's figure, moving with the timer (D26).
 */
@Composable
fun TimerPanel(
    timer: TimerState,
    keepScreenOn: Boolean,
    tickedOff: Boolean,
    saveState: TimerSaveState,
    onSaveTest: (Int) -> Unit,
    modifier: Modifier = Modifier,
    frames: List<PoseFrame>? = null,
) {
    val ui = TimerPanelModel.from(timer)
    val context = LocalContext.current
    KeepScreenOn(timer, ui.paused, keepScreenOn)

    val saving = saveState.savingFor(timer.tag)
    val saveFailed = saveState.failedFor(timer.tag)
    var asking by remember(timer.tag) { mutableStateOf(CloseAsk.NONE) }
    val save: (Int) -> Unit = { s -> if (!saving) onSaveTest(s) }
    // Resuming the count-up while "Save first?" is open drops the question rather than closing with old seconds.
    LaunchedEffect(ui.closeAsk) { if (asking == CloseAsk.SAVE_FIRST && ui.closeAsk != CloseAsk.SAVE_FIRST) asking = CloseAsk.NONE }
    val onClose = { if (ui.closeAsk == CloseAsk.NONE) TimerService.close(context) else asking = ui.closeAsk }

    val config = LocalConfiguration.current
    val landscape = config.screenWidthDp > config.screenHeightDp
    val maxHeight = (config.screenHeightDp * if (landscape) 0.9f else 0.7f).dp
    val region = stringResource(R.string.home_timer_region)
    Column(
        modifier.fillMaxWidth().heightIn(max = maxHeight)
            .clip(RoundedCornerShape(12.dp)).background(Ink)
            .then(if (ui.paused) Modifier.border(3.dp, BarFill, RoundedCornerShape(12.dp)) else Modifier)
            .semantics { paneTitle = region }
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(ui.title, Modifier.weight(1f).semantics { heading() }, color = OnInk, style = MaterialTheme.typography.titleMedium)
            IconButton(onClick = onClose, Modifier.size(48.dp)) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.home_timer_close), tint = OnInk)
            }
        }
        if (landscape) {
            Row(Modifier.weight(1f, fill = false).padding(end = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                HintedScrollColumn(Modifier.weight(1f)) {
                    Figures(ui, tickedOff, compact = true) { PanelFigure(frames, timer, it) }
                }
                HintedScrollColumn(Modifier.weight(1f)) {
                    key(timer.tag) { Adjusters(ui) } // a stepper's "pressed" resets per timer
                    Actions(ui, saving, saveFailed, save)
                }
            }
        } else {
            // The figures scroll with large fonts; the steppers and controls below stay in view.
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { Figures(ui, tickedOff, compact = false) { PanelFigure(frames, timer, it) } }
            Column(Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                key(timer.tag) { Adjusters(ui) }
                Actions(ui, saving, saveFailed, save)
            }
        }
    }

    when (asking) {
        CloseAsk.END -> AlertDialog(
            onDismissRequest = { asking = CloseAsk.NONE },
            title = { Text(stringResource(R.string.home_timer_end_title)) },
            text = {
                val body = if (ui.style == PanelStyle.COUNT_UP) R.string.home_timer_end_text_test else R.string.home_timer_end_text
                Text(stringResource(body))
            },
            // Keep going is the filled, default choice; ending is the quiet one.
            confirmButton = { Button(onClick = { asking = CloseAsk.NONE }) { Text(stringResource(R.string.home_timer_keep_going)) } },
            dismissButton = {
                TextButton(onClick = { asking = CloseAsk.NONE; TimerService.close(context) }) { Text(stringResource(R.string.home_timer_end)) }
            },
        )
        CloseAsk.SAVE_FIRST -> AlertDialog(
            onDismissRequest = { asking = CloseAsk.NONE },
            title = { Text((ui.saveSeconds ?: 0).let { pluralStringResource(R.plurals.home_timer_save_first, it, it) }) },
            confirmButton = {
                Button(onClick = { asking = CloseAsk.NONE; ui.saveSeconds?.let(save) }, enabled = !saving) { Text(stringResource(R.string.home_timer_save_short)) }
            },
            dismissButton = {
                TextButton(onClick = { asking = CloseAsk.NONE; TimerService.close(context) }) { Text(stringResource(R.string.home_timer_dont_save)) }
            },
        )
        CloseAsk.NONE -> Unit
    }
}

/** True while a scrolling column hides content below its end, so a "more below" hint shows. */
internal fun scrollHintShows(value: Int, maxValue: Int): Boolean = maxValue > 0 && value < maxValue

/**
 * A panel column that scrolls, with a bottom fade and a small chevron while more is below (D23 part three). The hint
 * is drawn only: no semantics and no touch handling, so TalkBack (which scrolls already) and taps pass it by.
 */
@Composable
internal fun HintedScrollColumn(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val more by remember(scroll) { derivedStateOf { scrollHintShows(scroll.value, scroll.maxValue) } }
    Box(modifier) {
        Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        if (more) Box(
            // Solid from 12dp down, so the 28dp chevron sits on plain panel colour, never over text.
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(40.dp)
                .background(Brush.verticalGradient(0f to Ink.copy(alpha = 0f), 0.3f to Ink, 1f to Ink)).clearAndSetSemantics { },
            contentAlignment = Alignment.BottomCenter,
        ) { Icon(Icons.Filled.ExpandMore, contentDescription = null, tint = OnInkMuted, modifier = Modifier.size(28.dp)) }
    }
}

/** On while running, and while paused for up to five minutes, if the toggle allows. */
@Composable
internal fun KeepScreenOn(timer: TimerState, paused: Boolean, enabled: Boolean) {
    // When the pause began survives a rotation, so the five minutes are not restarted.
    val pausedAt = rememberSaveable(paused) { if (paused) SystemClock.elapsedRealtime() else 0L }
    var pausedLongEnough by remember(pausedAt) {
        mutableStateOf(paused && TimerPanelModel.pausedGraceLeftMs(pausedAt, SystemClock.elapsedRealtime()) == 0L)
    }
    if (paused && !pausedLongEnough) LaunchedEffect(pausedAt) {
        delay(TimerPanelModel.pausedGraceLeftMs(pausedAt, SystemClock.elapsedRealtime())); pausedLongEnough = true
    }
    val keep = TimerPanelModel.keepScreenOn(enabled, timer, pausedLongEnough)
    val view = LocalView.current
    DisposableEffect(view, keep) {
        if (keep) view.keepScreenOn = true
        onDispose { if (keep) view.keepScreenOn = false }
    }
}

@Composable
private fun ColumnScope.Figures(ui: TimerPanelUi, tickedOff: Boolean, compact: Boolean, figure: @Composable (Modifier) -> Unit) {
    Status(ui, tickedOff)
    if (ui.style != PanelStyle.COUNT_UP) Bar(ui.progress)
    TotalsWithFigure(compact, { Overall(ui) }, figure)
}

/**
 * The totals with the figure beside them, the row with room to spare (D26). Normally the totals keep their width and
 * the figure gets what is left, up to its cell; [compact] (landscape, large fonts) gives the totals the slack instead.
 */
@Composable
internal fun TotalsWithFigure(compact: Boolean, totals: @Composable () -> Unit, figure: @Composable (Modifier) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (compact) {
            Box(Modifier.weight(1f)) { totals() }
            figure(Modifier)
        } else {
            totals()
            figure(Modifier.weight(1f))
        }
    }
}

/**
 * The exercise's figure in a timer panel (D26), moving with [timer]; nothing without frames, and hidden where the
 * panel has no room for it (FigureSizing). 16dp clear of the controls below.
 */
@Composable
internal fun PanelFigure(frames: List<PoseFrame>?, timer: TimerState, modifier: Modifier = Modifier) {
    if (frames.isNullOrEmpty()) return
    val config = LocalConfiguration.current
    val cell = FigureSizing.panelCellDp(config.screenWidthDp, config.screenHeightDp, LocalDensity.current.fontScale)
    if (cell == 0) return
    MovingFigure(frames, FigureMotion.from(timer.snapshot, frames.size), modifier.padding(start = 12.dp, bottom = 8.dp),
        size = cell.dp, maxStillWidth = (cell * 1.4f).dp, alignment = Alignment.CenterEnd)
}

/** The big figure and the step line. Only the step line is a live region, and it changes per step, pause or finish. */
@Composable
private fun Status(ui: TimerPanelUi, tickedOff: Boolean) {
    val time = TimerPanelModel.clock(ui.bigSeconds)
    val base = when {
        ui.finished && tickedOff -> stringResource(R.string.home_timer_finished_ticked)
        ui.finished -> stringResource(R.string.home_timer_finished)
        ui.style == PanelStyle.COUNT_UP && ui.paused -> stringResource(R.string.home_timer_stopped)
        ui.style == PanelStyle.COUNT_UP -> stringResource(R.string.home_timer_counting)
        else -> ui.stepLabel ?: kindWord(ui.kind)
    }
    val stoppedTest = ui.style == PanelStyle.COUNT_UP && ui.paused
    val spokenLabel = if (ui.paused && !stoppedTest) stringResource(R.string.home_timer_paused_label, base) else base
    val bigSpoken = when {
        ui.bigIsRep -> stringResource(R.string.home_timer_rep, ui.rep, ui.targetReps)
        ui.style == PanelStyle.COUNT_UP -> stringResource(R.string.home_timer_seconds_counted, time)
        else -> stringResource(R.string.home_timer_seconds_left, time)
    }
    val color = if (ui.paused) OnInkMuted else OnInk
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.widthIn(min = 112.dp).clearAndSetSemantics { contentDescription = bigSpoken }, verticalAlignment = Alignment.Bottom) {
            Text(if (ui.bigIsRep) ui.rep.toString() else time, style = TrainerType.Big, color = color, maxLines = 1, softWrap = false)
            if (ui.bigIsRep) Text(
                "\u00A0" + stringResource(R.string.home_timer_rep_of, ui.targetReps), Modifier.padding(bottom = 8.dp),
                style = TrainerType.Stat, color = color, maxLines = 1, softWrap = false,
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (ui.paused && !stoppedTest) Text(
                stringResource(R.string.home_timer_paused).uppercase(),
                Modifier.background(BarFill, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp).clearAndSetSemantics { },
                color = Ink, fontWeight = FontWeight.Black, style = MaterialTheme.typography.labelLarge,
            )
            // Announced on change only: never the seconds or the rep count. "Paused" is seen on the badge, heard here.
            Text(
                base, Modifier.semantics { liveRegion = LiveRegionMode.Polite; contentDescription = spokenLabel },
                color = OnInk, style = MaterialTheme.typography.titleMedium,
            )
            if (ui.bigIsRep) Text(
                stringResource(R.string.home_timer_step_left, TimerPanelModel.clock(ui.stepSecondsLeft)),
                color = OnInkMuted, style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

@Composable
internal fun kindWord(kind: StepKind?): String = stringResource(
    when (kind) {
        StepKind.GET_READY -> R.string.timer_kind_get_ready
        StepKind.SWITCH -> R.string.timer_kind_switch
        StepKind.REST -> R.string.timer_kind_rest
        StepKind.EASY -> R.string.timer_kind_easy
        StepKind.WORK, null -> R.string.timer_kind_work
    },
)

@Composable
internal fun Bar(progress: Float) {
    Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(BarTrack).clearAndSetSemantics { }) {
        Box(Modifier.fillMaxWidth(progress).height(6.dp).background(BarFill))
        // A 1dp panel-coloured edge where the fill ends: fill and track alone are only 2.1:1 (D26).
        if (progress > 0f && progress < 1f) Box(Modifier.fillMaxWidth(progress).height(6.dp), contentAlignment = Alignment.CenterEnd) {
            Box(Modifier.width(1.dp).height(6.dp).background(Ink))
        }
    }
}

/** Elapsed and time left for the whole item, read as one line by TalkBack. */
@Composable
private fun Overall(ui: TimerPanelUi) {
    val elapsed = TimerPanelModel.clock(ui.elapsedSeconds)
    val left = TimerPanelModel.clock(ui.remainingSeconds)
    val spoken = if (ui.style == PanelStyle.COUNT_UP) stringResource(R.string.home_timer_seconds_counted, elapsed)
    else stringResource(R.string.home_timer_overall, elapsed, left)
    Row(Modifier.clearAndSetSemantics { contentDescription = spoken }, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Figure(stringResource(R.string.home_timer_elapsed), elapsed)
        if (ui.style != PanelStyle.COUNT_UP) Figure(stringResource(R.string.home_timer_left), left)
    }
}

@Composable
private fun Figure(label: String, value: String) {
    Column {
        Text(label, color = OnInkMuted, style = MaterialTheme.typography.labelLarge)
        Text(value, color = OnInk, style = TrainerType.Stat, maxLines = 1, softWrap = false)
    }
}

/** Pace and rest steppers. With large fonts they fold into one 48dp row that opens them, so neither is lost. */
@Composable
internal fun Adjusters(ui: TimerPanelUi) {
    if (!ui.showPace && !ui.showRest) return
    val context = LocalContext.current
    val pace = String.format(Locale.getDefault(), "%.1f", ui.repSeconds)
    val large = LocalDensity.current.fontScale >= 1.5f
    var open by rememberSaveable { mutableStateOf(false) }
    if (large) {
        val label = if (open) stringResource(R.string.home_timer_settings_hide) else stringResource(R.string.home_timer_settings_compact, pace, ui.restSeconds)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).border(1.dp, OnInkMuted, RoundedCornerShape(8.dp))
                .clickable(role = Role.Button) { open = !open }.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, Modifier.weight(1f), color = OnInk, style = MaterialTheme.typography.titleMedium)
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, contentDescription = null, tint = OnInk)
        }
        if (!open) return
    }
    if (ui.showPace) Stepper(
        label = stringResource(R.string.home_timer_pace),
        value = stringResource(R.string.home_timer_pace_value, pace),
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Stepper(label: String, value: String, less: String, more: String, onStep: (Int) -> Unit) {
    // The value is a live region only once a stepper was pressed, so a new exercise's values stay quiet (D23).
    var pressed by remember { mutableStateOf(false) }
    FlowRow(verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.align(Alignment.CenterVertically).widthIn(min = 120.dp), color = OnInk, style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            StepButton(Icons.Filled.Remove, "$less, $label") { pressed = true; onStep(-1) }
            Text(
                value, Modifier.widthIn(min = 88.dp).then(if (pressed) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
                color = OnInk, style = TrainerType.Stat, textAlign = TextAlign.Center, maxLines = 1, softWrap = false,
            )
            StepButton(Icons.Filled.Add, "$more, $label") { pressed = true; onStep(1) }
        }
    }
}

@Composable
private fun StepButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, modifier = Modifier.size(56.dp), shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, OnInkMuted), contentPadding = ButtonDefaults.TextButtonContentPadding,
    ) { Icon(icon, contentDescription = description, tint = OnInk) }
}

/** The primary fills the row; Resume (stopped test), Reset (paused only) and Skip (rep runs) sit below it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(ui: TimerPanelUi, saving: Boolean, saveFailed: Boolean, onSave: (Int) -> Unit) {
    val context = LocalContext.current
    if (saveFailed) Text(
        stringResource(R.string.home_timer_save_failed),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = BarFill, style = MaterialTheme.typography.titleMedium,
    )
    Button(
        onClick = { if (ui.primary == PrimaryAction.SAVE) ui.saveSeconds?.let(onSave) else TimerService.toggle(context) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        enabled = !(saving && ui.primary == PrimaryAction.SAVE),
        shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = TrainerColors.AccentFill, contentColor = TrainerColors.OnAccent),
    ) {
        Text(
            when (ui.primary) {
                PrimaryAction.PAUSE -> stringResource(R.string.home_timer_pause)
                PrimaryAction.RESUME -> stringResource(R.string.home_timer_resume)
                PrimaryAction.START -> stringResource(R.string.home_timer_start)
                PrimaryAction.AGAIN -> stringResource(R.string.home_timer_again)
                PrimaryAction.SAVE -> (ui.saveSeconds ?: 0).let { pluralStringResource(R.plurals.home_timer_save, it, it) }
            },
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
        )
    }
    if (ui.showResume || ui.showReset || ui.showSkip) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ui.showResume) InkButton(stringResource(R.string.home_timer_resume)) { TimerService.toggle(context) }
            if (ui.showReset) InkButton(stringResource(R.string.home_timer_reset)) { TimerService.reset(context) }
            if (ui.showSkip) InkButton(stringResource(R.string.home_timer_skip)) { TimerService.skip(context) }
        }
    }
}

@Composable
internal fun InkButton(text: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, modifier = Modifier.heightIn(min = 52.dp), shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, OnInkMuted),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = OnInk),
    ) { Text(text, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium) }
}
