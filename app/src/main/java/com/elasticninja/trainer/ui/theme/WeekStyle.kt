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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class WeekShape { Circle, Square, Diamond, Triangle }

/** Colour and shape per week, so weeks differ without relying on colour alone. */
data class WeekStyle(val color: Color, val shape: WeekShape) {
    companion object {
        private val styles = listOf(
            WeekStyle(Color(0xFF187A43), WeekShape.Circle),
            WeekStyle(Color(0xFF1C5BB8), WeekShape.Square),
            WeekStyle(Color(0xFF15191D), WeekShape.Diamond),
            WeekStyle(Color(0xFFC23C0D), WeekShape.Triangle),
        )

        /** 1-based week; weeks beyond 4 cycle through the same four styles. */
        fun forWeek(week: Int): WeekStyle = styles[Math.floorMod(week - 1, styles.size)]
    }
}

@Composable
fun WeekMarker(week: Int, filled: Boolean, size: Dp = 24.dp, modifier: Modifier = Modifier) {
    val style = WeekStyle.forWeek(week)
    Canvas(modifier.size(size).semantics { contentDescription = "Week $week" }) {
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
                else -> Unit
            }
        }
        val stroke = Stroke(width = w * 0.12f)
        val inner = Size(w - 2 * pad, h - 2 * pad)
        when (style.shape) {
            WeekShape.Circle -> if (filled) drawCircle(style.color, w / 2 - pad) else drawCircle(style.color, w / 2 - pad - stroke.width / 2, style = stroke)
            WeekShape.Square -> if (filled) drawRect(style.color, Offset(pad, pad), inner) else drawRect(style.color, Offset(pad + stroke.width / 2, pad + stroke.width / 2), Size(inner.width - stroke.width, inner.height - stroke.width), style = stroke)
            else -> if (filled) drawPath(path, style.color) else drawPath(path, style.color, style = stroke)
        }
    }
}
