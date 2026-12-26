package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.ui.theme.TrainerColors

/**
 * The day card's advice (the page's status alert above the exercises). It warns, never blocks; hidden when [lines]
 * is empty. Not a live region (D16): when stop advice appears, TalkBack hears only a generic sentence, never an
 * area or score. It also announces on first show when a stop line already exists. With [announce] true, call it on
 * every composition (even with no lines) and key it by day index (`key(day.index) { ... }`) so one day's state never
 * carries to another. A host whose banner can scroll out of composition (a LazyColumn) passes false and runs
 * [PainStopAnnouncer] outside the list instead. Place it where its height changes do not move the pickers.
 */
@Composable
fun PainAdviceBanner(lines: List<PainAdviceLine>, modifier: Modifier = Modifier, announce: Boolean = true, stopModifier: Modifier = Modifier) {
    if (announce) PainStopAnnouncer(lines)
    val shown = bannerLines(lines)
    if (shown.isEmpty()) return
    Column(modifier.widthIn(max = 600.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // [stopModifier] goes on the first stop row only (a host's scroll and focus target).
        shown.forEachIndexed { i, line -> if (line.stop) StopRow(line, if (i == 0) stopModifier else Modifier) else CautionRow(line) }
    }
}

/**
 * Says the generic stop sentence when an area gains stop advice (or on first composition with stop advice). Draws
 * nothing. Keep it composed whatever the scroll position, keyed by day index.
 */
@Composable
fun PainStopAnnouncer(lines: List<PainAdviceLine>) {
    val stopKeys = lines.filter { it.stop }.map { it.areaId }.toSet()
    val view = LocalView.current
    val announcement = stringResource(R.string.pain_stop_announcement)
    var seen by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(stopKeys) {
        val before = seen.split(',').filter { it.isNotEmpty() }.toSet()
        seen = stopKeys.joinToString(",")
        if (stopAdded(before, stopKeys)) @Suppress("DEPRECATION") view.announceForAccessibility(announcement)
    }
}

/** Stop lines first, keeping area order within each group. */
internal fun bannerLines(lines: List<PainAdviceLine>): List<PainAdviceLine> = lines.sortedByDescending { it.stop }

/** True when an area has stop advice it did not have before. */
internal fun stopAdded(before: Set<String>, after: Set<String>): Boolean = !before.containsAll(after)

@Composable
private fun StopRow(line: PainAdviceLine, modifier: Modifier = Modifier) {
    Surface(shape = RoundedCornerShape(12.dp), color = TrainerColors.AccentFill, contentColor = TrainerColors.OnAccent,
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(32.dp))
                Text(stringResource(R.string.pain_advice_stop), style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold)
            }
            AdviceText(line)
        }
    }
}

@Composable
private fun CautionRow(line: PainAdviceLine) {
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top) {
            Icon(Icons.Filled.Info, contentDescription = stringResource(R.string.pain_advice_caution), modifier = Modifier.size(24.dp))
            AdviceText(line)
        }
    }
}

/** Same body size for stop and caution, so caution is never the larger text. */
@Composable
private fun AdviceText(line: PainAdviceLine) {
    Text(
        buildAnnotatedString {
            if (line.heading.isNotEmpty()) {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(line.heading) }
                append(' ')
            }
            append(line.text)
        },
        style = MaterialTheme.typography.bodyLarge,
    )
}
