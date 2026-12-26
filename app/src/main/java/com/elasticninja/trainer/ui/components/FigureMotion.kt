package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.timer.TimerSnapshot
import kotlin.math.PI
import kotlin.math.cos

/** Pure figure motion (D26; no Android or Compose imports): timer snapshot -> what the figure does, phase -> pose. */

/** STILL shows frame 1; REPS goes 1 -> 2 -> 1 once per counted rep; LOOP repeats that steadily; HOLD pulses one frame. */
enum class MotionKind { STILL, REPS, LOOP, HOLD }

/**
 * What the exercise figure does now. [cycleMs] is one full 1 -> 2 -> 1 cycle (one rep for REPS). [beat] changes at
 * each counted rep and each new step, which restarts the cycle at frame 1. Not [running] (paused, not started,
 * finished) freezes it where it is.
 */
data class DiagramMotion(val kind: MotionKind, val cycleMs: Long, val running: Boolean, val beat: Long = 0) {
    val animates: Boolean get() = running && kind != MotionKind.STILL && cycleMs > 0
}

/** Where the cycle was ([phase], 0..1) at the frame-clock reading [atMs], under [motion]. */
data class MotionAnchor(val phase: Float, val atMs: Long, val motion: DiagramMotion) {
    /** The phase at [nowMs]. A rep holds at its end (frame 1) until the next count arrives; loops and holds wrap. */
    fun phaseAt(nowMs: Long): Float {
        if (!motion.animates) return phase
        val p = phase + (nowMs - atMs).coerceAtLeast(0).toFloat() / motion.cycleMs
        return if (motion.kind == MotionKind.REPS) p.coerceAtMost(1f) else p - p.toInt()
    }
}

object FigureMotion {
    /** A timed moving dose: one steady 1 -> 2 -> 1 cycle. */
    const val LOOP_MS = 1_800L
    /** A timed work step longer than [LONG_STEP_MS] loops this slowly, so a long move does not look rushed. */
    const val SLOW_LOOP_MS = 4_500L
    const val LONG_STEP_MS = 20_000L
    /** A held, one-frame dose: one slow pulse. */
    const val HOLD_PULSE_MS = 2_400L
    /** The pulse grows the figure by at most this fraction. */
    const val PULSE = 0.07f
    /** Frame updates at least this far apart: about 30 fps on 60 and 120 Hz screens. */
    const val FRAME_MS = 28L

    /** True when a frame at [nowMs] should update the figure, given the last update at [lastMs]. */
    fun frameDue(lastMs: Long, nowMs: Long): Boolean = lastMs == Long.MIN_VALUE || nowMs - lastMs >= FRAME_MS

    /**
     * A tap on the figure: freezes [shown] where it is (held through later reps and steps), or unfreezes when
     * [frozen] already holds it, so the live motion takes over again (re-synced at the next count).
     */
    fun tapFreeze(frozen: DiagramMotion?, shown: DiagramMotion): DiagramMotion? = if (frozen != null) null else shown.copy(running = false)

    /** Structures that cannot be morphed cross over in this middle part of the blend. */
    const val CROSSFADE_FROM = 0.4f
    const val CROSSFADE_TO = 0.6f

    /**
     * The figure's motion for [s] with [frames] pose frames. Rep work steps follow the rep pace and restart at each
     * counted rep; timed work loops (two frames; slower in steps over 20 s) or holds (one frame, the only hold signal the data has); get-ready,
     * rest, switch, easy, a day run's get-ready and the end are still.
     */
    fun from(s: TimerSnapshot, frames: Int): DiagramMotion {
        val beat = s.stepIndex.toLong() * 1_000 + s.rep
        val work = s.stepKind?.isWork ?: (s.isWork || s.countUp)
        if (s.finished || frames <= 0 || !work || s.chain?.transition == true) return DiagramMotion(MotionKind.STILL, 0, running = false, beat)
        val two = frames >= 2
        val repMs = (s.repSeconds * 1000).toLong()
        return when {
            s.targetReps > 0 && repMs > 0 -> DiagramMotion(if (two) MotionKind.REPS else MotionKind.HOLD, repMs, s.running, beat)
            two -> DiagramMotion(MotionKind.LOOP, if (s.stepMs > LONG_STEP_MS) SLOW_LOOP_MS else LOOP_MS, s.running, s.stepIndex.toLong())
            else -> DiagramMotion(MotionKind.HOLD, HOLD_PULSE_MS, s.running, s.stepIndex.toLong())
        }
    }

    /**
     * The anchor after [next] arrives at [nowMs]. A new beat (a counted rep, a new step) or a change to or from STILL
     * starts at frame 1; a pace change, pause or resume keeps the current phase and goes on at the new rate.
     */
    fun anchor(prev: MotionAnchor?, next: DiagramMotion, nowMs: Long): MotionAnchor {
        if (prev == null) return MotionAnchor(0f, nowMs, next)
        if (prev.motion == next) return prev
        val restart = next.beat != prev.motion.beat || next.kind != prev.motion.kind || next.kind == MotionKind.STILL
        if (restart) return MotionAnchor(0f, nowMs, next)
        // A rep that already reached its end stays there until the count comes in.
        return MotionAnchor(prev.phaseAt(nowMs), nowMs, next)
    }

    /** 0 = frame 1, 1 = frame 2: there and back once per cycle, easing in and out at both ends. */
    fun blend(kind: MotionKind, phase: Float): Float = when (kind) {
        MotionKind.REPS, MotionKind.LOOP -> easeCycle(phase)
        MotionKind.STILL, MotionKind.HOLD -> 0f
    }

    /** The figure's scale: a slow, small swell for holds; 1 otherwise. */
    fun pulse(kind: MotionKind, phase: Float): Float =
        if (kind == MotionKind.HOLD) 1f + PULSE * easeCycle(phase) else 1f

    /** Frame 2's alpha when the frames cannot be morphed: a short smoothstep cross-over around the middle. */
    fun crossfade(blend: Float): Float {
        val t = ((blend - CROSSFADE_FROM) / (CROSSFADE_TO - CROSSFADE_FROM)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /** (1 - cos 2πp) / 2: 0 at both ends, 1 in the middle, with zero speed at the turns. */
    fun easeCycle(phase: Float): Float = ((1 - cos(2 * PI * phase)) / 2).toFloat()
}

/** Joint-by-joint interpolation between two frames' shapes (D26). */
object DiagramMorph {
    /** True when [a] and [b] have the same shapes in the same order with the same joints, inks and fills. */
    fun morphable(a: List<DiagramShape>, b: List<DiagramShape>): Boolean =
        a.size == b.size && a.indices.all { same(a[it], b[it]) }

    private fun same(a: DiagramShape, b: DiagramShape): Boolean {
        if (a.javaClass != b.javaClass || a.ink != b.ink || a.filled != b.filled) return false
        return when (a) {
            is Polyline -> a.pts.size == (b as Polyline).pts.size
            is Curve -> (b as Curve).steps.size == a.steps.size && a.steps.indices.all { a.steps[it].javaClass == b.steps[it].javaClass }
            is Dot, is Box -> true
        }
    }

    /** [a] moved [t] of the way to [b]; call only when [morphable]. */
    fun lerp(a: List<DiagramShape>, b: List<DiagramShape>, t: Float): List<DiagramShape> = a.indices.map { lerp(a[it], b[it], t) }

    fun lerp(a: DiagramShape, b: DiagramShape, t: Float): DiagramShape = when (a) {
        is Polyline -> a.copy(pts = a.pts.zip((b as Polyline).pts) { p, q -> lerp(p, q, t) }, stroke = lerp(a.stroke, b.stroke, t))
        is Dot -> (b as Dot).let { a.copy(center = lerp(a.center, it.center, t), radius = lerp(a.radius, it.radius, t), stroke = lerp(a.stroke, it.stroke, t)) }
        is Box -> (b as Box).let {
            a.copy(left = lerp(a.left, it.left, t), top = lerp(a.top, it.top, t), width = lerp(a.width, it.width, t),
                height = lerp(a.height, it.height, t), corner = lerp(a.corner, it.corner, t), stroke = lerp(a.stroke, it.stroke, t))
        }
        is Curve -> a.copy(steps = a.steps.zip((b as Curve).steps) { p, q -> lerp(p, q, t) }, stroke = lerp(a.stroke, b.stroke, t))
    }

    private fun lerp(a: PathStep, b: PathStep, t: Float): PathStep = when (a) {
        is MoveTo -> MoveTo(lerp(a.to, b.to, t))
        is LineTo -> LineTo(lerp(a.to, b.to, t))
        is QuadTo -> QuadTo(lerp(a.control, (b as QuadTo).control, t), lerp(a.to, b.to, t))
    }

    fun lerp(a: UnitPoint, b: UnitPoint, t: Float) = UnitPoint(lerp(a.x, b.x, t), lerp(a.y, b.y, t))
    // Exact at both ends: t = 0 gives a, t = 1 gives b.
    private fun lerp(a: Float, b: Float, t: Float) = a * (1 - t) + b * t
}

/** Figure size in the timer panels (D26), in dp; 0 hides it. */
object FigureSizing {
    /**
     * The largest cell: portrait 120dp (the panel then gives it only the width the totals leave), 96dp on a short
     * portrait screen or from font 1.3 (taller than the totals, it would push them into a scroll), 64dp with large
     * fonts on a wide one; landscape 96dp from 360dp tall, else 64dp. Hidden with
     * large fonts on a narrow screen and in landscape, where the controls need the room.
     */
    fun panelCellDp(widthDp: Int, heightDp: Int, fontScale: Float): Int {
        val landscape = widthDp > heightDp
        val large = fontScale >= 1.5f
        return when {
            landscape && large -> 0
            large && widthDp < 400 -> 0
            landscape -> if (heightDp >= 360) 96 else 64
            large -> 64
            heightDp < 600 || fontScale >= 1.3f -> 96
            else -> 120
        }
    }

    /** Below this the figure is too small to read and is left out. */
    const val MIN_CELL_DP = 48
}
