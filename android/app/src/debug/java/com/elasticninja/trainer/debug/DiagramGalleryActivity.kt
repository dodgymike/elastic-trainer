package com.elasticninja.trainer.debug

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.data.handover.HandoverProgrammeLoader
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.data.handover.parseHandoverPoses
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.ui.components.ExerciseDiagram
import com.elasticninja.trainer.ui.components.diagramFor
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerTheme

/**
 * Debug-only gallery of [ExerciseDiagram]s in day-card-width cards, one column. Default: invented
 * fixtures. `--ez asset true` (plus `--ez gym true`) shows the bundled poses unlabelled;
 * `--ez animate true` alternates frames.
 */
class DiagramGalleryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val animate = intent.getBooleanExtra("animate", false)
        val items: List<Pair<String, List<PoseFrame>>> = if (intent.getBooleanExtra("asset", false)) {
            val poses = assets.open(HandoverProgrammeLoader.POSES_ASSET).use { parseHandoverPoses(it.readBytes().decodeToString()) }
            val mode = if (intent.getBooleanExtra("gym", false)) Mode.GYM else Mode.HOME
            poses?.diagrams?.keys?.filterNot { it.endsWith("_g") }.orEmpty().sorted().mapIndexedNotNull { i, k ->
                diagramFor(poses, k, mode)?.let { "#${i + 1}" to it }
            }
        } else DiagramFixtures.all
        setContent { TrainerTheme { Gallery(items, animate) } }
    }
}

@Composable
private fun Gallery(items: List<Pair<String, List<PoseFrame>>>, animate: Boolean) {
    Surface(Modifier.fillMaxSize(), color = TrainerColors.Background) {
        // Same horizontal padding and card shape as the progress screen's day cards.
        LazyColumn(
            modifier = Modifier.safeDrawingPadding(),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items) { (label, frames) ->
                Surface(color = TrainerColors.Surface, shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(label, style = MaterialTheme.typography.titleMedium)
                        ExerciseDiagram(frames, Modifier.fillMaxWidth().padding(top = 8.dp), animate = animate,
                            contentDescription = "Diagram of $label")
                    }
                }
            }
        }
    }
}

@Preview(widthDp = 360, heightDp = 800)
@Composable
private fun GalleryPreview() = TrainerTheme { Gallery(DiagramFixtures.all, animate = false) }
