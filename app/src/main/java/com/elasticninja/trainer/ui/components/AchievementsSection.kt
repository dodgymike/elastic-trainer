package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.domain.progress.Achievements
import com.elasticninja.trainer.domain.progress.AutoAchievement
import com.elasticninja.trainer.domain.progress.CustomAchievement
import com.elasticninja.trainer.ui.theme.TrainerColors
import kotlinx.coroutines.launch

/** Soft UI cap on the owner's own goals; the domain has none. */
const val MAX_CUSTOM_ACHIEVEMENTS = 100

/** Counter shows once the draft is within this many characters of the limit. */
private const val COUNTER_FROM = 60

/** Generic label for an auto achievement id ("first-day", "week-N", "all-days"). */
@Composable
fun autoAchievementLabel(id: String): String = when {
    id == Achievements.FIRST_DAY -> stringResource(R.string.ach_first_day)
    id == Achievements.ALL_DAYS -> stringResource(R.string.ach_all_days)
    id.startsWith("week-") -> stringResource(R.string.ach_week, id.removePrefix("week-").toIntOrNull() ?: 0)
    else -> id
}

/**
 * Auto rows are read-only. Removing a goal calls [onRemoveCustom], then offers Undo on [snackbar] (the host
 * provides the SnackbarHost and owns the scope if Undo must survive leaving the screen); Undo calls [onUndoRemove] with the old index and goal (see Achievements.restoreCustom).
 */
@Composable
fun AchievementsSection(
    auto: List<AutoAchievement>,
    autoLabel: @Composable (id: String) -> String,
    own: List<String>,
    ownTicked: Set<Int>,
    custom: List<CustomAchievement>,
    onToggleOwn: (index: Int) -> Unit,
    onAddCustom: (text: String) -> Unit,
    onToggleCustom: (index: Int) -> Unit,
    onRemoveCustom: (index: Int) -> Unit,
    modifier: Modifier = Modifier,
    snackbar: SnackbarHostState? = null,
    onUndoRemove: (index: Int, goal: CustomAchievement) -> Unit = { _, _ -> },
) {
    val scope = rememberCoroutineScope()
    val undo by rememberUpdatedState(onUndoRemove)
    val removedMsg = stringResource(R.string.ach_removed)
    val undoLabel = stringResource(R.string.ach_undo)
    Column(modifier.widthIn(max = 600.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Heading(stringResource(R.string.ach_title), MaterialTheme.typography.titleLarge)
        auto.forEach { a ->
            val state = stringResource(if (a.unlocked) R.string.ach_earned else R.string.ach_not_yet)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics(mergeDescendants = true) { stateDescription = state },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = a.unlocked, onCheckedChange = null,
                    colors = CheckboxDefaults.colors(checkedColor = TrainerColors.Done),
                )
                Text(
                    autoLabel(a.id), style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (a.unlocked) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
        if (own.isNotEmpty()) {
            Heading(stringResource(R.string.ach_own_title), MaterialTheme.typography.titleMedium, Modifier.padding(top = 8.dp))
            own.forEachIndexed { i, text -> CheckRow(text, i in ownTicked, Modifier) { onToggleOwn(i) } }
        }
        if (custom.isNotEmpty()) Heading(stringResource(R.string.ach_custom_title), MaterialTheme.typography.titleMedium, Modifier.padding(top = 8.dp))
        custom.forEachIndexed { i, c ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CheckRow(c.text, c.on, Modifier.weight(1f)) { onToggleCustom(i) }
                val rm = stringResource(R.string.ach_remove, c.text)
                IconButton(
                    onClick = {
                        onRemoveCustom(i)
                        if (snackbar != null) scope.launch {
                            snackbar.currentSnackbarData?.dismiss()
                            if (snackbar.showSnackbar(removedMsg, undoLabel, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) undo(i, c)
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Icon(Icons.Filled.Close, contentDescription = rm) }
            }
        }
        if (custom.size >= MAX_CUSTOM_ACHIEVEMENTS) {
            Text(stringResource(R.string.ach_cap_reached, MAX_CUSTOM_ACHIEVEMENTS), style = MaterialTheme.typography.bodyMedium)
        } else {
            Heading(stringResource(R.string.ach_new_title), MaterialTheme.typography.titleMedium, Modifier.padding(top = 8.dp))
            var draft by remember { mutableStateOf("") }
            val add = { if (draft.isNotBlank()) { onAddCustom(draft); draft = "" } }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.replace('\n', ' ').take(Achievements.MAX_CUSTOM_CHARS) },
                    label = { Text(stringResource(R.string.ach_add_hint), maxLines = 1) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                    supportingText = if (draft.length >= COUNTER_FROM) {
                        { Text(stringResource(R.string.ach_counter, draft.length, Achievements.MAX_CUSTOM_CHARS)) }
                    } else null,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = { add() }, enabled = draft.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.ach_add))
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String, style: androidx.compose.ui.text.TextStyle, modifier: Modifier = Modifier) =
    Text(text, style = style, modifier = modifier.semantics { heading() })

@Composable
private fun CheckRow(label: String, checked: Boolean, modifier: Modifier, onToggle: () -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
            .semantics(mergeDescendants = true) { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 12.dp).clearAndSetSemantics { })
    }
}
