package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.domain.progress.PainEntry
import com.elasticninja.trainer.domain.progress.PainLog

/**
 * The day card's pain log: a 0-10 picker per area (plus "not logged") and a note. Labels come from [copy],
 * or generic strings when it is null. [previous] is the previous programme day's entry, shown for comparison.
 */
@Composable
fun PainLogCard(
    copy: PainCopy?,
    entry: PainEntry?,
    previous: PainEntry?,
    onChange: (PainEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val current = entry ?: PainEntry()
    val notLogged = copy?.notLogged ?: stringResource(R.string.safety_fallback_not_logged)
    val labels = (0..1).map { i -> copy?.areas?.getOrNull(i)?.logLabel ?: stringResource(R.string.pain_area_fallback, i + 1) }
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.pain_log_title), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            ScorePicker(labels[0], notLogged, current.area1, previous?.area1) { onChange(current.copy(area1 = it)) }
            ScorePicker(labels[1], notLogged, current.area2, previous?.area2) { onChange(current.copy(area2 = it)) }
            OutlinedTextField(
                value = current.note,
                onValueChange = { onChange(current.copy(note = it.take(PainLog.MAX_NOTE_CHARS))) },
                label = { Text(stringResource(R.string.pain_note_label)) },
                supportingText = { Text(stringResource(R.string.pain_note_count, current.note.length, PainLog.MAX_NOTE_CHARS)) },
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScorePicker(label: String, notLogged: String, value: Int?, previous: Int?, onPick: (Int?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.pain_previous_day, previous?.toString() ?: notLogged),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // Wraps at large font scales; each option is at least 48dp square.
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val options = listOf<Int?>(null) + PainLog.SCORES.toList()
            for (o in options) {
                val text = o?.toString() ?: notLogged
                val desc = stringResource(R.string.pain_score_option, label, text)
                ScoreOption(text, selected = o == value, description = desc) { onPick(o) }
            }
        }
    }
}

@Composable
private fun ScoreOption(text: String, selected: Boolean, description: String, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) scheme.primary else scheme.surface,
        contentColor = if (selected) scheme.onPrimary else scheme.onSurface,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) scheme.primary else scheme.outline),
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = description },
    ) {
        Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
            Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
        }
    }
}
