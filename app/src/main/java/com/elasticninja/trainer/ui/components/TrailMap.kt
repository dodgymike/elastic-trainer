package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.WeekShape
import com.elasticninja.trainer.ui.theme.WeekStyle

private val Ice = Color(0xFFC3D5E2)
private val Snow = Color(0xFFFBFDFE)
private val Shade = Color(0xFFE3EDF4)
private val Pine = Color(0xFF2D5A4A)
private const val HIT_DP = 48

/**
 * The designer's trail map: one traverse per week, one marker per day. Done days are filled with
 * the week colour and a tick, [currentDay] gets a ring and the rider. Taps pick the nearest day.
 */
@Composable
fun TrailMap(
    programme: Programme,
    done: Set<Int>,
    currentDay: Int?,
    onDayTap: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val pos = remember(programme) { TrailLayout.positions(programme) }
    val rest = remember(programme) { programme.days.filter { it.restDay }.map { it.index }.toSet() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(TrailLayout.PAGE_W / TrailLayout.PAGE_H)
            .onSizeChanged { size = it }
            .pointerInput(pos, size) {
                detectTapGestures { p ->
                    if (size.width == 0) return@detectTapGestures
                    val reach = with(density) { (HIT_DP / 2).dp.toPx() } / size.width
                    val hit = TrailLayout.nearest(pos, p.x / size.width, p.y / size.height, reach)
                    if (hit != null) onDayTap(hit.index)
                }
            },
    ) {
        Canvas(Modifier.fillMaxWidth().aspectRatio(TrailLayout.PAGE_W / TrailLayout.PAGE_H)) {
            drawTrail(pos, done, currentDay)
        }
        // Accessibility nodes only: touches fall through to the nearest-day tap above.
        pos.forEach { p ->
            val w = with(density) { size.width.toDp() }
            val h = with(density) { size.height.toDp() }
            Box(
                Modifier
                    .offset(w * p.x - (HIT_DP / 2).dp, h * p.y - (HIT_DP / 2).dp)
                    .size(HIT_DP.dp)
                    .semantics {
                        role = Role.Button
                        contentDescription = TrailLayout.describe(p, p.index in done, p.index == currentDay, p.index in rest)
                        onClick { onDayTap(p.index); true }
                    },
            )
        }
    }
}

private fun DrawScope.drawTrail(pos: List<DayPos>, done: Set<Int>, currentDay: Int?) {
    val s = size.width / TrailLayout.PAGE_W
    fun o(x: Float, y: Float) = Offset(x * s, y * s)
    fun poly(vararg v: Float) = Path().apply {
        moveTo(v[0] * s, v[1] * s)
        for (i in 2 until v.size step 2) lineTo(v[i] * s, v[i + 1] * s)
        close()
    }
    drawPath(poly(0f, 400f, 60f, 270f, 120f, 300f, 330f, 60f, 455f, 205f, 540f, 180f, 620f, 330f, 620f, 430f, 0f, 430f), Ice)
    drawPath(poly(0f, 430f, 45f, 330f, 120f, 215f, 178f, 98f, 250f, 72f, 330f, 12f, 385f, 62f, 448f, 100f, 520f, 205f, 600f, 330f, 620f, 430f), Snow)
    drawPath(poly(330f, 12f, 385f, 62f, 448f, 100f, 520f, 205f, 600f, 330f, 620f, 430f, 470f, 430f, 410f, 250f, 372f, 150f), Shade)
    listOf(30f to 405f, 52f to 418f, 592f to 412f, 572f to 424f, 14f to 420f).forEach { (x, y) ->
        drawPath(poly(x, y - 26f, x + 9f, y, x - 9f, y), Pine)
    }
    val byWeek = pos.groupBy { it.week }
    val weeks = byWeek.keys.sorted()
    weeks.forEach { w ->
        val r = byWeek.getValue(w)
        val c = WeekStyle.forWeek(w + 1).color
        val path = Path()
        r.forEachIndexed { i, p ->
            val pt = o(p.x * TrailLayout.PAGE_W, p.y * TrailLayout.PAGE_H)
            if (i == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
        }
        drawPath(path, c, style = Stroke(5f * s, cap = StrokeCap.Round))
        val next = byWeek[w + 1]
        if (next != null && r.isNotEmpty() && next.isNotEmpty()) {
            val a = r.last(); val b = next.first()
            val dir = if (w % 2 == 1) -1f else 1f
            val ax = a.x * TrailLayout.PAGE_W; val ay = a.y * TrailLayout.PAGE_H
            val bx = b.x * TrailLayout.PAGE_W; val by = b.y * TrailLayout.PAGE_H
            val link = Path().apply {
                moveTo(ax * s, ay * s)
                cubicTo((ax + dir * 62f) * s, (ay + 14f) * s, (bx + dir * 62f) * s, (by - 14f) * s, bx * s, by * s)
            }
            drawPath(link, c, style = Stroke(5f * s, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(1f * s, 10f * s))))
        }
    }
    pos.forEach { p ->
        val style = WeekStyle.forWeek(p.week + 1)
        val c = o(p.x * TrailLayout.PAGE_W, p.y * TrailLayout.PAGE_H)
        val isDone = p.index in done
        if (p.index == currentDay) drawCircle(TrainerColors.Text, 16f * s, c, style = Stroke(2.5f * s))
        val shape = shapePath(style.shape, c, 11f * s)
        drawPath(shape, if (isDone) style.color else Color.White)
        drawPath(shape, style.color, style = Stroke(3f * s))
        if (isDone) {
            val tick = Path().apply {
                moveTo(c.x - 5f * s, c.y); lineTo(c.x - 1f * s, c.y + 4f * s); lineTo(c.x + 6f * s, c.y - 4f * s)
            }
            drawPath(tick, Color.White, style = Stroke(2.5f * s))
        }
    }
    val cur = pos.firstOrNull { it.index == currentDay } ?: return
    val c = o(cur.x * TrailLayout.PAGE_W, cur.y * TrailLayout.PAGE_H - 0f)
    val f = if (cur.week % 2 == 1) -1f else 1f
    fun r(x: Float, y: Float) = Offset(c.x + f * x * s, c.y + (y - 15f) * s)
    val flag = TrainerColors.Accent
    val st = Stroke(4f * s, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
    val board = Path().apply {
        moveTo(r(-15f, -3f).x, r(-15f, -3f).y); quadraticTo(r(-12f, 0f).x, r(-12f, 0f).y, r(-8f, 0f).x, r(-8f, 0f).y)
        lineTo(r(8f, 0f).x, r(8f, 0f).y); quadraticTo(r(12f, 0f).x, r(12f, 0f).y, r(15f, -3f).x, r(15f, -3f).y)
    }
    val body = Path().apply {
        moveTo(r(-6f, -3f).x, r(-6f, -3f).y); lineTo(r(-3f, -11f).x, r(-3f, -11f).y)
        lineTo(r(5f, -10f).x, r(5f, -10f).y); lineTo(r(6f, -3f).x, r(6f, -3f).y)
        moveTo(r(-1f, -11f).x, r(-1f, -11f).y); lineTo(r(1f, -23f).x, r(1f, -23f).y)
        moveTo(r(-11f, -19f).x, r(-11f, -19f).y); lineTo(r(1f, -22f).x, r(1f, -22f).y); lineTo(r(12f, -17f).x, r(12f, -17f).y)
    }
    drawPath(board, flag, style = st)
    drawPath(body, flag, style = st)
    drawCircle(flag, 5f * s, r(2f, -30f))
}

private fun shapePath(shape: WeekShape, c: Offset, r: Float): Path = Path().apply {
    when (shape) {
        WeekShape.Circle -> addOval(androidx.compose.ui.geometry.Rect(c, r))
        WeekShape.Square -> addRect(androidx.compose.ui.geometry.Rect(c.x - r * 0.9f, c.y - r * 0.9f, c.x + r * 0.9f, c.y + r * 0.9f))
        WeekShape.Diamond -> { moveTo(c.x, c.y - r * 1.2f); lineTo(c.x + r * 1.2f, c.y); lineTo(c.x, c.y + r * 1.2f); lineTo(c.x - r * 1.2f, c.y); close() }
        WeekShape.Triangle -> { moveTo(c.x, c.y - r * 1.15f); lineTo(c.x + r * 1.15f, c.y + r * 0.95f); lineTo(c.x - r * 1.15f, c.y + r * 0.95f); close() }
        WeekShape.Hexagon -> {
            moveTo(c.x, c.y - r * 1.1f); lineTo(c.x + r, c.y - r * 0.55f); lineTo(c.x + r, c.y + r * 0.55f)
            lineTo(c.x, c.y + r * 1.1f); lineTo(c.x - r, c.y + r * 0.55f); lineTo(c.x - r, c.y - r * 0.55f); close()
        }
    }
}
