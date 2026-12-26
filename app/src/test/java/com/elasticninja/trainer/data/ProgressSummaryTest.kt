package com.elasticninja.trainer.data

import com.elasticninja.trainer.engine.SessionEngine
import com.elasticninja.trainer.engine.SessionPlanner
import com.elasticninja.trainer.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.ceil

class ProgressSummaryTest {
    private fun data(results: List<SessionResult> = emptyList(), overrides: Map<String, TimingOverride> = emptyMap(),
                     bundle: ProgrammeBundle = TestFixtures.bundle(), start: Long = 100, event: Long = 114) =
        AppData(bundle, UserState(bundle.programme.id, start, event, overrides, results))

    @Test fun freshStateHasFirstSessionNext() {
        val s = ProgressSummary.from(data(), 100)
        assertEquals("s1", s.nextSession?.id)
        assertEquals(0, s.completionPercent)
        assertEquals(3, s.sessionsTotal)
        assertEquals(14L, s.daysToEvent)
        assertEquals(listOf(true, false, false), s.weeks.flatMap { it.sessions }.map { it.isNext }.let { listOf(it[0], it[1], it[2]) })
    }

    @Test fun nextSkipsDoneAndIncompleteDoesNotCount() {
        val r = listOf(TestFixtures.result("1", "s1", programmeId = "p"), TestFixtures.result("2", "s2", completed = false, programmeId = "p"))
        val s = ProgressSummary.from(data(r), 100)
        assertEquals(1, s.sessionsDone)
        assertEquals("s2", s.nextSession?.id)
        assertEquals(33, s.completionPercent)
        assertTrue(s.weeks[0].sessions[0].done)
        assertFalse(s.weeks[0].sessions[1].done)
    }

    @Test fun allDoneHasNoNext() {
        val r = listOf("s1", "s2", "s3").map { TestFixtures.result(it, it, programmeId = "p") }
        val s = ProgressSummary.from(data(r), 100)
        assertNull(s.nextSession)
        assertEquals(100, s.completionPercent)
        assertTrue(s.weeks.flatMap { it.sessions }.none { it.isNext })
    }

    @Test fun totalsOnlyCountThisProgramme() {
        val r = listOf(
            TestFixtures.result("1", "s1", programmeId = "p", active = 130, reps = 7),
            TestFixtures.result("2", "s1", programmeId = "other", active = 6000, reps = 500),
        )
        val s = ProgressSummary.from(data(r), 100)
        assertEquals(3, s.totalActiveMinutes)
        assertEquals(7, s.totalReps)
    }

    @Test fun shortSessionShowsAtLeastOneMinute() {
        val s = ProgressSummary.from(data(listOf(TestFixtures.result("1", "s1", programmeId = "p", active = 20))), 100)
        assertEquals(1, s.totalActiveMinutes)
        assertEquals(0, ProgressSummary.from(data(), 100).totalActiveMinutes)
    }

    @Test fun currentWeekIsClamped() {
        assertEquals(1, ProgressSummary.from(data(), 90).currentWeek)
        assertEquals(1, ProgressSummary.from(data(), 106).currentWeek)
        assertEquals(2, ProgressSummary.from(data(), 107).currentWeek)
        assertEquals(2, ProgressSummary.from(data(), 400).currentWeek)
    }

    @Test fun daysToEventCanBeNegative() {
        assertEquals(-6L, ProgressSummary.from(data(), 120).daysToEvent)
    }

    @Test fun noSessionsMeansZeroPercent() {
        val b = TestFixtures.bundle(sessions = emptyList())
        val s = ProgressSummary.from(data(bundle = b), 100)
        assertEquals(0, s.completionPercent)
        assertNull(s.nextSession)
    }

    @Test fun estimatesFollowItemOverrideDefaultPrecedence() {
        // Engine estimate: 5 s READY + work + every rest except after the final set.
        // a: 5 + 2 sets * (10 reps * 3s) + 30 rest = 95s -> 2 min
        assertEquals(2, ProgressSummary.from(data(), 100).weeks[0].sessions[0].estimatedMinutes)
        // h: 2 * 30 + 30 + 5 = 95s -> 2 min
        assertEquals(2, ProgressSummary.from(data(), 100).weeks[0].sessions[1].estimatedMinutes)
        // override repSeconds 6, rest 60: 2*60 + 60 + 5 = 185 -> 4 min
        val ov = mapOf("a" to TimingOverride(6.0, 60))
        assertEquals(4, ProgressSummary.from(data(overrides = ov), 100).weeks[0].sessions[0].estimatedMinutes)
        // item sets/reps apply: sets 1, reps 5, single set so no rest -> 5*6+5 = 35s -> 1 min
        val b = TestFixtures.bundle(sessions = listOf(
            PlannedSession("s1", 1, 1, "t", items = listOf(SessionItem("a", sets = 1, reps = 5, restSeconds = 999))),
            PlannedSession("s2", 1, 2, "t", items = listOf(SessionItem("a", sets = 3, reps = 10, restSeconds = 100))),
        ))
        val w = ProgressSummary.from(data(overrides = ov, bundle = b), 100).weeks[0].sessions
        assertEquals(1, w[0].estimatedMinutes)
        // user rest 60 beats item rest 100 (D7): 3*60 + 60*2 + 5 = 305s -> 6 min
        assertEquals(6, w[1].estimatedMinutes)
    }

    @Test fun estimatesUseTheOverridesOfThisProgrammeOnly() {
        val mine = mapOf("p:a" to TimingOverride(6.0, 60))
        assertEquals(4, ProgressSummary.from(data(overrides = mine), 100).weeks[0].sessions[0].estimatedMinutes)
        val theirs = mapOf("other:a" to TimingOverride(6.0, 60))
        assertEquals(2, ProgressSummary.from(data(overrides = theirs), 100).weeks[0].sessions[0].estimatedMinutes)
    }

    @Test fun estimateIncludesRestBetweenExercisesAndOneReady() {
        // Regression: the old formula skipped inter-item rest and added READY per item.
        // 5 + 3 * 90 + 2 * 30 between items = 335 s -> 6 min (old formula said 5).
        val b = TestFixtures.bundle(sessions = listOf(
            PlannedSession("s1", 1, 1, "t", items = listOf(SessionItem("a"), SessionItem("a"), SessionItem("a"))),
        ))
        assertEquals(6, ProgressSummary.from(data(bundle = b), 100).weeks[0].sessions[0].estimatedMinutes)
    }

    @Test fun estimateCountsBothSidesOfPerSideExercise() {
        val side = TestFixtures.exercise("a").copy(perSide = true)
        val b = TestFixtures.bundle(exercises = listOf(side))
        // 5 + 90 (left) + 30 switch + 90 (right) = 215 s -> 4 min
        assertEquals(4, ProgressSummary.from(data(bundle = b), 100).weeks[0].sessions[0].estimatedMinutes)
    }

    @Test fun estimateMatchesWhatTheEngineRuns() {
        val b = AppJson.decodeFromString<ProgrammeBundle>(TestFixtures.seedText)
        val d = AppData(b, UserState(b.programme.id, 0, 35))
        val s = ProgressSummary.from(d, 0)
        s.weeks.flatMap { it.sessions }.forEach {
            val engine = SessionEngine(SessionPlanner.plan(it.session, d.exercisesById, d.user.overrides))
            engine.start(0)
            engine.tick(10L * 60 * 60 * 1000)
            val ranMs = 5_000 + engine.state.sessionElapsedMs // READY is not part of sessionElapsedMs
            assertEquals(it.session.id, ceil(ranMs / 60_000.0).toInt(), it.estimatedMinutes)
        }
    }

    @Test fun bundledProgrammeSessionsAreRealisticLength() {
        val b = AppJson.decodeFromString<ProgrammeBundle>(TestFixtures.seedText)
        val s = ProgressSummary.from(AppData(b, UserState(b.programme.id, 0, 35)), 0)
        s.weeks.flatMap { it.sessions }.forEach { assertTrue("${it.session.id}=${it.estimatedMinutes}", it.estimatedMinutes in 15..55) }
    }
}
