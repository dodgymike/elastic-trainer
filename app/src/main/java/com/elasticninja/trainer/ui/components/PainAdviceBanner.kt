package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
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
 * The day card's advice banner (the page's role="status" alert above the exercises). It warns, never blocks.
 * [fallbackStop] adds the generic stop line when the copy is missing and a score is above 5. Hidden when empty.
 */
@Composable
fun PainAdviceBanner(lines: List<PainAdviceLine>, fallbackStop: Boolean, modifier: Modifier = Modifier) {
    val shown = bannerLines(lines, fallbackStop, stringResource(R.string.safety_generic_stop))
    if (shown.isEmpty()) return
    Column(modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (line in shown) AdviceRow(line)
    }
}

/** Stop lines first; the generic stop is added only when no stop line is already shown. */
internal fun bannerLines(lines: List<PainAdviceLine>, fallbackStop: Boolean, genericStop: String): List<PainAdviceLine> {
    val withFallback = if (fallbackStop && lines.none { it.stop }) lines + PainAdviceLine("", 0, true, "", genericStop) else lines
    return withFallback.sortedByDescending { it.stop }
}

@Composable
private fun AdviceRow(line: PainAdviceLine) {
    val bg = if (line.stop) TrainerColors.AccentFill else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (line.stop) TrainerColors.OnAccent else MaterialTheme.colorScheme.onSurface
    val kind = stringResource(if (line.stop) R.string.pain_advice_stop else R.string.pain_advice_caution)
    Surface(shape = RoundedCornerShape(12.dp), color = bg, contentColor = fg, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top) {
            Icon(if (line.stop) Icons.Filled.Warning else Icons.Filled.Info, contentDescription = kind,
                modifier = Modifier.size(24.dp))
            Text(
                buildAnnotatedString {
                    if (line.heading.isNotEmpty()) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(line.heading) }
                        append(' ')
                    }
                    append(line.text)
                },
                style = if (line.stop) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
            )
        }
    }
}
