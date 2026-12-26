package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.domain.safety.SafetyPanel
import com.elasticninja.trainer.domain.safety.SafetyRule

/**
 * The safety panel: title, rules, an urgent card with a warning icon, and the not-treatment line. All text comes
 * from [panel]. Host note: place this straight after the ScoreTable.
 */
@Composable
fun SafetySection(panel: SafetyPanel, modifier: Modifier = Modifier) {
    Column(modifier.widthIn(max = 600.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(panel.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        panel.rules.forEach { RuleBlock(it) }
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
        ) {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Filled.Warning, contentDescription = stringResource(R.string.safety_urgent_icon), tint = MaterialTheme.colorScheme.error)
                RuleBlock(panel.urgent)
            }
        }
        Text(panel.notTreatment, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun RuleBlock(rule: SafetyRule) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(rule.heading, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(rule.body, style = MaterialTheme.typography.bodyLarge)
    }
}
