package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.*
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class BundleValidatorTest {
    private fun json(b: ProgrammeBundle) = AppJson.encodeToString(b)
    private fun errorsOf(b: ProgrammeBundle) = BundleValidator.validate(json(b)).second
    private fun base() = TestFixtures.bundle()
    private fun withEx(f: (Exercise) -> Exercise) = base().let { it.copy(exercises = listOf(f(it.exercises[0]), it.exercises[1])) }
    private fun withSession(s: PlannedSession) = base().let { it.copy(programme = it.programme.copy(sessions = listOf(s))) }
    private fun session(items: List<SessionItem> = listOf(SessionItem("a")), week: Int = 1, id: String = "x") =
        PlannedSession(id, week, 1, "t", items = items)

    @Test fun bundledAssetIsValid() {
        val (bundle, errors) = BundleValidator.validate(TestFixtures.seedText)
        assertEquals(emptyList<String>(), errors)
        assertEquals(15, bundle!!.programme.sessions.size)
        val ids = bundle.exercises.map { it.id }.toSet()
        assertTrue(bundle.programme.sessions.flatMap { it.items }.all { it.exerciseId in ids })
    }

    @Test fun rejectsTooLarge() {
        val (b, e) = BundleValidator.validate(" ".repeat(1_000_001))
        assertNull(b); assertTrue(e.single().contains("too large"))
    }

    @Test fun rejectsMalformedJson() {
        val (b, e) = BundleValidator.validate("{oops")
        assertNull(b); assertEquals(1, e.size)
        assertNull(BundleValidator.validate("").first)
        assertNull(BundleValidator.validate("""{"exercises":"nope"}""").first)
    }

    @Test fun rejectsWrongSchemaVersion() {
        val e = errorsOf(base().copy(schemaVersion = 2))
        assertTrue(e.single().contains("schemaVersion"))
    }

    @Test fun acceptsValidBundle() = assertEquals(emptyList<String>(), errorsOf(base()))

    @Test fun rejectsBlankAndDuplicateExerciseIds() {
        assertTrue(errorsOf(withEx { it.copy(id = " ") }).any { it.contains("blank id") })
        assertTrue(errorsOf(withEx { it.copy(id = "h") }).any { it.contains("Duplicate exercise id 'h'") })
    }

    @Test fun rejectsUnknownExerciseReference() {
        val e = errorsOf(withSession(session(listOf(SessionItem("burpee")), id = "w2d1")))
        assertEquals(listOf("Session w2d1 uses unknown exercise 'burpee'"), e)
    }

    @Test fun rejectsTooManyItems() {
        assertTrue(errorsOf(withSession(session(List(51) { SessionItem("a") }))).any { it.contains("too many items") })
        assertEquals(emptyList<String>(), errorsOf(withSession(session(List(50) { SessionItem("a") }))))
    }

    @Test fun rejectsTooManyExercisesAndSessions() {
        val exs = List(501) { TestFixtures.exercise("e$it") }
        assertTrue(errorsOf(base().copy(exercises = exs)).any { it.contains("Too many exercises") })
        val sess = List(1001) { session(id = "s$it") }
        assertTrue(errorsOf(base().let { it.copy(programme = it.programme.copy(sessions = sess)) }).any { it.contains("Too many sessions") })
    }

    @Test fun rejectsLongStrings() {
        assertTrue(errorsOf(withEx { it.copy(howTo = "x".repeat(2001)) }).any { it.contains("howTo") })
        assertTrue(errorsOf(withEx { it.copy(cues = listOf("x".repeat(2001))) }).any { it.contains("cue") })
        assertEquals(emptyList<String>(), errorsOf(withEx { it.copy(howTo = "x".repeat(2000)) }))
    }

    @Test fun rejectsBadWeeks() {
        assertTrue(errorsOf(base().let { it.copy(programme = it.programme.copy(weeks = 53)) }).any { it.contains("weeks") })
        assertTrue(errorsOf(base().let { it.copy(programme = it.programme.copy(weeks = 0)) }).any { it.contains("weeks") })
        assertTrue(errorsOf(withSession(session(week = 3))).any { it.contains("week 3") })
        assertTrue(errorsOf(withSession(session(week = 0))).any { it.contains("week 0") })
    }

    @Test fun rejectsOutOfRangeDefaults() {
        assertTrue(errorsOf(withEx { it.copy(defaultSets = 0) }).any { it.contains("defaultSets") })
        assertTrue(errorsOf(withEx { it.copy(defaultSets = 21) }).any { it.contains("defaultSets") })
        assertTrue(errorsOf(withEx { it.copy(defaultReps = 201) }).any { it.contains("defaultReps") })
        assertTrue(errorsOf(withEx { it.copy(defaultHoldSeconds = 601) }).any { it.contains("defaultHoldSeconds") })
        assertTrue(errorsOf(withEx { it.copy(defaultRepSeconds = 0.4) }).any { it.contains("defaultRepSeconds") })
        assertTrue(errorsOf(withEx { it.copy(defaultRepSeconds = 30.1) }).any { it.contains("defaultRepSeconds") })
        assertTrue(errorsOf(withEx { it.copy(defaultRestSeconds = -1) }).any { it.contains("defaultRestSeconds") })
        assertTrue(errorsOf(withEx { it.copy(defaultRestSeconds = 601) }).any { it.contains("defaultRestSeconds") })
        assertEquals(emptyList<String>(), errorsOf(withEx { it.copy(defaultRepSeconds = 0.5, defaultRestSeconds = 0) }))
    }

    @Test fun rejectsOutOfRangeItemOverrides() {
        fun bad(i: SessionItem, key: String) = assertTrue(key, errorsOf(withSession(session(listOf(i)))).any { it.contains(key) })
        bad(SessionItem("a", sets = 21), "sets")
        bad(SessionItem("a", reps = 0), "reps")
        bad(SessionItem("a", holdSeconds = 601), "holdSeconds")
        bad(SessionItem("a", restSeconds = 601), "restSeconds")
    }

    @Test fun errorsAreCappedAtTwenty() {
        val e = errorsOf(withSession(session(List(50) { SessionItem("nope$it") })))
        assertEquals(20, e.size)
    }

    // --- repository import ---

    private fun repo(dir: java.io.File, today: Long = 5000) = FileTrainerRepository(dir, { TestFixtures.seedText }, { today })

    @Test fun importReplacesBundleResetsDatesKeepsResultsAndMatchingOverrides() = runTest {
        val dir = createTempDirectory("imp").toFile()
        val r = repo(dir)
        r.load()
        r.saveOverride("a", TimingOverride(2.0, 20))
        r.saveOverride("squat", TimingOverride(2.0, 20))
        r.recordResult(TestFixtures.result())
        val res = r.importBundle(json(base()))
        assertEquals(ImportResult.Ok(2, 3), res)
        val d = r.data.value!!
        assertEquals("p", d.user.programmeId)
        assertEquals(5000L, d.user.startEpochDay)
        assertEquals(5000L + 14, d.user.eventEpochDay)
        assertEquals(setOf("a"), d.user.overrides.keys)
        assertEquals(1, d.user.results.size)
        val again = repo(dir); again.load()
        assertEquals("p", again.data.value!!.bundle.programme.id)
    }

    @Test fun failedImportChangesNothing() = runTest {
        val dir = createTempDirectory("imp").toFile()
        val r = repo(dir)
        r.load()
        r.recordResult(TestFixtures.result())
        val before = r.data.value
        val files = listOf("bundle.json", "user.json").map { java.io.File(dir, it).readText() }
        val res = r.importBundle(json(withSession(session(listOf(SessionItem("burpee"))))))
        assertTrue(res is ImportResult.Invalid)
        assertEquals(before, r.data.value)
        assertEquals(files, listOf("bundle.json", "user.json").map { java.io.File(dir, it).readText() })
        assertTrue(r.importBundle("garbage") is ImportResult.Invalid)
        assertEquals(before, r.data.value)
    }
}
