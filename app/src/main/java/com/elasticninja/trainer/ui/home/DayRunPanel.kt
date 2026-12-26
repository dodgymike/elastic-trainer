package com.elasticninja.trainer.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.timer.ChainInfo
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType

// The timer panel's ink colours (TimerPanel.kt), repeated so that file stays untouched by ET-48.
private val OnInk = Color.White
private val OnInkMuted = Color(0xFFC9D6DF)

/** The day's one secondary action (D22): outlined, so it never competes with a card's filled Start. */
@Composable
fun DayRunButton(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val spoken = pluralStringResource(R.plurals.dayrun_button_label, count, count)
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).semantics { contentDescription = spoken },
        border = BorderStroke(1.dp, TrainerColors.Text),
    ) {
        Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = TrainerColors.Text, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.dayrun_button), color = TrainerColors.Text, fontWeight = FontWeight.Bold)
    }
}

/** Under the per-exercise figures: which exercise of the day, its tip, and the whole run's elapsed and time left. */
@Composable
fun ColumnScope.DayRunOverall(chain: ChainInfo, finished: Boolean) {
    val o = DayRun.overall(chain)
    if (finished) {
        Text(
            pluralStringResource(R.plurals.dayrun_done, o.count, o.ticked, o.count),
            color = OnInk, style = MaterialTheme.typography.titleMedium,
        )
        return
    }
    Text(
        stringResource(if (chain.transition) R.string.dayrun_up_next else R.string.dayrun_exercise_n, o.number, o.count),
        color = OnInkMuted, style = MaterialTheme.typography.labelLarge,
    )
    chain.tip?.let { Text(it, color = OnInk, style = MaterialTheme.typography.bodyLarge) }
    val elapsed = TimerPanelModel.clock(o.elapsedSeconds)
    val left = TimerPanelModel.clock(o.leftSeconds)
    val spoken = stringResource(R.string.dayrun_overall_spoken, o.number, o.count, elapsed, left)
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken }, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Column {
            Text(stringResource(R.string.dayrun_day_elapsed), color = OnInkMuted, style = MaterialTheme.typography.labelLarge)
            Text(elapsed, color = OnInk, style = TrainerType.Stat)
        }
        Column {
            Text(stringResource(R.string.dayrun_day_left), color = OnInkMuted, style = MaterialTheme.typography.labelLarge)
            Text(left, color = OnInk, style = TrainerType.Stat)
        }
    }
}
