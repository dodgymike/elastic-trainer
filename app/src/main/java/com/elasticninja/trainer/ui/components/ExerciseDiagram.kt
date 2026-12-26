package com.elasticninja.trainer.ui.components

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.drawscope.scale
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.ui.theme.TrainerColors
import kotlinx.coroutines.delay

/** Diagram colours: ink and flag from the theme; far limbs and ground darkened from the page for 3:1 (D18). */
internal object DiagramColors {
    val Cell = TrainerColors.Background
    val Near = TrainerColors.Text
    val Far = Color(0xFF728B9B)
    val Ground = Color(0xFF728B9B)
    val Prop = TrainerColors.Outline
    val Flag = TrainerColors.Accent
}

/** Two 150dp cells and the page's 8dp gap. */
private val MAX_WIDTH = 308.dp

/**
 * Stick-figure frames for one exercise, drawn like the designer page: square cells side by side,
 * numbered "1" and "2" when there are two, with "Seen from above" under top-down figures. The layout
 * always reserves two slots (a single frame takes the left one), at most 308dp wide and [maxHeight]
 * high, centred, so every diagram is the same size.
 *
 * [contentDescription]: describe the start and end positions in plain words (e.g. "Stand tall, then
 * reach both arms overhead"); "2 steps. " is prepended for two frames. Null marks the diagram as
 * decorative and hides it from TalkBack.
 *
 * [animate] (default false, as the page draws frames side by side) shows two frames in one slot
 * instead: hard cuts (150ms fade) every 1.5s with the current frame number underneath, stopping on
 * frame 2 after 3 cycles. A tap pauses or resumes, and replays once finished. With the system
 * "Remove animations" setting on it falls back to side by side.
 */
@Composable
fun ExerciseDiagram(
    poses: List<PoseFrame>,
    modifier: Modifier = Modifier,
    animate: Boolean = false,
    maxHeight: Dp = 160.dp,
    contentDescription: String?,
) {
    if (poses.isEmpty()) return
    val frames = poses.take(DiagramGeometry.SLOTS)
    val shapes = remember(frames) { frames.map(DiagramGeometry::shapes) }
    val two = shapes.size == 2
    val alternate = animate && two && animationsEnabled()

    var flip by remember(frames, alternate) { mutableStateOf(Flipbook()) }
    LaunchedEffect(frames, alternate, flip.running) {
        while (alternate && flip.running) {
            delay(Flipbook.HOLD_MS)
            flip = flip.tick()
        }
    }
    // Read only in the draw phase, so the fade redraws without recomposing or rebuilding paths.
    val second = animateFloatAsState(if (flip.frame == 1) 1f else 0f, tween(Flipbook.FADE_MS), label = "frame")

    val caption = if (!frames.first().ground) stringResource(R.string.diagram_seen_from_above) else null
    val description = contentDescription?.let { cd ->
        listOfNotNull(if (two) stringResource(R.string.diagram_two_steps) else null, cd, caption).joinToString(". ")
    }
    val tapLabel = stringResource(when {
        flip.finished -> R.string.diagram_replay
        flip.paused -> R.string.diagram_resume
        else -> R.string.diagram_pause
    })
    val semantics = Modifier.clearAndSetSemantics {
        if (description != null) {
            this.contentDescription = description
            role = Role.Image
            if (alternate) onClick(tapLabel) { flip = flip.tap(); true }
        }
    }
    val draw = remember(shapes, alternate, second) { diagramDrawer(shapes, alternate, second) }
    val heightCap = maxHeight

    BoxWithConstraints(modifier.then(semantics), contentAlignment = Alignment.TopCenter) {
        val cell = DiagramGeometry.cellSize(maxWidth.value, MAX_WIDTH.value, heightCap.value).dp
        val gap = cell * DiagramGeometry.GAP_FRACTION
        val width = cell * DiagramGeometry.aspectRatio()
        Column(Modifier.width(width)) {
            Spacer(Modifier.size(width, cell).drawWithCache(draw)
                .then(if (alternate) Modifier.clickable { flip = flip.tap() } else Modifier))
            val labels = when {
                alternate -> listOf("${flip.frame + 1}")
                two -> listOf("1", "2")
                else -> emptyList()
            }
            if (labels.isNotEmpty()) {
                Row(Modifier.padding(top = 2.dp)) {
                    labels.forEachIndexed { i, label ->
                        if (i > 0) Spacer(Modifier.width(gap))
                        Text(label, Modifier.width(cell), style = MaterialTheme.typography.labelLarge,
                            color = TrainerColors.TextMuted, textAlign = TextAlign.Center)
                    }
                }
            }
            if (caption != null) {
                Text(caption, style = MaterialTheme.typography.bodyMedium, color = TrainerColors.TextMuted,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

/**
 * The exercise figure while its timer runs (D26): one square cell up to [size], moving as [motion] says. Two frames
 * with the same joints morph joint by joint (eased in and out), others cross-fade briefly; one frame pulses for a
 * hold. With "Remove animations" on it is still, two frames side by side within [maxStillWidth]. A tap freezes or
 * unfreezes it (WCAG 2.2.2), touch only: it stays decorative, hidden from TalkBack and out of the focus order. Frames
 * are drawn at about 30 fps only while the screen is started and [motion] animates; the phase is read in draw, so
 * nothing recomposes. Nothing shows when the room left is under 48dp.
 */
@Composable
fun MovingFigure(
    poses: List<PoseFrame>, motion: DiagramMotion, modifier: Modifier = Modifier, size: Dp = 96.dp, maxStillWidth: Dp = Dp.Infinity,
    alignment: Alignment = Alignment.Center,
) {
    if (poses.isEmpty()) return
    val frames = poses.take(DiagramGeometry.SLOTS)
    val shapes = remember(frames) { frames.map(DiagramGeometry::shapes) }
    val moving = animationsEnabled()
    val count = if (moving) 1 else shapes.size
    BoxWithConstraints(modifier.clearAndSetSemantics { }, contentAlignment = alignment) {
        val cell = minOf(size, minOf(maxWidth, maxStillWidth) / DiagramGeometry.aspectRatio(count))
        if (cell < FigureSizing.MIN_CELL_DP.dp) return@BoxWithConstraints
        val box = Modifier.size(cell * DiagramGeometry.aspectRatio(count), cell)
        if (!moving) {
            Spacer(box.drawWithCache(remember(shapes) { diagramDrawer(shapes, alternate = false, second = mutableStateOf(0f)) }))
            return@BoxWithConstraints
        }
        val phase = remember { mutableFloatStateOf(0f) }
        val holder = remember { arrayOfNulls<MotionAnchor>(1) }
        var frozen by remember(frames) { mutableStateOf<DiagramMotion?>(null) }
        val held = FigureMotion.keepFreeze(frozen, motion)
        // A freeze ends at a new step, a rest, a pause or the end (D26).
        if (held == null && frozen != null) SideEffect { frozen = null }
        val shown = held ?: motion
        val live by rememberUpdatedState(motion)
        val current by rememberUpdatedState(shown)
        val started = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
        LaunchedEffect(shown, started) {
            // Anchored on arrival (the service publishes at each counted rep); frame times share System.nanoTime's base.
            val a = FigureMotion.anchor(holder[0], shown, System.nanoTime() / 1_000_000).also { holder[0] = it }
            phase.floatValue = a.phaseAt(System.nanoTime() / 1_000_000)
            var last = Long.MIN_VALUE
            while (started && a.motion.animates) withFrameNanos { t ->
                val ms = t / 1_000_000
                if (FigureMotion.frameDue(last, ms)) { last = ms; phase.floatValue = a.phaseAt(ms) }
            }
        }
        val morph = remember(shapes) { shapes.size == 2 && DiagramMorph.morphable(shapes[0], shapes[1]) }
        Spacer(box.pointerInput(frames) { detectTapGestures { frozen = FigureMotion.tapFreeze(frozen, live) } }.drawWithCache {
            val side = this.size.minDimension
            val c = Cell(0f, 0f, side)
            val inks = shapes.map { f -> f.map { ink(it, side) } }
            val paths = if (morph) shapes[0].map { Path() } else emptyList()
            val r = side * DiagramGeometry.CORNER_FRACTION
            val cellShape = Path().apply { addRoundRect(RoundRect(0f, 0f, side, side, CornerRadius(r, r))) }
            onDrawBehind {
                val m = current
                val p = phase.floatValue
                val w = FigureMotion.blend(m.kind, p)
                drawCell(c)
                // The pulse grows the figure from its feet, clipped to the light cell's rounded shape.
                clipPath(cellShape) { scale(FigureMotion.pulse(m.kind, p), pivot = Offset(side / 2, side * 0.93f)) {
                    when {
                        shapes.size < 2 || w <= 0f -> drawInks(c, inks[0], 1f)
                        w >= 1f -> drawInks(c, inks[1], 1f)
                        morph -> {
                            val now = DiagramMorph.lerp(shapes[0], shapes[1], w)
                            clipRect(0f, 0f, side, side) {
                                now.forEachIndexed { i, sh -> drawPath(shapePath(sh, side, paths[i]), inks[0][i].color, 1f, inkStyle(sh, side)) }
                            }
                        }
                        else -> FigureMotion.crossfade(w).let { a -> drawInks(c, inks[0], 1f - a); drawInks(c, inks[1], a) }
                    }
                } }
                if (frozen != null) drawPauseGlyph(side)
            }
        })
    }
}

/** False while the system "Remove animations" setting (animator scale 0) is on; follows changes. */
@Composable
private fun animationsEnabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    var enabled by remember(resolver) { mutableStateOf(animatorScaleOn(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { enabled = animatorScaleOn(resolver) }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return enabled
}

private fun animatorScaleOn(resolver: ContentResolver) =
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f

private class Ink(val path: Path, val color: Color, val style: DrawStyle)

/** Paths are built once per size; each frame only changes alpha. */
private fun diagramDrawer(shapes: List<List<DiagramShape>>, alternate: Boolean, second: State<Float>): CacheDrawScope.() -> DrawResult = {
    val cells = DiagramGeometry.frameCells(size.width, size.height, if (alternate) 1 else shapes.size)
    val side = cells.firstOrNull()?.size ?: 0f
    val inks = shapes.map { frame -> frame.map { ink(it, side) } }
    onDrawBehind {
        if (alternate) {
            val c = cells.first()
            val w = second.value
            drawCell(c)
            drawInks(c, inks[0], 1f - w)
            drawInks(c, inks[1], w)
        } else cells.forEachIndexed { i, c ->
            drawCell(c)
            drawInks(c, inks[i], 1f)
        }
    }
}

private fun ink(sh: DiagramShape, s: Float): Ink = Ink(shapePath(sh, s, Path()), inkColor(sh), inkStyle(sh, s))

private fun inkColor(sh: DiagramShape): Color = when (sh.ink) {
    DiagramInk.NEAR -> DiagramColors.Near
    DiagramInk.FAR -> DiagramColors.Far
    DiagramInk.GROUND -> DiagramColors.Ground
    DiagramInk.PROP -> DiagramColors.Prop
    DiagramInk.FLAG -> DiagramColors.Flag
}

private fun inkStyle(sh: DiagramShape, s: Float): DrawStyle =
    if (sh.filled) Fill else Stroke(sh.stroke * s, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** [sh] at cell side [s], written into [into] (rewound first, so a moving figure reuses its paths). */
private fun shapePath(sh: DiagramShape, s: Float, into: Path): Path = into.apply {
    rewind()
    when (sh) {
        is Dot -> addOval(Rect(Offset(sh.center.x * s, sh.center.y * s), sh.radius * s))
        is Box -> addRoundRect(RoundRect(Rect(sh.left * s, sh.top * s, (sh.left + sh.width) * s, (sh.top + sh.height) * s),
            CornerRadius(sh.corner * s, sh.corner * s)))
        is Polyline -> {
            moveTo(sh.pts[0].x * s, sh.pts[0].y * s)
            for (k in 1 until sh.pts.size) lineTo(sh.pts[k].x * s, sh.pts[k].y * s)
        }
        is Curve -> sh.steps.forEach { st ->
            when (st) {
                is MoveTo -> moveTo(st.to.x * s, st.to.y * s)
                is LineTo -> lineTo(st.to.x * s, st.to.y * s)
                is QuadTo -> quadraticTo(st.control.x * s, st.control.y * s, st.to.x * s, st.to.y * s)
            }
        }
    }
}

/** A small pause mark (about 16dp) in the bottom-right corner while a tap holds the figure; decorative. */
private fun DrawScope.drawPauseGlyph(side: Float) {
    val u = 16.dp.toPx() / 16f
    val inset = 6.dp.toPx()
    val left = side - inset - 12 * u
    val top = side - inset - 14 * u
    for (x in listOf(left, left + 8 * u)) {
        drawRoundRect(DiagramColors.Far, Offset(x, top), Size(4 * u, 14 * u), CornerRadius(u, u))
    }
}

private fun DrawScope.drawCell(cell: Cell) {
    val r = cell.size * DiagramGeometry.CORNER_FRACTION
    drawRoundRect(DiagramColors.Cell, Offset(cell.left, cell.top), Size(cell.size, cell.size), CornerRadius(r, r))
}

/** Clipped to the cell like the page's SVG viewBox. */
private fun DrawScope.drawInks(cell: Cell, inks: List<Ink>, alpha: Float) {
    if (alpha <= 0f) return
    translate(cell.left, cell.top) {
        clipRect(0f, 0f, cell.size, cell.size) {
            inks.forEach { drawPath(it.path, it.color, alpha, it.style) }
        }
    }
}
