package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.domain.progress.ScoreRow
import com.elasticninja.trainer.domain.progress.TestScores

/** The score cell's input rules, as the page's number input applies them. Pure. */
object ScoreInput {
    const val MAX_CHARS = 8
    private val VALID = Regex("""^-?(\d+(\.\d+)?|\.\d+)([eE][+-]?\d+)?$""")

    /** What the field shows: ',' becomes '.', capped at [MAX_CHARS]. */
    fun display(raw: String): String = raw.replace(',', '.').take(MAX_CHARS)

    /** What is stored: the displayed text if it is a plain number, else "". */
    fun sanitise(raw: String): String = display(raw).let { if (VALID.matches(it)) it else "" }
}

/** Editable results table: one card per test with Start, Halfway, Finish cells and the computed Change. */
@Composable
fun ScoreTable(
    rows: List<ScoreRow>,
    onEdit: (key: String, column: Int, text: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        rows.forEach { r ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val head = listOf(r.name, r.area).filter { it.isNotBlank() }.joinToString(" · ")
                    Text(head, style = MaterialTheme.typography.titleMedium)
                    if (r.unit.isNotBlank()) Text(r.unit, style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val cols = listOf(
                            TestScores.START to (stringResource(R.string.scores_start) to r.start),
                            TestScores.HALFWAY to (stringResource(R.string.scores_halfway) to r.halfway),
                            TestScores.FINISH to (stringResource(R.string.scores_finish) to r.finish),
                        )
                        cols.forEach { (col, lv) ->
                            ScoreCell(r, lv.first, lv.second, Modifier.weight(1f)) { onEdit(r.key, col, it) }
                        }
                    }
                    val change = r.change.ifBlank { stringResource(R.string.scores_change_none) }
                    val desc = stringResource(R.string.scores_change_desc, r.name, change)
                    Text(
                        stringResource(R.string.scores_change) + ": " + r.change.ifBlank { "-" },
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.semantics { contentDescription = desc },
                    )
                }
            }
        }
    }
}

@Composable
private fun ScoreCell(row: ScoreRow, label: String, stored: String, modifier: Modifier, onChange: (String) -> Unit) {
    var local by remember { mutableStateOf(stored) }
    // A value written elsewhere (the timer) replaces the field; a half-typed "1." stays.
    if (ScoreInput.sanitise(local) != stored) local = stored
    val desc = stringResource(R.string.scores_cell_desc, row.name, label, row.unit)
    OutlinedTextField(
        value = local,
        onValueChange = {
            local = ScoreInput.display(it)
            onChange(ScoreInput.sanitise(it))
        },
        label = { Text(label, maxLines = 1) },
        singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier.heightIn(min = 56.dp).semantics { contentDescription = desc },
    )
}
