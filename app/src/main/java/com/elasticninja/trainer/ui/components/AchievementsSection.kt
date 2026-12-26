package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.domain.progress.Achievements
import com.elasticninja.trainer.domain.progress.AutoAchievement
import com.elasticninja.trainer.domain.progress.CustomAchievement

/** Soft UI cap on the owner's own goals; the domain has none. */
const val MAX_CUSTOM_ACHIEVEMENTS = 100

/** Generic label for an auto achievement id ("first-day", "week-N", "all-days"). */
@Composable
fun autoAchievementLabel(id: String): String = when {
    id == Achievements.FIRST_DAY -> stringResource(R.string.ach_first_day)
    id == Achievements.ALL_DAYS -> stringResource(R.string.ach_all_days)
    id.startsWith("week-") -> stringResource(R.string.ach_week, id.removePrefix("week-").toIntOrNull() ?: 0)
    else -> id
}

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
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.ach_title), style = MaterialTheme.typography.titleLarge)
        auto.forEach { a ->
            val label = autoLabel(a.id)
            val desc = stringResource(if (a.unlocked) R.string.ach_unlocked else R.string.ach_locked, label)
            CheckRow(label, a.unlocked, desc, enabled = false, onToggle = {})
        }
        if (own.isNotEmpty()) {
            Text(stringResource(R.string.ach_own_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
            own.forEachIndexed { i, text -> CheckRow(text, i in ownTicked, text, true) { onToggleOwn(i) } }
        }
        Text(stringResource(R.string.ach_custom_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
        custom.forEachIndexed { i, c ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CheckRow(c.text, c.on, c.text, true, Modifier.weight(1f)) { onToggleCustom(i) }
                val rm = stringResource(R.string.ach_remove, c.text)
                TextButton(onClick = { onRemoveCustom(i) }, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = rm }) {
                    Text("×", style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        if (custom.size >= MAX_CUSTOM_ACHIEVEMENTS) {
            Text(stringResource(R.string.ach_cap_reached, MAX_CUSTOM_ACHIEVEMENTS), style = MaterialTheme.typography.bodyMedium)
        } else {
            var draft by remember { mutableStateOf("") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(Achievements.MAX_CUSTOM_CHARS) },
                    label = { Text(stringResource(R.string.ach_add_hint)) },
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { onAddCustom(draft); draft = "" },
                    enabled = draft.isNotBlank(),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.ach_add)) }
            }
        }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, desc: String, enabled: Boolean, modifier: Modifier = Modifier, onToggle: () -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
            .semantics(mergeDescendants = true) { contentDescription = desc },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 12.dp).clearAndSetSemantics { })
    }
}
