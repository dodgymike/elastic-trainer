package com.elasticninja.trainer.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import com.elasticninja.trainer.R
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
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.WeekShape
import com.elasticninja.trainer.ui.theme.WeekStyle

private const val HIT_DP = 48
private const val REACH_DP = 24

/**
 * The designer's trail map: one traverse per week, one marker per day. Done days are filled with the
 * week colour and a tick; [selectedDay] gets a ring; the rider stands on the first day not in [done].
 * The map is capped at [maxHeight] (aspect kept, centred). Taps pick the nearest day within 24dp; each day is also a TalkBack button node (up to 48dp; nodes may overlap, taps resolve by nearest marker).
 */
@Composable
fun TrailMap(
    programme: Programme,
    done: Set<Int>,
    selectedDay: Int?,
    onDayTap: (Int) -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 260.dp,
) {
    val pos = remember(programme) { TrailLayout.positions(programme) }
    val radius = remember(programme) { TrailLayout.markerRadius(programme) }
    val rest = remember(programme) { programme.days.filter { it.restDay }.map { it.index }.toSet() }
    val rider = TrailLayout.firstOpen(programme, done)
    var mapSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val mapDesc = stringResource(R.string.trail_map_desc, programme.days.count { it.index in done }, programme.days.size)
    val labels = TrailLabels(
        done = stringResource(R.string.trail_state_done), notDone = stringResource(R.string.trail_state_not_done),
        rest = stringResource(R.string.trail_state_rest), openDay = stringResource(R.string.trail_open_day),
    )
    // Static scenery is cached per size and layout; only markers and the rider read `done`.
    val scene = remember(mapSize.width, pos, radius) { buildScene(mapSize.width.toFloat(), pos, radius) }
    val todayFmt = stringResource(R.string.trail_state_today)
    val selectedFmt = stringResource(R.string.trail_state_selected)
    val ringPx = with(density) { 3.dp.toPx() }
    val outlinePx = with(density) { 1.5.dp.toPx() }
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Box(
            Modifier
                .widthIn(max = 480.dp)
                .heightIn(max = maxHeight)
                .aspectRatio(TrailLayout.PAGE_W / TrailLayout.PAGE_H, matchHeightConstraintsFirst = true)
                .onSizeChanged { mapSize = it }
                .semantics { isTraversalGroup = true; contentDescription = mapDesc }
                .pointerInput(pos, mapSize) {
                    detectTapGestures { p ->
                        if (mapSize.width == 0) return@detectTapGestures
                        val hit = TrailLayout.nearest(pos, p.x, p.y, mapSize.width.toFloat(), mapSize.height.toFloat(), with(density) { REACH_DP.dp.toPx() })
                        if (hit != null) onDayTap(hit.index)
                    }
                }
                .drawBehind { drawScene(scene, done, selectedDay, rider, ringPx, outlinePx, radius) },
        ) {
            // Accessibility nodes only: touches fall through to the nearest-day tap above.
            val near = remember(pos, mapSize) { TrailLayout.neighbourPx(pos, mapSize.width.toFloat(), mapSize.height.toFloat()) }
            pos.forEachIndexed { i, p ->
                val isDone = p.index in done
                val state = when (TrailLayout.dayState(isDone, p.index in rest)) {
                    DayState.Done -> labels.done; DayState.Rest -> labels.rest; DayState.NotDone -> labels.notDone
                }
                val stateText = TrailLayout.stateText(
                    state, today = p.index == rider, selected = p.index == selectedDay,
                    todayFormat = todayFmt, selectedFormat = selectedFmt,
                )
                val dayText = stringResource(R.string.trail_day, p.week + 1, p.dayInWeek + 1)
                val nodePx = minOf(with(density) { HIT_DP.dp.toPx() }, near[i])
                val half = nodePx / 2
                Box(
                    Modifier
                        .offset { IntOffset((p.x * mapSize.width - half).roundToInt(), (p.y * mapSize.height - half).roundToInt()) }
                        .size(with(density) { nodePx.toDp() })
                        .semantics {
                            traversalIndex = p.index.toFloat()
                            contentDescription = dayText
                            stateDescription = stateText
                            role = Role.Button
                            onClick(label = labels.openDay) { onDayTap(p.index); true }
                        },
                )
            }
        }
    }
}

private class TrailLabels(val done: String, val notDone: String, val rest: String, val openDay: String)

/** Static geometry, rebuilt only when the size, positions or radius change. */
private class Scene(
    val s: Float, val ice: Path, val snow: Path, val shade: Path, val pines: List<Path>,
    val trails: List<Triple<Path, Color, Path?>>, val markers: List<Marker>,
)
private class Marker(val index: Int, val center: Offset, val shape: Path, val color: Color, val tick: Path, val week: Int)

private fun buildScene(widthPx: Float, pos: List<DayPos>, radius: Float): Scene {
    val s = widthPx / TrailLayout.PAGE_W
    fun poly(vararg v: Float) = Path().apply {
        moveTo(v[0] * s, v[1] * s)
        for (i in 2 until v.size step 2) lineTo(v[i] * s, v[i + 1] * s)
        close()
    }
    fun o(p: DayPos) = Offset(p.x * TrailLayout.PAGE_W * s, p.y * TrailLayout.PAGE_H * s)
    val byWeek = pos.groupBy { it.week }
    val trails = byWeek.keys.sorted().map { w ->
        val r = byWeek.getValue(w)
        val path = Path()
        r.forEachIndexed { i, p -> val c = o(p); if (i == 0) path.moveTo(c.x, c.y) else path.lineTo(c.x, c.y) }
        val next = byWeek[w + 1]
        val link = if (next != null && r.isNotEmpty() && next.isNotEmpty()) {
            val a = o(r.last()); val b = o(next.first())
            val dir = if (w % 2 == 1) -1f else 1f
            Path().apply { moveTo(a.x, a.y); cubicTo(a.x + dir * 62f * s, a.y + 14f * s, b.x + dir * 62f * s, b.y - 14f * s, b.x, b.y) }
        } else null
        Triple(path, WeekStyle.forWeek(w + 1).color, link)
    }
    val markers = pos.map { p ->
        val c = o(p)
        val style = WeekStyle.forWeek(p.week + 1)
        val k = radius * s
        val tick = Path().apply { moveTo(c.x - 0.45f * k, c.y); lineTo(c.x - 0.1f * k, c.y + 0.35f * k); lineTo(c.x + 0.55f * k, c.y - 0.4f * k) }
        Marker(p.index, c, shapePath(style.shape, c, k), style.color, tick, p.week)
    }
    return Scene(
        s,
        poly(0f, 400f, 60f, 270f, 120f, 300f, 330f, 60f, 455f, 205f, 540f, 180f, 620f, 330f, 620f, 430f, 0f, 430f),
        poly(0f, 430f, 45f, 330f, 120f, 215f, 178f, 98f, 250f, 72f, 330f, 12f, 385f, 62f, 448f, 100f, 520f, 205f, 600f, 330f, 620f, 430f),
        poly(330f, 12f, 385f, 62f, 448f, 100f, 520f, 205f, 600f, 330f, 620f, 430f, 470f, 430f, 410f, 250f, 372f, 150f),
        TrailLayout.TREES.map { (x, y) -> poly(x, y - 26f, x + 9f, y, x - 9f, y) },
        trails, markers,
    )
}

private fun DrawScope.drawScene(sc: Scene, done: Set<Int>, selected: Int?, rider: Int?, ringPx: Float, outlinePx: Float, radius: Float) {
    val s = sc.s
    drawPath(sc.ice, TrainerColors.MapIce)
    drawPath(sc.snow, TrainerColors.MapSnow)
    drawPath(sc.shade, TrainerColors.MapShade)
    sc.pines.forEach { drawPath(it, TrainerColors.MapPine) }
    sc.trails.forEach { (path, c, link) ->
        drawPath(path, c, style = Stroke(5f * s, cap = StrokeCap.Round))
        if (link != null) drawPath(link, c, style = Stroke(5f * s, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(1f * s, 10f * s))))
    }
    sc.markers.forEach { m ->
        if (m.index == selected) drawCircle(TrainerColors.Text, (radius + 5f) * s, m.center, style = Stroke(ringPx))
        val isDone = m.index in done
        drawPath(m.shape, if (isDone) m.color else Color.White)
        drawPath(m.shape, m.color, style = Stroke(3f * s))
        if (isDone) drawPath(m.tick, Color.White, style = Stroke(2.5f * s))
    }
    val cur = sc.markers.firstOrNull { it.index == rider } ?: return
    val f = if (cur.week % 2 == 1) -1f else 1f
    fun r(x: Float, y: Float) = Offset(cur.center.x + f * x * s, cur.center.y + (y - radius - 4f) * s)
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
    val flag = TrainerColors.Accent
    val w = 4f * s
    val round = { width: Float -> Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round) }
    // White outline first so the rider reads against the dark trail.
    drawPath(board, Color.White, style = round(w + 2 * outlinePx)); drawPath(body, Color.White, style = round(w + 2 * outlinePx))
    drawCircle(Color.White, 5f * s + outlinePx, r(2f, -30f))
    drawPath(board, flag, style = round(w)); drawPath(body, flag, style = round(w))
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
