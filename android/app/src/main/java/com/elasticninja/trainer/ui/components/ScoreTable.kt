package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.domain.progress.ScoreRow
import com.elasticninja.trainer.domain.progress.TestScores
import com.elasticninja.trainer.ui.theme.TrainerType

/** The score cell's input rules. Pure. The UI takes no negatives (the page's min=0); the domain still computes them. */
object ScoreInput {
    const val MAX_CHARS = 8
    private val VALID = Regex("""^-?(\d+(\.\d+)?|\.\d+)([eE][+-]?\d+)?$""")

    /** ',' becomes '.', capped at [MAX_CHARS]. */
    fun display(raw: String): String = raw.replace(',', '.').take(MAX_CHARS)

    /** What is stored: the displayed text if it is a plain finite number, else "". */
    fun sanitise(raw: String): String =
        display(raw).let { if (VALID.matches(it) && it.toDoubleOrNull()?.isFinite() == true) it else "" }

    /** The next field text for an edit from [old] to [new]: digits and one '.', else the edit is rejected (old kept). */
    fun filter(old: String, new: String): String {
        val cleaned = new.replace(',', '.').filter { it in '0'..'9' || it == '.' }
        return if (cleaned.count { it == '.' } > 1 || cleaned.length > MAX_CHARS) old else cleaned
    }

    /** A trailing '.' is dropped ("1." is stored and settles as "1"). */
    fun settle(text: String): String = text.trimEnd('.')

    /** What to store for the text being typed. */
    fun commit(text: String): String = sanitise(settle(text))

    /** Focused: the user's text wins; a late [stored] from the repository must not eat keystrokes. */
    fun shown(local: String, stored: String, focused: Boolean): String = if (focused) local else stored
}

/**
 * Editable results table: one card per test with Start, Halfway, Finish cells and the computed Change.
 * [intro] is shown above the cards. Host notes: the Safety section goes straight after this table, and the host
 * must clearFocus() before Clear all or a programme switch (a focused cell ignores the stored value).
 */
@Composable
fun ScoreTable(
    rows: List<ScoreRow>,
    onEdit: (key: String, column: Int, text: String) -> Unit,
    modifier: Modifier = Modifier,
    intro: String? = null,
) {
    val stack = LocalDensity.current.fontScale > 1.3f
    Column(modifier.widthIn(max = 600.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (intro != null) Text(intro, style = MaterialTheme.typography.bodyLarge)
        rows.forEach { r ->
            key(r.key) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(r.name, style = MaterialTheme.typography.titleMedium)
                        val sub = when {
                            r.area.isNotBlank() && r.unit.isNotBlank() -> stringResource(R.string.scores_subtitle, r.area, r.unit)
                            r.unit.isNotBlank() -> stringResource(R.string.scores_subtitle_unit, r.unit)
                            else -> r.area
                        }
                        if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val cols = listOf(
                            Triple(TestScores.START, stringResource(R.string.scores_start), r.start),
                            Triple(TestScores.HALFWAY, stringResource(R.string.scores_halfway), r.halfway),
                            Triple(TestScores.FINISH, stringResource(R.string.scores_finish), r.finish),
                        )
                        if (stack) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                cols.forEach { (c, l, v) -> ScoreCell(r, l, c, v, Modifier.fillMaxWidth()) { onEdit(r.key, c, it) } }
                            }
                        } else {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                cols.forEach { (c, l, v) -> ScoreCell(r, l, c, v, Modifier.weight(1f)) { onEdit(r.key, c, it) } }
                            }
                        }
                        ChangeLine(r)
                    }
                }
            }
        }
    }
}

@Composable
private fun ChangeLine(r: ScoreRow) {
    if (r.change.isBlank()) {
        val none = stringResource(R.string.scores_change_none)
        Text(none, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val label = stringResource(R.string.scores_change)
    val magnitude = r.change.removePrefix("+").removePrefix("-")
    val spoken = when {
        r.change.startsWith("-") -> stringResource(R.string.scores_change_down, label, magnitude, r.unit)
        r.change.startsWith("+") -> stringResource(R.string.scores_change_up, label, magnitude, r.unit)
        else -> stringResource(R.string.scores_change_same, label)
    }.trim()
    Column(Modifier.clearAndSetSemantics { contentDescription = spoken }) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            stringResource(R.string.scores_change_value, r.change, r.unit).trim(),
            style = TrainerType.Stat,
        )
    }
}

@Composable
private fun ScoreCell(row: ScoreRow, label: String, column: Int, stored: String, modifier: Modifier, onChange: (String) -> Unit) {
    var local by remember(row.key, column) { mutableStateOf(stored) }
    var focused by remember(row.key, column) { mutableStateOf(false) }
    val desc = if (row.unit.isBlank()) stringResource(R.string.scores_cell_desc_no_unit, row.name, label)
    else stringResource(R.string.scores_cell_desc, row.name, label, row.unit)
    OutlinedTextField(
        value = ScoreInput.shown(local, stored, focused),
        onValueChange = {
            local = ScoreInput.filter(local, it)
            onChange(ScoreInput.commit(local))
        },
        label = { Text(label, maxLines = 1) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier.heightIn(min = 56.dp)
            .onFocusChanged { s ->
                if (s.isFocused && !focused) local = stored
                if (!s.isFocused && focused) {
                    val t = ScoreInput.settle(local)
                    if (t != local) { local = t; onChange(ScoreInput.commit(t)) }
                }
                focused = s.isFocused
            }
            .semantics { contentDescription = desc },
    )
}
