package com.elasticninja.trainer.ui.session

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.engine.EngineState
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.ui.SaveErrorEffect
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType
import kotlinx.coroutines.launch

/** [keepScreenOn] is the user setting (default on); off lets the phone sleep as usual during a session. */
@Composable
fun SessionScreen(viewModel: SessionViewModel, onExit: () -> Unit, keepScreenOn: Boolean = true) {
    if (keepScreenOn) KeepScreenOn()
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var confirmEnd by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    SaveErrorEffect(viewModel.writeError, snackbar)
    // Leaving the app pauses the session; it shows paused on return and the user resumes it.
    // A rotation also stops the activity; that is not "leaving", so it must not pause.
    val activity = LocalContext.current.findActivity()
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (activity?.isChangingConfigurations != true) viewModel.pauseForBackground()
    }

    val requestClose: () -> Unit = {
        if (viewModel.isRunning) confirmEnd = true
        else scope.launch { if (viewModel.finish()) onExit() }
    }
    BackHandler { requestClose() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        val state = ui
        when {
            viewModel.isMissing -> Missing(onExit)
            state == null -> Unit
            state.engine.phase == Phase.DONE -> DoneSummary(state) {
                // A failed save keeps the summary up: the snackbar says why and Done retries.
                scope.launch { if (viewModel.finish()) onExit() }
            }
            else -> Runner(
                ui = state,
                onClose = requestClose,
                onToggleMute = viewModel::toggleMute,
                onPrevious = viewModel::previous,
                onTogglePause = viewModel::togglePause,
                onSkip = viewModel::skip,
                onRep = viewModel::changeRepSeconds,
                onRest = viewModel::changeRestSeconds,
            )
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            // Sits above the 80 dp control row.
            SnackbarHost(snackbar, Modifier.navigationBarsPadding().padding(bottom = 104.dp))
        }
    }

    if (confirmEnd) {
        AlertDialog(
            onDismissRequest = { confirmEnd = false },
            title = { Text("End session?") },
            text = { Text("Sets you finished are saved. You can do this session again later.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmEnd = false
                    scope.launch { if (viewModel.endEarly()) onExit() }
                }, modifier = Modifier.heightIn(min = 56.dp)) { Text("End session") }
            },
            dismissButton = {
                TextButton(onClick = { confirmEnd = false }, modifier = Modifier.heightIn(min = 56.dp)) { Text("Keep going") }
            },
        )
    }
}

@Composable
private fun Runner(
    ui: RunnerUi,
    onClose: () -> Unit,
    onToggleMute: () -> Unit,
    onPrevious: () -> Unit,
    onTogglePause: () -> Unit,
    onSkip: () -> Unit,
    onRep: (Int) -> Unit,
    onRest: (Int) -> Unit,
) {
    val s = ui.engine
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        TopBar(s, ui.exerciseCounter, ui.muted, onClose, onToggleMute)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (maxWidth > maxHeight) {
                // Landscape: timer on the left, how-to and steppers on the right.
                Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        Primary(ui, bigSize = 88.dp, showHeading = false)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        Heading(ui.engine)
                        Secondary(ui, onRep, onRest)
                    }
                }
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                    Primary(ui, bigSize = 120.dp, showHeading = true)
                    Secondary(ui, onRep, onRest)
                }
            }
        }
        Controls(s.paused, onPrevious, onTogglePause, onSkip)
    }
}

/** Phase label, exercise title, the big timer or rep counter and its bars. */
@Composable
private fun ColumnScope.Primary(ui: RunnerUi, bigSize: Dp, showHeading: Boolean) {
    val s = ui.engine
    val item = s.item
    val dim = 1f
    val paused = s.paused
    SessionText.phaseLabel(s.phase, s.paused)?.let {
        PhaseLabel(it, if (s.phase == Phase.REST && !s.paused) TrainerColors.Rest else TrainerColors.Accent)
    }
    when (s.phase) {
        Phase.READY -> {
            if (showHeading) Heading(s)
            BigNumber(AnnotatedString("${SessionText.secondsLeft(s.phaseRemainingMs)}"), if (paused) TrainerColors.TextMuted else TrainerColors.Accent, "Starting in ${SessionText.secondsLeft(s.phaseRemainingMs)}", bigSize, dim)
        }
        Phase.WORK -> {
            if (showHeading) Heading(s)
            if (item?.exercise?.kind == ExerciseKind.HOLD) {
                BigNumber(AnnotatedString(SessionText.countdown(s.phaseRemainingMs)), if (paused) TrainerColors.TextMuted else TrainerColors.Text, "Hold, time left ${SessionText.countdown(s.phaseRemainingMs)}", bigSize, dim)
                Bar(fraction(s.phaseElapsedMs, s.phaseDurationMs), if (paused) TrainerColors.TextMuted else TrainerColors.Accent, dim)
            } else {
                RepCounter(s.currentRep, s.targetReps, bigSize, dim, paused)
                Bar(fraction(s.currentRep.toLong(), s.targetReps.toLong()), if (paused) TrainerColors.TextMuted else TrainerColors.Accent, dim)
                PulseBar(ui.repFraction, dim, paused)
            }
        }
        Phase.REST -> {
            BigNumber(AnnotatedString(SessionText.countdown(s.phaseRemainingMs)), if (paused) TrainerColors.TextMuted else TrainerColors.Rest, "Rest, time left ${SessionText.countdown(s.phaseRemainingMs)}", bigSize, dim)
            Bar(fraction(s.phaseElapsedMs, s.phaseDurationMs), if (paused) TrainerColors.TextMuted else TrainerColors.Rest, dim)
            if (showHeading) {
                Spacer(Modifier.height(16.dp))
                Heading(s)
            }
        }
        Phase.DONE -> Unit
    }
}

/** Current exercise title (READY/WORK) or "Up next" + set line (REST). Top of the right pane in landscape. */
@Composable
private fun Heading(s: EngineState) {
    when (s.phase) {
        Phase.READY, Phase.WORK -> s.item?.let { ExerciseTitle(it, s.setNumber, s.totalSets) }
        Phase.REST -> SessionText.upNext(s)?.let { next ->
            Column {
                Text(next.heading, style = MaterialTheme.typography.headlineMedium)
                val line = SessionText.setLine(next.item, next.setNumber, next.item.sets)
                if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.titleLarge, color = TrainerColors.Rest)
            }
        }
        Phase.DONE -> Unit
    }
}

/** How-to for the current (or, in REST, the upcoming) exercise, then the timing steppers. */
@Composable
private fun ColumnScope.Secondary(ui: RunnerUi, onRep: (Int) -> Unit, onRest: (Int) -> Unit) {
    val s = ui.engine
    val item = s.item
    when (s.phase) {
        Phase.READY, Phase.WORK -> item?.let { HowTo(it) }
        Phase.REST -> SessionText.upNext(s)?.let { HowTo(it.item) }
        Phase.DONE -> Unit
    }
    Spacer(Modifier.height(12.dp))
    if (item != null) {
        val pace = ui.pace
        if (pace != null && pace.item.exercise.kind == ExerciseKind.REPS) {
            Stepper("Rep pace", SessionText.repPace(ui.repSeconds), "rep pace", onRep, detail = SessionText.paceFor(pace))
        }
        if (SessionText.showRestStepper(item, ui.restSeconds)) {
            Stepper("Rest", SessionText.rest(ui.restSeconds), "rest", onRest)
        }
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun TopBar(s: EngineState, counter: String, muted: Boolean, onClose: () -> Unit, onToggleMute: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose, modifier = Modifier.size(56.dp)) {
                Icon(Icons.Filled.Close, contentDescription = "End session", modifier = Modifier.size(28.dp))
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                val elapsed = SessionText.elapsed(s.sessionElapsedMs)
                Text(elapsed, style = TrainerType.Clock, modifier = Modifier.semantics { contentDescription = "Session time $elapsed" })
                Text(
                    "~${SessionText.elapsed(s.estimatedRemainingMs)} left",
                    style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onToggleMute, modifier = Modifier.size(56.dp)) {
                Icon(
                    if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = if (muted) "Turn voice on" else "Mute voice",
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(counter, style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(12.dp))
            LinearProgressIndicator(
                progress = { fraction(s.sessionElapsedMs, s.sessionElapsedMs + s.estimatedRemainingMs) },
                modifier = Modifier.weight(1f).height(4.dp),
                color = TrainerColors.Accent,
                trackColor = TrainerColors.Track,
                drawStopIndicator = {},
            )
        }
    }
}

@Composable
private fun PhaseLabel(text: String, color: Color) {
    Text(text.uppercase(), style = MaterialTheme.typography.titleLarge, color = color, modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun ExerciseTitle(item: PlanItem, setNumber: Int, totalSets: Int) {
    Text(SessionText.exerciseLabel(item), style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(top = 8.dp))
    val line = SessionText.setLine(item, setNumber, totalSets)
    if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.titleLarge, color = TrainerColors.Accent)
}

/**
 * Huge numerals sized in dp, so a large font scale cannot clip them, and shrunk further if the
 * text would still be wider than the screen. ([size] is the height-ish em size before shrinking.)
 */
@Composable
private fun BigNumber(text: AnnotatedString, color: Color, description: String, size: Dp, alpha: Float, paused: Boolean = false) {
    BoxWithConstraints(Modifier.fillMaxWidth().alpha(alpha), contentAlignment = Alignment.Center) {
        val base = with(LocalDensity.current) { size.toSp() }
        val measurer = rememberTextMeasurer()
        val full = TrainerType.Huge.copy(fontSize = base, lineHeight = base * 1.04f, color = color)
        val width = remember(text, base) { measurer.measure(text, full, softWrap = false, maxLines = 1).size.width }
        val scale = if (width > constraints.maxWidth && width > 0) constraints.maxWidth * 0.98f / width else 1f
        Text(
            text, style = full.copy(fontSize = base * scale, lineHeight = base * 1.04f * scale),
            textAlign = TextAlign.Center, maxLines = 1, softWrap = false,
            modifier = Modifier.semantics { contentDescription = description },
        )
    }
}

@Composable
private fun RepCounter(rep: Int, target: Int, size: Dp, alpha: Float, paused: Boolean = false) {
    val text = buildAnnotatedString {
        append("$rep")
        // em, so the "/ 10" shrinks with the numeral (56 of 120).
        withStyle(SpanStyle(fontSize = 0.47.em, color = MaterialTheme.colorScheme.onSurfaceVariant)) { append(" / $target") }
    }
    BigNumber(text, if (paused) TrainerColors.TextMuted else Color.Unspecified, "Rep $rep of $target", size, alpha)
}

@Composable
private fun Bar(fraction: Float, color: Color, alpha: Float) {
    LinearProgressIndicator(
        progress = { fraction },
        modifier = Modifier.fillMaxWidth().height(14.dp).alpha(alpha),
        color = color,
        trackColor = TrainerColors.Track,
        drawStopIndicator = {},
    )
}

/** Thin bar under the set bar: progress through the current rep. */
@Composable
private fun PulseBar(fraction: Float, alpha: Float, paused: Boolean = false) {
    LinearProgressIndicator(
        progress = { fraction },
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(4.dp).alpha(alpha),
        color = if (paused) TrainerColors.TextMuted else TrainerColors.Accent,
        trackColor = TrainerColors.Track,
        drawStopIndicator = {},
    )
}

@Composable
private fun HowTo(item: PlanItem) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(top = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (item.exercise.howTo.isNotBlank()) Text(item.exercise.howTo, style = MaterialTheme.typography.bodyLarge)
            item.exercise.cues.forEach { cue ->
                Row {
                    Text("•  ", style = MaterialTheme.typography.bodyLarge, color = TrainerColors.Accent)
                    Text(cue, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
private fun Stepper(label: String, value: String, what: String, onStep: (Int) -> Unit, detail: String? = null) {
    // [detail] names the exercise affected when it is not the current one (REST before the next item).
    val target = detail?.let { " ${it.replaceFirstChar(Char::lowercase)}" }.orEmpty()
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        FilledTonalIconButton(onClick = { onStep(-1) }, modifier = Modifier.size(56.dp)) {
            Icon(Icons.Filled.Remove, contentDescription = "Decrease $what$target")
        }
        Text(
            value, style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
            textAlign = TextAlign.Center, maxLines = 1, softWrap = false, modifier = Modifier.width(112.dp),
        )
        FilledTonalIconButton(onClick = { onStep(1) }, modifier = Modifier.size(56.dp)) {
            Icon(Icons.Filled.Add, contentDescription = "Increase $what$target")
        }
    }
}

@Composable
private fun Controls(paused: Boolean, onPrevious: () -> Unit, onTogglePause: () -> Unit, onSkip: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FilledTonalIconButton(onClick = onPrevious, modifier = Modifier.size(72.dp)) {
            Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous exercise", modifier = Modifier.size(36.dp))
        }
        Button(onClick = onTogglePause, modifier = Modifier.weight(1f).height(80.dp), shape = RoundedCornerShape(20.dp)) {
            Icon(if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, contentDescription = null, modifier = Modifier.size(36.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (paused) "Resume" else "Pause", style = MaterialTheme.typography.headlineSmall)
        }
        FilledTonalIconButton(onClick = onSkip, modifier = Modifier.size(72.dp)) {
            Icon(Icons.Filled.SkipNext, contentDescription = "Skip to next", modifier = Modifier.size(36.dp))
        }
    }
}

@Composable
private fun DoneSummary(ui: RunnerUi, onDone: () -> Unit) {
    val summary = ui.summary
    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(summary?.headline ?: "Session ended", style = TrainerType.Clock, color = TrainerColors.Accent)
        summary?.let { Text(it.subline, style = MaterialTheme.typography.headlineMedium) }
        Spacer(Modifier.height(24.dp))
        Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SummaryLine("Total time", summary?.totalTime ?: SessionText.elapsed(ui.engine.sessionElapsedMs))
                summary?.let {
                    SummaryLine("Exercises finished", "${it.exercisesFinished} of ${it.exercisesTotal}")
                    SummaryLine("Reps", "${it.reps}")
                }
            }
        }
        Spacer(Modifier.height(32.dp))
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp), shape = RoundedCornerShape(20.dp)) {
            Text("Done", style = MaterialTheme.typography.headlineSmall)
        }
    }
}

@Composable
private fun SummaryLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        Text(value, style = TrainerType.Stat)
    }
}

@Composable
private fun Missing(onExit: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("This session has no exercises.", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onExit, modifier = Modifier.heightIn(min = 56.dp)) { Text("Back to my plan") }
    }
}

private fun fraction(part: Long, whole: Long): Float =
    if (whole <= 0) 0f else (part.toFloat() / whole).coerceIn(0f, 1f)

/** Keeps the display on while the runner is visible (only when the keep-screen-on setting is on). */
@Composable
private fun KeepScreenOn() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
