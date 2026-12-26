package com.elasticninja.trainer.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class WeekShape { Circle, Square, Diamond, Triangle, Hexagon }

/** Colour and shape per week, so weeks differ without relying on colour alone. */
data class WeekStyle(val color: Color, val shape: WeekShape) {
    companion object {
        private val styles = listOf(
            WeekStyle(TrainerColors.Week1, WeekShape.Circle),
            WeekStyle(TrainerColors.Week2, WeekShape.Square),
            WeekStyle(TrainerColors.Week3, WeekShape.Diamond),
            WeekStyle(TrainerColors.Week4, WeekShape.Triangle),
        )

        /** 1-based week; weeks 5 and up get a neutral outlined hexagon. */
        fun forWeek(week: Int): WeekStyle = styles.getOrNull(week - 1) ?: WeekStyle(TrainerColors.Text, WeekShape.Hexagon)
    }
}

@Composable
fun WeekMarker(week: Int, filled: Boolean, size: Dp = 24.dp, modifier: Modifier = Modifier) {
    // Decorative: the "Week N of M" text beside it carries the meaning for TalkBack.
    val style = WeekStyle.forWeek(week)
    Canvas(modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val pad = w * 0.08f
        val path = Path().apply {
            when (style.shape) {
                WeekShape.Diamond -> {
                    moveTo(w / 2, pad); lineTo(w - pad, h / 2); lineTo(w / 2, h - pad); lineTo(pad, h / 2); close()
                }
                WeekShape.Triangle -> {
                    moveTo(w / 2, pad); lineTo(w - pad, h - pad); lineTo(pad, h - pad); close()
                }
                WeekShape.Hexagon -> {
                    moveTo(w / 2, pad)
                    lineTo(w - pad, h * 0.28f); lineTo(w - pad, h * 0.72f)
                    lineTo(w / 2, h - pad); lineTo(pad, h * 0.72f); lineTo(pad, h * 0.28f); close()
                }
                else -> Unit
            }
        }
        val stroke = Stroke(width = w * 0.12f, join = StrokeJoin.Round)
        val inner = Size(w - 2 * pad, h - 2 * pad)
        when (style.shape) {
            WeekShape.Circle -> if (filled) drawCircle(style.color, w / 2 - pad) else drawCircle(style.color, w / 2 - pad - stroke.width / 2, style = stroke)
            WeekShape.Square -> if (filled) drawRect(style.color, Offset(pad, pad), inner) else drawRect(style.color, Offset(pad + stroke.width / 2, pad + stroke.width / 2), Size(inner.width - stroke.width, inner.height - stroke.width), style = stroke)
            else -> if (filled && style.shape != WeekShape.Hexagon) drawPath(path, style.color) else drawPath(path, style.color, style = stroke)
        }
    }
}
