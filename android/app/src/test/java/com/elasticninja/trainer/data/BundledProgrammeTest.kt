package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.ProgrammeBundle
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BundledProgrammeTest {
    private val bundle = Json { ignoreUnknownKeys = true }
        .decodeFromString<ProgrammeBundle>(File("src/main/assets/programmes/snowboard-5wk.json").readText())

    @Test fun hasFifteenSessionsOverFiveWeeks() {
        assertEquals("snowboard-5wk", bundle.programme.id)
        assertEquals(5, bundle.programme.weeks)
        assertEquals(15, bundle.programme.sessions.size)
        assertEquals(3, bundle.programme.sessions.groupBy { it.week }.values.map { it.size }.distinct().single())
    }

    @Test fun everyReferencedExerciseExists() {
        val ids = bundle.exercises.map { it.id }.toSet()
        assertEquals(bundle.exercises.size, ids.size)
        bundle.programme.sessions.flatMap { it.items }.forEach { assertTrue(it.exerciseId, it.exerciseId in ids) }
    }

    @Test fun perSideExercisesSayEachSide() {
        bundle.exercises.filter { it.perSide }.forEach { assertTrue(it.id, "each side" in it.howTo.lowercase()) }
    }

    @Test fun warmupFirstRestDaysAndLandingCap() {
        val jumps = setOf("jump-squat", "tuck-jump", "skater-hop")
        bundle.programme.sessions.forEach { s ->
            assertEquals(s.id, "warmup", s.items.first().exerciseId)
            assertTrue(s.id, s.day in listOf(1, 3, 5))
            val landings = s.items.filter { it.exerciseId in jumps }.sumOf { i ->
                (i.sets ?: bundle.exercises.first { it.id == i.exerciseId }.defaultSets) *
                    (i.reps ?: bundle.exercises.first { it.id == i.exerciseId }.defaultReps)
            }
            assertTrue("${s.id} landings=$landings", landings <= 100)
        }
    }
}
