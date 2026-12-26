package com.elasticninja.trainer.timer

import com.elasticninja.trainer.audio.SpeechScript
import com.elasticninja.trainer.engine.StepKind

/**
 * One exercise in a whole-day run: the day item [position], its [name] and [tip] for the panel and voice, its own
 * [core] (StepClock or EngineCore, as a single card would run it) and the get-ready [transitionMs] before it.
 */
class ChainLink(
    val position: Int,
    val name: String,
    val tip: String?,
    val core: TimerCore,
    val transitionMs: Long = DayChain.TRANSITION_MS,
)

/** The whole-day part of a [TimerSnapshot] (D22). [index] counts chained exercises from 0. */
data class ChainInfo(
    val index: Int,
    val count: Int,
    val position: Int,
    val name: String,
    val tip: String?,
    /** True during the get-ready before [name]. */
    val transition: Boolean,
    /** Whole-run running time (pauses excluded) and the estimate of what is left. */
    val elapsedMs: Long,
    val leftMs: Long,
    /** Day item positions whose exercise ran to its end, in order; skipped ones are never here. */
    val finishedPositions: List<Int>,
)

/**
 * "Run whole day" (ET-48, D22): a [TimerCore] that runs [links] one after another, with a get-ready before each that
 * names the exercise. Pure: no Android, time injected. Pause, skip (the whole exercise) and reset act on the run.
 */
class DayChain(private val links: List<ChainLink>) : TimerCore {
    // Each link's estimated length before it starts (its own snapshot's total).
    private val estimates: LongArray = LongArray(links.size) { links[it].core.snapshot(0).totalMs.coerceAtLeast(0) }

    private var index = 0
    private var inTransition = true
    private var started = false
    private var done = false
    private val finished = mutableListOf<Int>()
    private val results = ArrayDeque<RunResult>()

    // Run clock (pauses excluded), like StepClock: accumulated + now - startedAt while running.
    private var seenMs = Long.MIN_VALUE
    private var accMs = 0L
    private var startedAtMs = 0L
    private var transitionStartMs = 0L
    private var cueSec = -1
    // Clock reading when the current exercise began, stamped on its result.
    private var itemStartClockMs = 0L

    override var isRunning = false
        private set
    override val isFinished: Boolean get() = done

    private fun seen(nowMs: Long): Long {
        if (nowMs > seenMs) seenMs = nowMs
        return seenMs
    }

    private fun runMs(rawNowMs: Long): Long {
        val now = seen(rawNowMs)
        return accMs + if (isRunning) (now - startedAtMs).coerceAtLeast(0) else 0
    }

    private val link: ChainLink? get() = links.getOrNull(index)

    override fun start(nowMs: Long): List<TimerCue> {
        if (isRunning) return tick(nowMs)
        if (done) reset()
        seenMs = nowMs
        startedAtMs = nowMs
        isRunning = true
        val out = mutableListOf<TimerCue>()
        if (!started) {
            started = true
            if (links.isEmpty()) return finish(out)
            beginTransition(0, nowMs, out, first = true)
        } else if (!inTransition) {
            out += inner(link!!.core.start(nowMs))
        } else if (!done) {
            // Pausing flushes the voice, so the get-ready names the exercise again on resume.
            out += TimerCue.Speak(SpeechScript.nextExerciseLine(link!!.name, first = index == 0), flush = false)
        }
        return advance(nowMs, out)
    }

    override fun stop(nowMs: Long): List<TimerCue> {
        val out = tick(nowMs).toMutableList()
        if (isRunning) {
            accMs = runMs(nowMs)
            isRunning = false
            if (!inTransition && !done) out += inner(link!!.core.stop(nowMs))
        }
        return out
    }

    override fun reset() {
        links.forEach { it.core.reset() }
        index = 0
        inTransition = true
        started = false
        done = false
        finished.clear()
        results.clear()
        seenMs = Long.MIN_VALUE
        accMs = 0
        startedAtMs = 0
        transitionStartMs = 0
        cueSec = -1
        isRunning = false
    }

    override fun tick(nowMs: Long): List<TimerCue> {
        seen(nowMs)
        if (!isRunning) return emptyList()
        return advance(nowMs, mutableListOf())
    }

    /** Skip exercise: during the get-ready it skips the exercise announced; nothing is ticked or saved for it. */
    override fun skip(nowMs: Long): List<TimerCue> {
        if (!started || done) return emptyList()
        val out = tick(nowMs).toMutableList()
        if (done) return out
        if (!inTransition) {
            val c = link!!.core
            c.stop(nowMs) // its cues are dropped: the exercise is abandoned
            c.reset()
        }
        next(nowMs, out, skipped = true)
        return if (isRunning) advance(nowMs, out) else out
    }

    override fun previous(nowMs: Long): List<TimerCue> =
        if (started && !done && !inTransition) tick(nowMs) + inner(link!!.core.previous(nowMs)) else tick(nowMs)

    override fun adjustRest(deltaSeconds: Int, nowMs: Long): RestAdjustment {
        val pre = tick(nowMs)
        if (!started || done || inTransition) return RestAdjustment(null, pre)
        val a = link!!.core.adjustRest(deltaSeconds, nowMs)
        return RestAdjustment(a.edit, pre + inner(a.cues))
    }

    override fun adjustPace(steps: Int, nowMs: Long): PaceAdjustment {
        val pre = tick(nowMs)
        if (!started || done || inTransition) return PaceAdjustment(null, pre)
        val a = link!!.core.adjustPace(steps, nowMs)
        return PaceAdjustment(a.edit, pre + inner(a.cues))
    }

    /** One finished exercise's result per call (rep exercises give one; timed StepClock ones give none). */
    override fun takeResult(): RunResult? = results.removeFirstOrNull()

    override fun saveValue(nowMs: Long): Int? = null

    override fun snapshot(nowMs: Long): TimerSnapshot {
        val run = runMs(nowMs)
        val l = link
        val left = leftMs(run, nowMs)
        val base = when {
            l == null || done -> TimerSnapshot(
                0, null, isWork = false, stepSecondsLeft = 0, totalSecondsLeft = 0, countedSeconds = (run / 1000).toInt(),
                running = false, finished = true, elapsedMs = run, totalMs = run,
            )
            inTransition -> {
                val t = if (started) (run - transitionStartMs).coerceIn(0, l.transitionMs) else 0
                TimerSnapshot(
                    stepIndex = 0, stepLabel = "Get ready", isWork = false,
                    stepSecondsLeft = ceilSeconds(l.transitionMs - t), totalSecondsLeft = ceilSeconds(l.transitionMs - t),
                    countedSeconds = (t / 1000).toInt(), running = isRunning, finished = false,
                    elapsedMs = t, totalMs = l.transitionMs, stepKind = StepKind.GET_READY,
                )
            }
            else -> l.core.snapshot(nowMs)
        }
        val show = l ?: links.lastOrNull()
        return base.copy(
            // The run's step number: unique per exercise and get-ready, so the panel and notification refresh on change.
            stepIndex = index * STEP_STRIDE + if (inTransition || done) 0 else base.stepIndex + 1,
            running = isRunning && !done,
            finished = done,
            chain = ChainInfo(
                index = index.coerceAtMost(links.lastIndex.coerceAtLeast(0)),
                count = links.size,
                position = show?.position ?: -1,
                name = show?.name.orEmpty(),
                tip = show?.tip,
                transition = inTransition && !done,
                elapsedMs = run,
                leftMs = left,
                finishedPositions = finished.toList(),
            ),
        )
    }

    override fun msUntilNextCue(nowMs: Long): Long? {
        if (!isRunning) return null
        val l = link ?: return 0
        if (inTransition) {
            val left = transitionStartMs + l.transitionMs - runMs(nowMs)
            if (left <= 0) return 0
            val r = left % 1000
            return if (r == 0L) minOf(1000L, left) else r
        }
        // An exercise core that reports nothing while the run goes on is polled each second rather than spun.
        return l.core.msUntilNextCue(nowMs) ?: 1000
    }

    // --- internals ---

    /** Runs the transitions and exercises that are due at [nowMs], in order. */
    private fun advance(nowMs: Long, out: MutableList<TimerCue>): List<TimerCue> {
        while (isRunning && !done) {
            val l = link ?: break
            if (inTransition) {
                val run = runMs(nowMs)
                val left = transitionStartMs + l.transitionMs - run
                if (left > 0) {
                    val s = ceilSeconds(left)
                    if (s < cueSec) {
                        cueSec = s
                        if (s <= 3) out += TimerCue.Beep(index * STEP_STRIDE, s)
                    }
                    break
                }
                // The exercise starts when the get-ready ended (a late tick does not shorten it).
                inTransition = false
                val at = maxOf(nowMs + left, startedAtMs)
                val c = l.core
                itemStartClockMs = at
                c.start(at).let { out += inner(it) }
                out += TimerCue.StepChange(index * STEP_STRIDE + 1, c.snapshot(at).isWork)
                out += inner(c.tick(nowMs))
            } else {
                val c = l.core
                out += inner(c.tick(nowMs))
                if (!c.isFinished) break
                finished += l.position
                generateSequence { c.takeResult() }.forEach { results.addLast(it.copy(startedAtClockMs = itemStartClockMs)) }
                next(nowMs, out)
            }
        }
        return out
    }

    /** Moves on to the next exercise's get-ready, or finishes the run after the last. */
    private fun next(nowMs: Long, out: MutableList<TimerCue>, skipped: Boolean = false) {
        if (index + 1 >= links.size) {
            index = links.size
            finish(out)
        } else beginTransition(index + 1, nowMs, out, first = false, skipped = skipped)
    }

    /** The get-ready's line is spoken only while running; a paused run says it on resume (see [start]). */
    private fun beginTransition(i: Int, nowMs: Long, out: MutableList<TimerCue>, first: Boolean, skipped: Boolean = false) {
        index = i
        inTransition = true
        transitionStartMs = runMs(nowMs)
        cueSec = ceilSeconds(links[i].transitionMs)
        if (!isRunning) return
        if (!first) out += TimerCue.StepChange(i * STEP_STRIDE, isWork = false)
        val line = if (skipped) SpeechScript.skippedNextLine(links[i].name) else SpeechScript.nextExerciseLine(links[i].name, first)
        out += TimerCue.Speak(line, flush = skipped)
    }

    private fun finish(out: MutableList<TimerCue>): List<TimerCue> {
        accMs = runMs(seenMs)
        done = true
        isRunning = false
        inTransition = false
        out += TimerCue.Speak(SpeechScript.DONE_LINE, flush = false)
        out += TimerCue.Finished
        return out
    }

    /** An exercise's own end is not the run's: its Finished and closing line are dropped (the next get-ready follows). */
    private fun inner(cues: List<TimerCue>): List<TimerCue> =
        cues.filterNot { it == TimerCue.Finished || (it is TimerCue.Speak && it.text == SpeechScript.DONE_LINE) }

    /** What is left: this get-ready or exercise, then each later get-ready plus its exercise's estimate. */
    private fun leftMs(run: Long, nowMs: Long): Long {
        if (done || links.isEmpty()) return 0
        val l = link ?: return 0
        val here = if (inTransition) {
            val t = if (started) (run - transitionStartMs).coerceIn(0, l.transitionMs) else 0
            (l.transitionMs - t) + estimates[index]
        } else l.core.snapshot(nowMs).let { (it.totalMs - it.elapsedMs).coerceAtLeast(0) }
        var later = 0L
        for (j in index + 1 until links.size) later += links[j].transitionMs + estimates[j]
        return here + later
    }

    private fun ceilSeconds(ms: Long): Int = ((ms.coerceAtLeast(0) + 999) / 1000).toInt()

    companion object {
        /** The get-ready before a timed exercise; rep exercises add their own 5 s get-ready, so theirs is shorter. */
        const val TRANSITION_MS = 10_000L
        const val REP_TRANSITION_MS = 5_000L
        private const val STEP_STRIDE = 1_000
    }
}
