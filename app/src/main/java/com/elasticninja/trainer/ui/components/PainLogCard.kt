package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.domain.progress.PainEntry
import com.elasticninja.trainer.domain.progress.PainLog
import com.elasticninja.trainer.ui.theme.TrainerColors

/**
 * The day card's pain log: a 0-10 grid per area plus "No score", and an optional note. Labels come from [copy],
 * or generic strings when it is null. [previous] is the previous programme day's entry; [dayIndex] (0-based) names
 * that day, and the comparison line is hidden when it is null or 0.
 *
 * Nothing in the card depends on the advice, so the pickers never move when advice changes. Hosts must place
 * [PainAdviceBanner] where its height changes cannot shift the pickers either: below the card, or above it in a
 * container with `animateContentSize` that the user is not scrolling within.
 */
@Composable
fun PainLogCard(
    copy: PainCopy?,
    entry: PainEntry?,
    previous: PainEntry?,
    onChange: (PainEntry) -> Unit,
    modifier: Modifier = Modifier,
    dayIndex: Int? = null,
) {
    val current = entry ?: PainEntry()
    val labels = (0..1).map { i -> copy?.areas?.getOrNull(i)?.logLabel ?: stringResource(R.string.pain_area_fallback, i + 1) }
    val names = (0..1).map { i -> copy?.areas?.getOrNull(i)?.label ?: stringResource(R.string.pain_area_short, i + 1) }
    val prevDay = dayIndex?.takeIf { it > 0 } // 1-based number of the previous day equals this day's index
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.pain_log_title), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.pain_score_hint), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ScorePicker(labels[0], names[0], current.area1, prevDay, previous?.area1) { onChange(current.copy(area1 = it)) }
            ScorePicker(labels[1], names[1], current.area2, prevDay, previous?.area2) { onChange(current.copy(area2 = it)) }
            NoteField(current.note) { onChange(current.copy(note = it)) }
        }
    }
}

@Composable
private fun NoteField(note: String, onNote: (String) -> Unit) {
    var cut by remember { mutableStateOf(false) }
    val left = PainLog.MAX_NOTE_CHARS - note.length
    OutlinedTextField(
        value = note,
        onValueChange = {
            val capped = PainLog.capNote(it)
            cut = capped.length < it.length
            onNote(capped)
        },
        label = { Text(stringResource(R.string.pain_note_label)) },
        supportingText = {
            val parts = listOfNotNull(
                stringResource(R.string.pain_note_private),
                if (cut) stringResource(R.string.pain_note_cut, PainLog.MAX_NOTE_CHARS) else null,
                if (!cut && left <= 100) stringResource(R.string.pain_note_left, left) else null,
            )
            Text(parts.joinToString(" "))
        },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        minLines = 2,
        modifier = Modifier.fillMaxWidth(),
    )
}

private val CELL = 48.dp
private val GAP = 6.dp

/** Columns of at least [CELL] wide that fit [width] with [GAP] between them. */
internal fun gridColumns(width: Dp, cell: Dp = CELL, gap: Dp = GAP): Int = ((width + gap) / (cell + gap)).toInt().coerceAtLeast(1)

@Composable
private fun ScorePicker(label: String, name: String, value: Int?, prevDay: Int?, previous: Int?, onPick: (Int?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        if (prevDay != null) {
            Text(stringResource(R.string.pain_previous_day, prevDay, previous?.toString() ?: stringResource(R.string.pain_not_logged_inline)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(GAP)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val cols = gridColumns(maxWidth)
                Column(verticalArrangement = Arrangement.spacedBy(GAP)) {
                    for (row in PainLog.SCORES.chunked(cols)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                            for (n in row) {
                                ScoreOption(n.toString(), n == value, stringResource(R.string.pain_score_option, name, n.toString()),
                                    Modifier.weight(1f)) { onPick(n) }
                            }
                            repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            ScoreOption(stringResource(R.string.pain_no_score), value == null, stringResource(R.string.pain_no_score_option, name),
                Modifier.fillMaxWidth()) { onPick(null) }
        }
    }
}

/** TalkBack reads [description] with the radio state; the visible number is not announced on its own. */
@Composable
private fun ScoreOption(text: String, selected: Boolean, description: String, modifier: Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val fg = if (selected) Color.White else scheme.onSurface
    Row(
        modifier.heightIn(min = CELL).clip(shape).background(if (selected) TrainerColors.Text else scheme.surface)
            .border(if (selected) 2.dp else 1.dp, if (selected) TrainerColors.Text else scheme.outline, shape)
            // One accessibility node per chip: the label, radio role, state and click, nothing from inside.
            .clearAndSetSemantics {
                contentDescription = description; role = Role.RadioButton; this.selected = selected
                onClick { onClick(); true }
            }
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) Icon(Icons.Filled.Check, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
        Text(text, color = fg, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium, softWrap = false,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
    }
}
