package com.elasticninja.trainer.ui.postrun

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.TrainerApplication
import com.elasticninja.trainer.data.routine.RoutineLoader
import com.elasticninja.trainer.data.routine.RoutineLog
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.ui.theme.TrainerColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.LocalDate
import java.util.Locale
import android.text.format.DateFormat
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import kotlin.math.roundToInt

/** One row of the "After a run" list, as plain values (D40). */
data class AfterRunRow(val id: String, val finishedAtMs: Long, val quick: Boolean, val completed: Boolean, val minutes: Int)

object AfterRunRows {
    /** Date skeletons: the year only when it is not this year. */
    const val SKELETON_THIS_YEAR = "EEEdMMMjmm"
    const val SKELETON_OTHER_YEAR = "yMMMdjmm"

    fun skeleton(finished: LocalDate, today: LocalDate): String = if (finished.year == today.year) SKELETON_THIS_YEAR else SKELETON_OTHER_YEAR

    /** How many sessions the list shows; older ones are counted, not listed. */
    const val SHOWN = 20

    /** Post-run sessions only, newest first; minutes are the timer time run, to the nearest minute (0: under one). */
    fun from(records: List<SessionResult>): List<AfterRunRow> = records
        .filter { it.programmeId == RoutineLoader.POST_RUN_ID }
        .sortedByDescending { it.finishedAtEpochMs }
        .map { AfterRunRow(it.id, it.finishedAtEpochMs, it.sessionId == PostRunPlan.SHORT, it.completed, (it.activeSeconds.coerceAtLeast(0) / 60.0).roundToInt()) }
}

/** A log to read instead of the app's (the debug preview's invented sessions); null in the app. */
val LocalRoutineLog = staticCompositionLocalOf<RoutineLog?> { null }

/**
 * How it went's "After a run" list, from the app's routine log. Call it in HowItWentTab after the achievements; it
 * reads the log itself, so it needs nothing from the programme and never touches its day logs.
 */
@Composable
fun AfterRunSlot(modifier: Modifier = Modifier) {
    val log = LocalRoutineLog.current ?: (LocalContext.current.applicationContext as TrainerApplication).container.routineLog
    AfterRunSection(log, modifier)
}

@Composable
fun AfterRunSection(log: RoutineLog, modifier: Modifier = Modifier) {
    LaunchedEffect(log) { log.load() }
    val records by log.records.collectAsStateWithLifecycle()
    AfterRunList(AfterRunRows.from(records), modifier)
}

/** "After-run sessions" in its own card: each session's name, then date and time, Done or Ended early, and minutes. */
@Composable
fun AfterRunList(rows: List<AfterRunRow>, modifier: Modifier = Modifier) {
    val zone = remember { ZoneId.systemDefault() }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val formats = remember(locale) {
        listOf(AfterRunRows.SKELETON_THIS_YEAR, AfterRunRows.SKELETON_OTHER_YEAR)
            .associateWith { DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, it), locale) }
    }
    val today = remember { LocalDate.now(zone) }
    Column(
        modifier.fillMaxWidth().background(TrainerColors.Surface, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(stringResource(R.string.postrun_went_heading), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        if (rows.isEmpty()) {
            Text(stringResource(R.string.postrun_went_empty), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyLarge)
            return@Column
        }
        rows.take(AfterRunRows.SHOWN).forEachIndexed { i, r ->
            if (i > 0) HorizontalDivider(color = TrainerColors.Track)
            val name = stringResource(if (r.quick) R.string.postrun_session_short else R.string.postrun_session_full)
            val status = stringResource(if (r.completed) R.string.postrun_went_done else R.string.postrun_went_early)
            val mins = if (r.minutes < 1) stringResource(R.string.postrun_went_under_minute)
                else pluralStringResource(R.plurals.postrun_went_minutes, r.minutes, r.minutes)
            val at = Instant.ofEpochMilli(r.finishedAtMs).atZone(zone)
            val date = at.format(formats.getValue(AfterRunRows.skeleton(at.toLocalDate(), today)))
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { }.padding(vertical = 8.dp)) {
                Text(name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                Text("$date · $status · $mins", color = if (r.completed) TrainerColors.Done else TrainerColors.Text,
                    style = MaterialTheme.typography.bodyLarge)
            }
        }
        val more = rows.size - AfterRunRows.SHOWN
        if (more > 0) Text(pluralStringResource(R.plurals.postrun_went_more, more, more), color = TrainerColors.TextMuted)
    }
}
