package com.elasticninja.trainer.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusHolderTest {
    private class FakeGate(var grant: Boolean = true) : FocusGate {
        var requests = 0
        var abandons = 0
        override fun request() = grant.also { requests++ }
        override fun abandon() { abandons++ }
    }

    private class FakeScheduler : DelayScheduler {
        val tasks = mutableListOf<() -> Unit>()
        var cancelled = 0
        override fun postDelayed(delayMs: Long, task: () -> Unit): () -> Unit {
            val entry = task
            tasks += entry
            return { tasks -= entry; cancelled++ }
        }
        fun fire() = tasks.toList().also { tasks.clear() }.forEach { it() }
    }

    @Test fun overlappingCuesShareOneRequestAndTheLastReleaseAbandons() {
        val gate = FakeGate()
        val h = FocusHolder(gate)
        assertTrue(h.acquire()); assertTrue(h.acquire())
        assertEquals(1, gate.requests)
        h.release()
        assertEquals(0, gate.abandons)
        h.release()
        assertEquals(1, gate.abandons)
        h.release() // extra release is ignored
        assertEquals(1, gate.abandons)
    }

    @Test fun refusedFocusSkipsTheCueAndCountsNothing() {
        val gate = FakeGate(grant = false)
        val h = FocusHolder(gate)
        assertFalse(h.acquire())
        h.release()
        assertEquals(0, gate.abandons)
        gate.grant = true
        assertTrue(h.acquire())
        assertEquals(2, gate.requests)
    }

    @Test fun lingerKeepsFocusAcrossLinesAndReleasesAfterTheDelay() {
        val gate = FakeGate(); val sched = FakeScheduler()
        val f = LingeringFocus(FocusHolder(gate), sched)
        assertTrue(f.hold()); f.releaseSoon()
        assertEquals(0, gate.abandons)
        assertTrue(f.hold()) // next rep cancels the release
        assertEquals(1, gate.requests)
        f.releaseSoon()
        sched.fire()
        assertEquals(1, gate.abandons)
        assertTrue(f.hold())
        assertEquals(2, gate.requests)
    }

    @Test fun releaseNowDropsFocusAtOnceAndCancelsTheTimer() {
        val gate = FakeGate(); val sched = FakeScheduler()
        val f = LingeringFocus(FocusHolder(gate), sched)
        f.hold(); f.releaseSoon(); f.releaseNow()
        assertEquals(1, gate.abandons)
        assertTrue(sched.tasks.isEmpty())
    }

    @Test fun lingeringHoldAndABeepShareTheSingleRequest() {
        val gate = FakeGate()
        val holder = FocusHolder(gate)
        val f = LingeringFocus(holder, FakeScheduler())
        f.hold(); holder.acquire()
        assertEquals(1, gate.requests)
        f.releaseNow()
        assertEquals(0, gate.abandons)
        holder.release()
        assertEquals(1, gate.abandons)
    }

    @Test fun aStaleScheduledReleaseDoesNothingEvenIfCancelFailed() {
        val gate = FakeGate()
        val tasks = mutableListOf<() -> Unit>()
        val f = LingeringFocus(FocusHolder(gate), { _, task -> tasks += task; {} }) // cancel is a no-op
        f.hold(); f.releaseSoon(); f.hold()
        tasks.forEach { it() }
        assertEquals(0, gate.abandons)
    }
}
