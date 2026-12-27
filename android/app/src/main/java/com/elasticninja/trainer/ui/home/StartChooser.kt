package com.elasticninja.trainer.ui.home

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.ui.theme.TrainerColors

/**
 * "What do you want to do?" (ET-69, D39): the first screen on a fresh open. One large card per choice; each card is
 * one TalkBack button that reads its title and subtitle. The column scrolls, so it fits at font scale 2 and in landscape.
 */
@Composable
fun StartChooser(
    onToday: () -> Unit,
    onPostRun: (PostRunSession) -> Unit,
    onProgress: () -> Unit,
    showPostRun: Boolean = StartFeatures.POST_RUN,
) {
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.start_title), Modifier.semantics { heading() }.padding(bottom = 8.dp),
                style = MaterialTheme.typography.headlineLarge, color = TrainerColors.Text,
            )
            StartChoice(Icons.Filled.FitnessCenter, R.string.start_today, null, onToday)
            if (showPostRun) {
                StartChoice(Icons.AutoMirrored.Filled.DirectionsRun, R.string.start_post_run_full, R.string.start_post_run_full_time) {
                    onPostRun(PostRunSession.FULL)
                }
                StartChoice(Icons.Filled.Timer, R.string.start_post_run_short, R.string.start_post_run_short_time) {
                    onPostRun(PostRunSession.SHORT)
                }
            }
            StartChoice(Icons.Filled.Map, R.string.start_progress, null, onProgress)
        }
    }
}

@Composable
private fun StartChoice(icon: ImageVector, @StringRes title: Int, @StringRes subtitle: Int?, onClick: () -> Unit) {
    // Card(onClick) merges its texts into one button, so TalkBack hears the title and the subtitle together.
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = TrainerColors.Surface, contentColor = TrainerColors.Text),
        border = BorderStroke(1.dp, TrainerColors.Outline),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 88.dp).padding(horizontal = 20.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, contentDescription = null, tint = TrainerColors.Text, modifier = Modifier.size(36.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(title), style = MaterialTheme.typography.titleLarge, color = TrainerColors.Text)
                subtitle?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyLarge, color = TrainerColors.TextMuted) }
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = TrainerColors.TextMuted, modifier = Modifier.size(28.dp))
        }
    }
}
