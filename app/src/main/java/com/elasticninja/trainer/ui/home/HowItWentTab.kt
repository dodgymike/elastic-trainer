package com.elasticninja.trainer.ui.home

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.ui.theme.TrainerColors

/**
 * How it went (D24), for the selected day: a compact day selector, the pain log with its advice under it (so the
 * advice never moves the pickers), test scores and achievements. The stop announcement runs in the tab host.
 */
@Composable
internal fun HowItWentTab(ui: HomeUi, vm: HomeViewModel, advice: List<PainAdviceLine>, snackbar: SnackbarHostState) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.home_tab_went), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        DaySelector(ui, onSelect = vm::selectDay)
        Column(
            Modifier.fillMaxWidth().background(TrainerColors.Surface, RoundedCornerShape(8.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            PainLogSlot(ui.safety.copy, ui.state, ui.selectedDay, vm::edit)
            PainAdviceSlot(advice, Modifier.animateContentSize())
        }
        ScoresSlot(ui.programme, ui.state, vm::edit)
        AchievementsSlot(ui.programme, ui.state, vm::edit, snackbar = snackbar)
        Spacer(Modifier.height(96.dp))
    }
}

/** Previous and next day (across weeks) around the selected day's title and line; the day read out on a change. */
@Composable
private fun DaySelector(ui: HomeUi, onSelect: (Int) -> Unit) {
    val fmt = rememberDayFormat()
    val prev = HomeNav.stepDay(ui.programme, ui.selectedDay.index, -1)
    val next = HomeNav.stepDay(ui.programme, ui.selectedDay.index, 1)
    Row(
        Modifier.fillMaxWidth().background(TrainerColors.Surface, RoundedCornerShape(8.dp)).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { prev?.let(onSelect) }, enabled = prev != null, modifier = Modifier.size(48.dp)) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = stringResource(R.string.home_went_prev_day))
        }
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(ui.selectedDay.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(dayLine(ui, fmt), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        }
        IconButton(onClick = { next?.let(onSelect) }, enabled = next != null, modifier = Modifier.size(48.dp)) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = stringResource(R.string.home_went_next_day))
        }
    }
}
