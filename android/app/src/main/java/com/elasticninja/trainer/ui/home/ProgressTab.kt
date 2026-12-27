package com.elasticninja.trainer.ui.home

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.ui.postrun.RidingTips
import com.elasticninja.trainer.ui.theme.TrainerColors
import java.time.LocalDate

/**
 * Progress (D24): the title (with the name if set), the caution banner, the set-aside notice, the count line, a
 * button to today's exercises ([onOpenToday]), the trail map, the safety notes and the riding tip. A map tap goes to [onOpenDay],
 * which selects the day and opens Exercises. [bottom] is the room left for an open timer.
 */
@Composable
internal fun ProgressTab(
    ui: HomeUi, vm: HomeViewModel, dayRunActive: Boolean, bottom: Dp, onOpenDay: (Int) -> Unit, onOpenToday: () -> Unit,
) {
    val fmt = rememberDayFormat()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val choices by vm.programmes.collectAsStateWithLifecycle()
    val name = settings.name.trim()
    val title = if (name.isEmpty()) ui.programme.title else stringResource(R.string.settings_title_with_name, name, ui.programme.title)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        CautionBanner(choices.firstOrNull { it.selected }, R.string.settings_caution_banner_home)
        if (ui.setAside) Text(
            stringResource(R.string.home_set_aside),
            Modifier.fillMaxWidth().border(2.dp, TrainerColors.Accent, RoundedCornerShape(8.dp)).padding(12.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyLarge,
        )
        // Not live during a day run: the run's header is then the one thing that speaks at a change (D22, D23).
        Text(countLine(ui, fmt), if (dayRunActive) Modifier else Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.titleMedium)
        HomeNav.startLabel(ui.programme, ui.state, ui.today)?.let { start ->
            val label = when (start) {
                StartLabel.START_TODAY -> R.string.home_start_today
                StartLabel.SEE_TODAY -> R.string.home_see_today
                StartLabel.OPEN_NEXT -> R.string.home_open_next
            }
            Button(onClick = onOpenToday, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Text(stringResource(label), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            }
        }
        TrailMapSlot(ui.programme, ui.state.done, ui.selectedDay.index, onSelectDay = onOpenDay)
        SafetySlot(ui.safety.panel, Modifier.padding(top = 12.dp))
        RidingTips()
        Spacer(Modifier.height(bottom))
    }
}

@Composable
private fun countLine(ui: HomeUi, fmt: (LocalDate) -> String): String = when {
    ui.total > 0 && ui.completed == ui.total -> stringResource(R.string.home_count_all, ui.total)
    ui.readyToRideFrom != null -> stringResource(R.string.home_count_ready, ui.completed, ui.total, fmt(ui.readyToRideFrom))
    else -> stringResource(R.string.home_count, ui.completed, ui.total)
}
