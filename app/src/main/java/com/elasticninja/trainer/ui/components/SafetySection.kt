package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.domain.safety.SafetyPanel
import com.elasticninja.trainer.domain.safety.SafetyRule

/** The safety panel: title, rules, an emphasised urgent card and the not-treatment line. All text comes from [panel]. */
@Composable
fun SafetySection(panel: SafetyPanel, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(panel.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        panel.rules.forEach { RuleBlock(it) }
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        ) {
            Column(Modifier.padding(12.dp)) { RuleBlock(panel.urgent) }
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
