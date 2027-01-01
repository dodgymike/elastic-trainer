package com.elasticninja.trainer.ui.home

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.SelfImprovement
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.ui.theme.TrainerColors

/**
 * "What do you want to do?" (ET-69, D39): the first screen on a fresh open. One large card per choice; each card is
 * one TalkBack button reading its title and subtitle. Centred and scrolling in portrait; two columns in landscape.
 * [today] is the "Today's training" subtitle; [timerRunning] adds a first card back to the open timer.
 * [onSettings] is the gear at the top end: fixed above the cards in portrait, level with the heading in landscape.
 */
@Composable
fun StartChooser(
    onToday: () -> Unit,
    onPostRun: (PostRunSession) -> Unit,
    onProgress: () -> Unit,
    today: TodaySummary? = null,
    timerRunning: Boolean = false,
    onBackToTimer: () -> Unit = {},
    showPostRun: Boolean = StartFeatures.POST_RUN,
    /** "About N min" for each post-run session (the whole run, D40); no subtitle while null. */
    postRunMinutes: (PostRunSession) -> Int? = { null },
    onSettings: () -> Unit = {},
) {
    val config = LocalConfiguration.current
    val wide = config.screenWidthDp > config.screenHeightDp
    val gear: @Composable () -> Unit = {
        IconButton(onClick = onSettings, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.home_settings), tint = TrainerColors.Text)
        }
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        if (!wide) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) { gear() }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = if (wide) 1000.dp else 640.dp).fillMaxWidth().heightIn(min = maxHeight)
                    .verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = if (wide) 16.dp else 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.start_title), Modifier.weight(1f).semantics { heading() }.padding(bottom = 8.dp),
                        style = MaterialTheme.typography.headlineLarge, color = TrainerColors.Text,
                    )
                    if (wide) gear()
                }
                if (timerRunning) TimerRunningCard(onBackToTimer)
                val todayCard: @Composable () -> Unit = { StartChoice(Icons.Filled.FitnessCenter, stringResource(R.string.start_today), todayText(today), onToday) }
                val progressCard: @Composable () -> Unit = { StartChoice(Icons.Filled.Map, stringResource(R.string.start_progress), null, onProgress) }
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            todayCard()
                            if (showPostRun) progressCard()
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            if (showPostRun) PostRunChoices(onPostRun, postRunMinutes) else progressCard()
                        }
                    }
                } else {
                    todayCard()
                    if (showPostRun) PostRunChoices(onPostRun, postRunMinutes)
                    progressCard()
                }
            }
        }
    }
}

/** The "After a run" heading and its two cards. */
@Composable
private fun ColumnScope.PostRunChoices(onPostRun: (PostRunSession) -> Unit, minutes: (PostRunSession) -> Int?) {
    @Composable fun time(s: PostRunSession) = minutes(s)?.let { stringResource(R.string.start_post_run_time, it) }
    Text(
        stringResource(R.string.start_after_run), Modifier.semantics { heading() }.padding(top = 4.dp),
        style = MaterialTheme.typography.titleMedium, color = TrainerColors.TextMuted,
    )
    StartChoice(Icons.AutoMirrored.Filled.DirectionsRun, stringResource(R.string.start_post_run_full), time(PostRunSession.FULL)) {
        onPostRun(PostRunSession.FULL)
    }
    StartChoice(Icons.Filled.SelfImprovement, stringResource(R.string.start_post_run_short), time(PostRunSession.SHORT)) {
        onPostRun(PostRunSession.SHORT)
    }
}

@Composable
private fun todayText(today: TodaySummary?): String? = when (today) {
    null -> null
    is TodaySummary.Training -> if (today.minutes > 0) stringResource(R.string.start_today_day, today.dayNumber, today.minutes)
        else stringResource(R.string.start_today_day_only, today.dayNumber)
    TodaySummary.Rest -> stringResource(R.string.start_today_rest)
    TodaySummary.Done -> stringResource(R.string.start_today_done)
    is TodaySummary.Next -> stringResource(R.string.start_today_next, today.dayNumber)
    is TodaySummary.NextSession -> stringResource(R.string.start_today_next_session, today.week, today.day)
    TodaySummary.AllSessionsDone -> stringResource(R.string.start_today_all_done)
}

/** Shown when a timer is open (reachable with system back): the way back to it, first and outlined in the accent. */
@Composable
private fun TimerRunningCard(onClick: () -> Unit) {
    Card(
        onClick = onClick, modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = TrainerColors.Surface, contentColor = TrainerColors.Text),
        border = BorderStroke(2.dp, TrainerColors.AccentFill),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 80.dp).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(Icons.Filled.Timer, contentDescription = null, tint = TrainerColors.AccentFill, modifier = Modifier.size(28.dp))
            Text(stringResource(R.string.start_timer_running), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, color = TrainerColors.Text)
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = TrainerColors.TextMuted, modifier = Modifier.size(28.dp))
        }
    }
}

@Composable
private fun StartChoice(icon: ImageVector, title: String, subtitle: String?, onClick: () -> Unit) {
    // Card(onClick) merges its texts into one button, so TalkBack hears the title and the subtitle together.
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = TrainerColors.Surface, contentColor = TrainerColors.Text),
        border = BorderStroke(1.dp, TrainerColors.Outline),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 80.dp).padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, contentDescription = null, tint = TrainerColors.Text, modifier = Modifier.size(36.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = TrainerColors.Text)
                subtitle?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = TrainerColors.TextMuted) }
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = TrainerColors.TextMuted, modifier = Modifier.size(28.dp))
        }
    }
}

/**
 * The way back to the chooser from home and the 5-week screen: a labelled action at the end of a row of its own, so
 * it never sits in the Back slot or looks like Back. Callers leave it out while a timer is open.
 */
@Composable
fun DoSomethingElseRow(onClick: () -> Unit, modifier: Modifier = Modifier, insets: Boolean = true) {
    Row(
        modifier.fillMaxWidth().background(TrainerColors.Background)
            .then(if (insets) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)) else Modifier)
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Filled.SwapHoriz, contentDescription = null, tint = TrainerColors.Text, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.start_choose_activity), style = MaterialTheme.typography.labelLarge, color = TrainerColors.Text)
        }
    }
}
