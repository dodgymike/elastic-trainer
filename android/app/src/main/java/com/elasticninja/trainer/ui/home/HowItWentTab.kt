package com.elasticninja.trainer.ui.home

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.ui.postrun.AfterRunSlot
import com.elasticninja.trainer.ui.theme.TrainerColors

/**
 * How it went (D24), for the selected day: a compact day selector with the day's status, the pain log with its
 * advice under it (so the advice never moves the pickers), test scores, achievements and the "After a run" list. Opening it on a day after
 * today goes back to today (the tab host does that), and Next stops at a dated today. The stop announcement runs in the tab host. [bottom] is the room left for a timer.
 */
@Composable
internal fun HowItWentTab(
    ui: HomeUi, vm: HomeViewModel, advice: List<PainAdviceLine>, snackbar: SnackbarHostState, bottom: Dp,
    focusDay: Boolean = false, onDayFocused: () -> Unit = {},
) {
    val dayFocus = remember { DayFocus() }
    // Opened by "Log how it went": focus, and TalkBack, go to the day header.
    LaunchedEffect(focusDay) { if (focusDay) { awaitDayFocus(dayFocus); onDayFocused() } }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.home_tab_went), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        DaySelector(ui, onSelect = vm::selectDay, dayFocus)
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            PainLogSlot(ui.safety.copy, ui.state, ui.selectedDay, vm::edit)
            PainAdviceSlot(advice, Modifier.animateContentSize())
        }
        ScoresSlot(ui.programme, ui.state, vm::edit)
        AchievementsSlot(ui.programme, ui.state, vm::edit, snackbar = snackbar)
        // Post-run sessions, from their own log; never part of the day's record (D40).
        AfterRunSlot()
        Spacer(Modifier.height(bottom))
    }
}

/** Previous and next day (across weeks) around the selected day's title, place and status; read out on a change. */
@Composable
private fun DaySelector(ui: HomeUi, onSelect: (Int) -> Unit, dayFocus: DayFocus) {
    val fmt = rememberDayFormat()
    val prev = HomeNav.stepDay(ui.programme, ui.selectedDay.index, -1)
    val next = HomeNav.wentNext(ui.programme, ui.selectedDay.index, HomeNav.calendarToday(ui.programme, ui.state, ui.today))
    val ticked = ui.items.count { it.ticked }
    val status = when {
        ui.dayDone -> stringResource(R.string.home_went_day_done)
        ui.items.isNotEmpty() -> pluralStringResource(R.plurals.home_went_ticked, ui.items.size, ticked, ui.items.size)
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().background(TrainerColors.Surface, RoundedCornerShape(8.dp)).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { prev?.let(onSelect) }, enabled = prev != null, modifier = Modifier.size(56.dp)) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = stringResource(R.string.home_went_prev_day), Modifier.size(32.dp))
        }
        Column(Modifier.weight(1f).dayFocus(dayFocus).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(ui.selectedDay.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(dayLine(ui, fmt, minutes = false), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
            status?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = if (ui.dayDone) TrainerColors.Done else TrainerColors.Text) }
        }
        IconButton(onClick = { next?.let(onSelect) }, enabled = next != null, modifier = Modifier.size(56.dp)) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = stringResource(R.string.home_went_next_day), Modifier.size(32.dp))
        }
    }
}

/**
 * A day heading's input focus: a stop only while a navigation's request is pending, until focus leaves it, so
 * keyboard and Switch Access users never meet a dead stop (D23 part three).
 */
@Stable
internal class DayFocus {
    val requester = FocusRequester()
    var armed by mutableStateOf(false)
    var focused = false
}

/** Arms [focus], then moves focus, and TalkBack with it, to the heading once the new tab is laid out. */
internal suspend fun awaitDayFocus(focus: DayFocus) {
    focus.armed = true
    withFrameNanos { }
    runCatching { focus.requester.requestFocus() }
    withFrameNanos { }
    if (!focus.focused) focus.armed = false // the heading is gone or could not take focus
}

/** Focusable only while [focus] is armed; disarms when focus leaves. */
internal fun Modifier.dayFocus(focus: DayFocus): Modifier = this
    .onFocusChanged { if (focus.focused && !it.isFocused) focus.armed = false; focus.focused = it.isFocused }
    .focusProperties { canFocus = focus.armed }
    .focusRequester(focus.requester)
    .focusable()
