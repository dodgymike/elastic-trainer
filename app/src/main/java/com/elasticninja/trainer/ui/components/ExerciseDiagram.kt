package com.elasticninja.trainer.ui.components

import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.ui.theme.TrainerColors

/** Page diagram colours: ink and flag come from the theme; ghost, ground and prop greys are the page's own. */
private object DiagramColors {
    val Cell = TrainerColors.Background
    val Near = TrainerColors.Text
    val Far = Color(0xFF8BA3B3)
    val Ground = Color(0xFFB3C6D3)
    val Prop = Color(0xFF6D8594)
    val Flag = TrainerColors.Accent
}

/**
 * Stick-figure frames for one exercise, as on the designer page: square snow cells side by side,
 * with "Seen from above" under top-down figures. [animate] alternates two frames in one cell
 * instead, unless the system has animations removed.
 */
@Composable
fun ExerciseDiagram(
    poses: List<PoseFrame>,
    modifier: Modifier = Modifier,
    animate: Boolean = false,
    contentDescription: String,
) {
    if (poses.isEmpty()) return
    val shapes = remember(poses) { poses.map(DiagramGeometry::shapes) }
    val alternate = animate && shapes.size > 1 && animationsEnabled()
    val caption = if (!poses.first().ground) stringResource(R.string.diagram_seen_from_above) else null
    val description = listOfNotNull(contentDescription, caption).joinToString(". ")
    Column(modifier.clearAndSetSemantics { this.contentDescription = description; role = Role.Image }) {
        val cellCount = if (alternate) 1 else shapes.size
        val canvas = Modifier.fillMaxWidth().aspectRatio(DiagramGeometry.aspectRatio(cellCount))
        if (alternate) {
            val phase = rememberInfiniteTransition(label = "diagram").animateFloat(
                initialValue = 0f, targetValue = 1f, label = "phase",
                animationSpec = infiniteRepeatable(tween(CYCLE_MS, easing = LinearEasing), RepeatMode.Restart),
            )
            Canvas(canvas) {
                val cell = DiagramGeometry.cells(size.width, size.height, 1).first()
                val w = DiagramGeometry.secondFrameWeight(phase.value)
                drawCell(cell)
                drawFrame(cell, shapes[0], 1f - w)
                drawFrame(cell, shapes[1], w)
            }
        } else {
            Canvas(canvas) {
                DiagramGeometry.cells(size.width, size.height, shapes.size).forEachIndexed { i, cell ->
                    drawCell(cell)
                    drawFrame(cell, shapes[i], 1f)
                }
            }
        }
        if (caption != null) {
            Text(caption, style = MaterialTheme.typography.bodyMedium, color = TrainerColors.TextMuted,
                modifier = Modifier.padding(top = 4.dp))
        }
    }
}

private const val CYCLE_MS = 3200

/** False when the system "Remove animations" setting (animator scale 0) is on. */
@Composable
private fun animationsEnabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember(resolver) { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f }
}

private fun DrawScope.drawCell(cell: Cell) {
    val r = cell.size * DiagramGeometry.CORNER_FRACTION
    drawRoundRect(DiagramColors.Cell, Offset(cell.left, cell.top), Size(cell.size, cell.size), CornerRadius(r, r))
}

private fun DrawScope.drawFrame(cell: Cell, shapes: List<DiagramShape>, alpha: Float) {
    if (alpha <= 0f) return
    val s = cell.size
    fun o(p: UnitPoint) = Offset(p.x * s, p.y * s)
    // Clip to the cell like the page's SVG viewBox.
    translate(cell.left, cell.top) { clipRect(0f, 0f, s, s) {
        shapes.forEach { sh ->
            val color = when (sh.ink) {
                DiagramInk.NEAR -> DiagramColors.Near
                DiagramInk.FAR -> DiagramColors.Far
                DiagramInk.GROUND -> DiagramColors.Ground
                DiagramInk.PROP -> DiagramColors.Prop
                DiagramInk.FLAG -> DiagramColors.Flag
            }
            val style = if (sh.filled) Fill else Stroke(sh.stroke * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
            when (sh) {
                is Dot -> drawCircle(color, sh.radius * s, o(sh.center), alpha, style)
                is Box -> drawRoundRect(color, Offset(sh.left * s, sh.top * s), Size(sh.width * s, sh.height * s),
                    CornerRadius(sh.corner * s, sh.corner * s), style, alpha)
                is Polyline -> drawPath(Path().apply {
                    moveTo(sh.pts[0].x * s, sh.pts[0].y * s)
                    sh.pts.drop(1).forEach { lineTo(it.x * s, it.y * s) }
                }, color, alpha, style)
                is Curve -> drawPath(Path().apply {
                    sh.steps.forEach { st ->
                        when (st) {
                            is MoveTo -> moveTo(st.to.x * s, st.to.y * s)
                            is LineTo -> lineTo(st.to.x * s, st.to.y * s)
                            is QuadTo -> quadraticTo(st.control.x * s, st.control.y * s, st.to.x * s, st.to.y * s)
                        }
                    }
                }, color, alpha, style)
            }
        }
    } }
}
