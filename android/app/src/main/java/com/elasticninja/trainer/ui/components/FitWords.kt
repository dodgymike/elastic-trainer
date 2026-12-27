package com.elasticninja.trainer.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp

/**
 * [style], shrunk just enough for the longest word of [text] to fit [maxWidth] on one line (D23); with [wholeLine]
 * the whole text must fit. Never below 40% of the size, and unchanged when there is no room to measure against.
 */
@Composable
fun fitWords(text: String, style: TextStyle, maxWidth: Dp, wholeLine: Boolean = false): TextStyle {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val widest = remember(text, style, density.density, density.fontScale, wholeLine) {
        val parts = if (wholeLine) listOf(text) else text.split(' ').filter { it.isNotEmpty() }
        parts.maxOfOrNull { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width } ?: 0
    }
    val room = with(density) { maxWidth.toPx() }
    if (widest <= 0 || room <= 0f || widest <= room) return style
    val k = (room / widest * 0.97f).coerceAtLeast(0.4f) // a little slack for rounding
    return style.copy(fontSize = style.fontSize * k, lineHeight = if (style.lineHeight.isSp) style.lineHeight * k else style.lineHeight)
}
