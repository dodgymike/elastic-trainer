package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.handover.PathOp
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.data.handover.PoseProp
import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.timer.ChainInfo
import com.elasticninja.trainer.timer.EngineCore
import com.elasticninja.trainer.timer.StepClock
import com.elasticninja.trainer.timer.TimerCore
import com.elasticninja.trainer.timer.TimerCue
import com.elasticninja.trainer.timer.TimerSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FigureMotionTest {
    private val squat = Exercise(id = "sq", name = "Squat", howTo = "", defaultRepSeconds = 2.0, defaultRestSeconds = 45)
    private fun reps(sets: Int, reps: Int) =
        EngineCore(StepCompiler.compile(squat, TimerPlan.Reps(sets, reps, false), null, "g"), EngineCore.REP_READY_MS)

    private fun snap(kind: StepKind?, running: Boolean = true, rep: Int = 0, target: Int = 0, pace: Double = 0.0,
        step: Int = 1, finished: Boolean = false, chain: ChainInfo? = null) = TimerSnapshot(
        stepIndex = step, stepLabel = "x", isWork = kind?.isWork ?: false, stepSecondsLeft = 10, totalSecondsLeft = 10,
        countedSeconds = 0, running = running, finished = finished, elapsedMs = 0, totalMs = 10_000, stepKind = kind,
        rep = rep, targetReps = target, repSeconds = pace, chain = chain,
    )

    /** Plays the service and the panel: ticks every 20 ms, re-anchors when the motion changes, records each rep cue. */
    private class Player(val core: TimerCore, val frames: Int = 2) {
        var anchor: MotionAnchor? = null
        val repAt = mutableListOf<Long>()
        fun run(from: Long, to: Long, each: (Long) -> Unit = {}) {
            var t = from
            while (t <= to) {
                if (core.tick(t).any { it is TimerCue.Rep }) repAt += t
                anchor = FigureMotion.anchor(anchor, FigureMotion.from(core.snapshot(t), frames), t)
                each(t)
                t += 20
            }
        }
        fun blend(t: Long) = anchor!!.let { FigureMotion.blend(it.motion.kind, it.phaseAt(t)) }
    }

    @Test fun `rep work moves once per counted rep, back on frame 1 at each count`() {
        val core = reps(1, 4)
        core.start(0)
        val p = Player(core)
        val mids = mutableListOf<Float>()
        p.run(0, 14_000) { t ->
            // Half a rep after each count the figure is at frame 2.
            if (p.repAt.isNotEmpty() && t == p.repAt.last() + 1_000) mids += p.blend(t)
        }
        assertEquals(4, p.repAt.size)
        p.repAt.zipWithNext { a, b -> assertEquals(2_000.0, (b - a).toDouble(), 40.0) }
        mids.dropLast(1).forEach { assertEquals(1f, it, 0.01f) }
        // Just before and at a count it is at (or easing into) frame 1.
        val first = p.repAt.first()
        val replay = reps(1, 4).also { it.start(0) }
        val q = Player(replay)
        q.run(0, first - 20)
        assertTrue(q.blend(first - 20) < 0.01f)
        assertEquals(MotionKind.REPS, q.anchor!!.motion.kind)
        assertEquals(2_000L, q.anchor!!.motion.cycleMs)
    }

    @Test fun `a pace change keeps the pose and goes on at the new rate`() {
        val core = reps(1, 6)
        core.start(0)
        val p = Player(core)
        p.run(0, 5_000 + 2_000 + 500) // get ready, one rep, a quarter of the next
        val before = p.anchor!!.phaseAt(7_500)
        assertEquals(0.25f, before, 0.02f)
        core.adjustPace(2, 7_500) // 2.0 s -> 3.0 s
        p.anchor = FigureMotion.anchor(p.anchor, FigureMotion.from(core.snapshot(7_500), 2), 7_500)
        assertEquals(3_000L, p.anchor!!.motion.cycleMs)
        assertEquals(before, p.anchor!!.phaseAt(7_500), 0.001f)
        assertEquals(before + 0.5f, p.anchor!!.phaseAt(9_000), 0.001f)
        // The next count restarts the cycle at frame 1, at the new pace.
        p.run(7_520, 20_000)
        p.repAt.drop(1).zipWithNext { a, b -> assertEquals(3_000.0, (b - a).toDouble(), 40.0) }
    }

    @Test fun `a rep holds at frame 1 when its count is late`() {
        val a = MotionAnchor(0f, 0, DiagramMotion(MotionKind.REPS, 2_000, running = true, beat = 5))
        assertEquals(1f, a.phaseAt(2_600), 0f)
        assertEquals(0f, FigureMotion.blend(MotionKind.REPS, a.phaseAt(2_600)), 1e-6f)
    }

    @Test fun `timed moving work loops steadily and a one-frame dose holds with a pulse`() {
        val clock = StepClock(TimerPlan.Steps(listOf(Step("Go", 20, true))))
        clock.start(0)
        val loop = FigureMotion.from(clock.snapshot(0), frames = 2)
        assertEquals(MotionKind.LOOP, loop.kind)
        assertTrue(loop.cycleMs in 1_500L..2_000L)
        val a = FigureMotion.anchor(null, loop, 0)
        assertEquals(0.5f, a.phaseAt(loop.cycleMs / 2), 1e-4f)
        assertEquals(0.25f, a.phaseAt(loop.cycleMs * 5 / 4), 1e-3f) // wraps
        // A tick inside the same step changes nothing.
        assertSame(a, FigureMotion.anchor(a, FigureMotion.from(clock.snapshot(5_000), 2), 5_000))

        val hold = FigureMotion.from(clock.snapshot(0), frames = 1)
        assertEquals(MotionKind.HOLD, hold.kind)
        assertEquals(0f, FigureMotion.blend(MotionKind.HOLD, 0.5f), 0f)
        assertEquals(1f + FigureMotion.PULSE, FigureMotion.pulse(MotionKind.HOLD, 0.5f), 1e-6f)
        assertEquals(1f, FigureMotion.pulse(MotionKind.HOLD, 0f), 1e-6f)
        assertEquals(1f, FigureMotion.pulse(MotionKind.LOOP, 0.5f), 0f)
    }

    @Test fun `get ready, rest, switch, easy, a day run's get ready and the end are still on frame 1`() {
        listOf(StepKind.GET_READY, StepKind.REST, StepKind.SWITCH, StepKind.EASY).forEach {
            val m = FigureMotion.from(snap(it), 2)
            assertEquals(MotionKind.STILL, m.kind)
            assertFalse(m.animates)
        }
        val chain = ChainInfo(1, 3, 2, "Next", null, transition = true, elapsedMs = 1, leftMs = 1, finishedPositions = emptyList())
        assertEquals(MotionKind.STILL, FigureMotion.from(snap(StepKind.WORK, chain = chain), 2).kind)
        assertEquals(MotionKind.STILL, FigureMotion.from(snap(StepKind.WORK, finished = true), 2).kind)
        assertEquals(MotionKind.STILL, FigureMotion.from(snap(StepKind.WORK), 0).kind)
        assertEquals(0f, FigureMotion.blend(MotionKind.STILL, 0.5f), 0f)
        // From a moving rep into a rest: back to frame 1.
        val moving = MotionAnchor(0.5f, 0, DiagramMotion(MotionKind.REPS, 2_000, true, 3))
        val rest = FigureMotion.anchor(moving, FigureMotion.from(snap(StepKind.REST, step = 2), 2), 100)
        assertEquals(0f, rest.phaseAt(5_000), 0f)
    }

    @Test fun `pausing freezes the pose and resuming goes on from it`() {
        val run = DiagramMotion(MotionKind.LOOP, 2_000, running = true, beat = 1)
        val a = FigureMotion.anchor(null, run, 0)
        val paused = FigureMotion.anchor(a, run.copy(running = false), 600)
        assertEquals(0.3f, paused.phaseAt(600), 1e-4f)
        assertEquals(0.3f, paused.phaseAt(60_000), 1e-4f)
        val resumed = FigureMotion.anchor(paused, run, 90_000)
        assertEquals(0.3f, resumed.phaseAt(90_000), 1e-4f)
        assertEquals(0.4f, resumed.phaseAt(90_200), 1e-4f)
        // From a real core: a paused rep set is not running.
        val core = reps(1, 4)
        core.start(0); core.tick(6_000); core.stop(6_000)
        assertFalse(FigureMotion.from(core.snapshot(6_000), 2).animates)
    }

    @Test fun `the cycle eases in and out`() {
        assertEquals(0f, FigureMotion.easeCycle(0f), 1e-6f)
        assertEquals(1f, FigureMotion.easeCycle(0.5f), 1e-6f)
        assertEquals(0f, FigureMotion.easeCycle(1f), 1e-6f)
        assertEquals(0.5f, FigureMotion.easeCycle(0.25f), 1e-6f)
        // Slow at the turns: the first 5% of the cycle covers under 3% of the way.
        assertTrue(FigureMotion.easeCycle(0.05f) < 0.03f)
    }

    private fun pt(vararg xy: Int) = xy.toList().chunked(2).map { (x, y) -> listOf(x.toDouble(), y.toDouble()) }
    private val stand = PoseFrame(head = listOf(50.0, 14.0), torso = pt(50, 22, 50, 52), nearArm = pt(50, 26, 44, 40, 46, 54),
        props = listOf(PoseProp(shape = "circle", style = "weight", cx = 46.0, cy = 54.0, r = 4.0)))
    private val reach = stand.copy(nearArm = pt(50, 26, 42, 16, 38, 8),
        props = listOf(PoseProp(shape = "circle", style = "weight", cx = 38.0, cy = 8.0, r = 4.0)))

    @Test fun `frames with the same joints morph point by point`() {
        val a = DiagramGeometry.shapes(stand)
        val b = DiagramGeometry.shapes(reach)
        assertTrue(DiagramMorph.morphable(a, b))
        val mid = DiagramMorph.lerp(a, b, 0.5f)
        val arm = mid.filterIsInstance<Polyline>().last()
        assertEquals(UnitPoint(0.42f, 0.31f), arm.pts.last().let { UnitPoint(Math.round(it.x * 100) / 100f, Math.round(it.y * 100) / 100f) })
        val weight = mid.filterIsInstance<Dot>().first { it.ink == DiagramInk.FLAG }
        assertEquals(0.42f, weight.center.x, 1e-5f)
        assertEquals(a, DiagramMorph.lerp(a, b, 0f))
        assertEquals(b, DiagramMorph.lerp(a, b, 1f))
        val curveA = Curve(listOf(MoveTo(UnitPoint(0f, 0f)), QuadTo(UnitPoint(0.2f, 0.2f), UnitPoint(1f, 1f))), DiagramInk.FLAG, 0.03f, false)
        val curveB = curveA.copy(steps = listOf(MoveTo(UnitPoint(0f, 1f)), QuadTo(UnitPoint(0.4f, 0.6f), UnitPoint(1f, 0f))))
        val c = DiagramMorph.lerp(curveA, curveB, 0.5f) as Curve
        assertEquals(QuadTo(UnitPoint(0.3f, 0.4f), UnitPoint(1f, 0.5f)), c.steps[1])
    }

    @Test fun `different structures fall back to a short crossfade`() {
        val a = DiagramGeometry.shapes(stand)
        assertFalse(DiagramMorph.morphable(a, DiagramGeometry.shapes(stand.copy(props = emptyList())))) // a shape fewer
        assertFalse(DiagramMorph.morphable(a, DiagramGeometry.shapes(stand.copy(nearArm = pt(50, 26, 44, 40))))) // a joint fewer
        val box = stand.copy(props = listOf(PoseProp(shape = "rect", style = "weight", x = 40.0, y = 50.0, width = 8.0, height = 8.0)))
        assertFalse(DiagramMorph.morphable(a, DiagramGeometry.shapes(box))) // a circle became a box
        val line = PoseProp(shape = "path", style = "band", ops = listOf(PathOp("M", 1.0, 1.0), PathOp("L", 9.0, 9.0)))
        val quad = PoseProp(shape = "path", style = "band", ops = listOf(PathOp("M", 1.0, 1.0), PathOp("Q", 9.0, 9.0, cx = 5.0, cy = 1.0)))
        assertFalse(DiagramMorph.morphable(DiagramGeometry.shapes(stand.copy(props = listOf(line))), DiagramGeometry.shapes(stand.copy(props = listOf(quad)))))
        assertEquals(0f, FigureMotion.crossfade(0f), 0f)
        assertEquals(0f, FigureMotion.crossfade(FigureMotion.CROSSFADE_FROM), 0f)
        assertEquals(0.5f, FigureMotion.crossfade(0.5f), 1e-6f)
        assertEquals(1f, FigureMotion.crossfade(FigureMotion.CROSSFADE_TO), 0f)
        assertEquals(1f, FigureMotion.crossfade(1f), 0f)
    }

    @Test fun `panel figure size shrinks or hides where there is no room`() {
        assertEquals(120, FigureSizing.panelCellDp(411, 891, 1f))
        assertEquals(120, FigureSizing.panelCellDp(360, 740, 1.15f))
        assertEquals(72, FigureSizing.panelCellDp(360, 740, 1.3f))
        assertEquals(96, FigureSizing.panelCellDp(411, 891, 1.3f))
        assertEquals(64, FigureSizing.panelCellDp(411, 891, 1.5f))
        assertEquals(0, FigureSizing.panelCellDp(360, 740, 2f))
        assertEquals(96, FigureSizing.panelCellDp(891, 411, 1f))
        assertEquals(96, FigureSizing.panelCellDp(800, 360, 1f))
        assertEquals(64, FigureSizing.panelCellDp(640, 320, 1f))
        assertEquals(0, FigureSizing.panelCellDp(891, 411, 1.5f))
        assertEquals(96, FigureSizing.panelCellDp(360, 560, 1f))
    }

    @Test fun `a timer's item resolves to its exercise's frames only in its own programme`() {
        val prog = Programme(id = "p", title = "P", weeks = listOf(Week("W", days = listOf(Day(3, "D", 10, false, listOf(Item("a", "3 × 10")))))),
            exercises = mapOf("a" to com.elasticninja.trainer.model.v2.Exercise("a", "k", "A", "", diagramKey = "d")))
        val poses = HandoverPoses(diagrams = mapOf("d" to listOf(stand, reach)))
        assertEquals(listOf(stand, reach), itemFigure(prog, poses, Mode.HOME, TimerItemRef("p", 3, 0)))
        assertNull(itemFigure(prog, poses, Mode.HOME, TimerItemRef("other", 3, 0)))
        assertNull(itemFigure(prog, poses, Mode.HOME, TimerItemRef("p", 3, 1)))
        assertNull(itemFigure(prog, poses, Mode.HOME, null))
        // A whole-day run has no position of its own: the chain's current or next item, -1 for none.
        val run = TimerItemRef("p", 3, null)
        assertEquals(listOf(stand, reach), itemFigure(prog, poses, Mode.HOME, run, chainPosition = 0))
        assertNull(itemFigure(prog, poses, Mode.HOME, run, chainPosition = -1))
        assertNull(itemFigure(prog, poses, Mode.HOME, run))
        // A card's own position wins over any chain position.
        assertNull(itemFigure(prog, poses, Mode.HOME, TimerItemRef("p", 3, 1), chainPosition = 0))
    }

    @Test fun `long timed steps loop slower, and the snapshot says how long the step is`() {
        val long = StepClock(TimerPlan.Steps(listOf(Step("Go", 240, true)))).also { it.start(0) }
        assertEquals(240_000L, long.snapshot(1_000).stepMs)
        assertEquals(FigureMotion.SLOW_LOOP_MS, FigureMotion.from(long.snapshot(1_000), 2).cycleMs)
        assertTrue(FigureMotion.SLOW_LOOP_MS in 4_000L..5_000L)
        val short = StepClock(TimerPlan.Steps(listOf(Step("Go", 20, true)))).also { it.start(0) }
        assertEquals(FigureMotion.LOOP_MS, FigureMotion.from(short.snapshot(1_000), 2).cycleMs)
        // Rests and rep sets carry no step length.
        val rest = StepClock(TimerPlan.Steps(listOf(Step("Rest", 30, false)))).also { it.start(0) }
        assertEquals(0L, rest.snapshot(1_000).stepMs)
        val core = reps(1, 4).also { it.start(0); it.tick(6_000) }
        assertEquals(0L, core.snapshot(6_000).stepMs)
        // The engine core reports a compiled timed step like StepClock does.
        val plan = TimerPlan.Steps(listOf(Step("Go", 45, true)))
        val engine = TimerCore.of(plan, Exercise(id = "h", name = "H", howTo = "", kind = com.elasticninja.trainer.model.ExerciseKind.HOLD))
        engine.start(0)
        assertEquals(StepClock(plan).also { it.start(0) }.snapshot(500).stepMs, engine.snapshot(500).stepMs)
    }

    @Test fun `figure frames are capped at about 30 fps`() {
        assertTrue(FigureMotion.frameDue(Long.MIN_VALUE, 0))
        assertFalse(FigureMotion.frameDue(0, 17)) // the next 60 Hz frame is skipped
        assertTrue(FigureMotion.frameDue(0, 33))
        assertFalse(FigureMotion.frameDue(0, 25)) // three 120 Hz frames are skipped
        assertTrue(FigureMotion.frameDue(0, 33))
    }

    @Test fun `a tap freezes the figure through later reps and a second tap lets it go on`() {
        val rep = DiagramMotion(MotionKind.REPS, 2_000, running = true, beat = 1_000, step = 1)
        val frozen = FigureMotion.tapFreeze(null, rep)!!
        assertFalse(frozen.animates)
        val a = FigureMotion.anchor(FigureMotion.anchor(null, rep, 0), frozen, 500)
        assertEquals(0.25f, a.phaseAt(10_000), 1e-4f) // held where it was
        // Later reps of the same work step keep the freeze.
        assertSame(frozen, FigureMotion.keepFreeze(frozen, rep.copy(beat = 1_003)))
        assertNull(FigureMotion.tapFreeze(frozen, rep.copy(beat = 1_003)))
        // Back to the live motion: the next count (a new beat) restarts it at frame 1.
        val live = FigureMotion.anchor(a, rep.copy(beat = 1_007), 10_000)
        assertEquals(0f, live.phaseAt(10_000), 0f)
    }

    @Test fun `a still figure ignores taps and a freeze ends at the next step, a rest or a pause`() {
        val rep = DiagramMotion(MotionKind.REPS, 2_000, running = true, beat = 1_000, step = 1)
        assertNull(FigureMotion.tapFreeze(null, rep.copy(running = false))) // paused
        assertNull(FigureMotion.tapFreeze(null, DiagramMotion(MotionKind.STILL, 0, running = false, step = 2))) // rest
        val frozen = FigureMotion.tapFreeze(null, rep)!!
        assertNull(FigureMotion.keepFreeze(frozen, rep.copy(running = false))) // paused
        assertNull(FigureMotion.keepFreeze(frozen, DiagramMotion(MotionKind.STILL, 0, running = false, beat = 2_000, step = 2))) // rest
        assertNull(FigureMotion.keepFreeze(frozen, rep.copy(beat = 3_000, step = 3))) // the next set
        assertNull(FigureMotion.keepFreeze(null, rep))
        // The snapshot's step number is what ends it.
        val clock = StepClock(TimerPlan.Steps(listOf(Step("Go", 20, true), Step("Rest", 10, false), Step("Go", 20, true)))).also { it.start(0) }
        assertEquals(0L, FigureMotion.from(clock.snapshot(1_000), 2).step)
        assertEquals(2L, FigureMotion.from(clock.snapshot(31_000), 2).step)
    }
}
