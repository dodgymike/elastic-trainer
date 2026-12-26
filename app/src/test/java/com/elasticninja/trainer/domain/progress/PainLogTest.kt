package com.elasticninja.trainer.domain.progress

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.data.ProgrammeProgress
import com.elasticninja.trainer.data.ProgressCodec
import com.elasticninja.trainer.data.ResultExport
import com.elasticninja.trainer.data.TestFixtures
import com.elasticninja.trainer.domain.safety.DayAdvice
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented fixtures only. */
class PainLogTest {
    private val copy = PainCopy(
        areas = listOf(PainCopy.Area("area1", "Area A", "Area A, 0-10", "Ease A"), PainCopy.Area("area2", "Area B", "Area B, 0-10", "Ease B")),
        stop = "Stop text", headingTemplate = "{label} at {score}.", panelTitle = "Panel", notLogged = "Not logged",
        rules = emptyList(), urgent = PainCopy.Rule("U", "u"), notTreatment = "N",
    )
    private val G = "Generic stop"

    @Test fun setPainStoresAndReads() {
        val s = PainLog.setPain(ProgressState(), 3, PainEntry(2, 7, "fixture note"))
        assertEquals(PainEntry(2, 7, "fixture note"), PainLog.entry(s, 3))
        assertNull(PainLog.entry(s, 2))
    }

    @Test fun negativeScoresAreNotLoggedAndHighOnesClampTo10() {
        val s = PainLog.setPain(ProgressState(), 0, PainEntry(-1, 11, "x"))
        assertEquals(PainEntry(null, 10, "x"), PainLog.entry(s, 0))
        // A stored out-of-range value (hand-edited JSON) reads the same way.
        val raw = ProgressState(pain = mapOf(0 to PainEntry(42, -3)))
        assertEquals(PainEntry(10, null), PainLog.entry(raw, 0))
    }

    @Test fun noteCapDoesNotSplitASurrogatePair() {
        val emoji = "\uD83D\uDE00"
        val note = "a".repeat(PainLog.MAX_NOTE_CHARS - 1) + emoji + "tail"
        val capped = PainLog.capNote(note)
        assertEquals(PainLog.MAX_NOTE_CHARS - 1, capped.length)
        assertFalse(capped.last().isHighSurrogate())
        assertEquals("a".repeat(998) + emoji, PainLog.capNote("a".repeat(998) + emoji + "b"))
    }

    @Test fun noteIsCappedAtPageMaxLength() {
        val s = PainLog.setPain(ProgressState(), 0, PainEntry(note = "n".repeat(1500)))
        assertEquals(PainLog.MAX_NOTE_CHARS, PainLog.entry(s, 0)!!.note.length)
    }

    @Test fun clearingEverythingRemovesTheDay() {
        val s = PainLog.setPain(PainLog.setPain(ProgressState(), 4, PainEntry(1, null)), 4, PainEntry())
        assertFalse(4 in s.pain)
        assertNull(PainLog.entry(s, 4))
    }

    @Test fun previousIsTheImmediatelyPreviousDayOnly() {
        val s = ProgressState(pain = mapOf(1 to PainEntry(5, 5)))
        assertEquals(PainEntry(5, 5), PainLog.previous(s, 2))
        assertNull(PainLog.previous(s, 3)) // day 2 is empty, so day 1 is not looked at (as the page)
        assertNull(PainLog.previous(s, 0))
        assertNull(PainLog.previous(s, 1))
    }

    @Test fun adviceInputsPairTodayWithPrevious() {
        val s = ProgressState(pain = mapOf(4 to PainEntry(6, null), 5 to PainEntry(null, 2)))
        assertEquals(PainLog.AdviceInputs(null, 6, 2, null), PainLog.adviceInputs(s, 5))
    }

    @Test fun adviceUsesTheHigherOfTodayAndPrevious() {
        val s = ProgressState(pain = mapOf(4 to PainEntry(6, 1), 5 to PainEntry(2, 4)))
        val a = PainLog.adviceFor(s, 5, copy, G) as DayAdvice.Lines
        assertEquals(2, a.lines.size)
        assertTrue(a.lines[0].stop)
        assertEquals("Area A at 6.", a.lines[0].heading)
        assertFalse(a.lines[1].stop)
        assertEquals("Ease B", a.lines[1].text)
    }

    @Test fun adviceNotLoggedAndLowScores() {
        assertEquals(DayAdvice.NotLogged, PainLog.adviceFor(ProgressState(), 0, copy, G))
        val low = ProgressState(pain = mapOf(0 to PainEntry(3, 0)))
        assertEquals(DayAdvice.Lines(emptyList()), PainLog.adviceFor(low, 0, copy, G))
        // A note alone is not a score.
        val note = ProgressState(pain = mapOf(0 to PainEntry(note = "x")))
        assertEquals(DayAdvice.NotLogged, PainLog.adviceFor(note, 0, copy, G))
    }

    @Test fun adviceWithoutCopyFallsBackToGenericStop() {
        val s = ProgressState(pain = mapOf(0 to PainEntry(null, 8)))
        val a = PainLog.adviceFor(s, 0, null, G) as DayAdvice.Lines
        assertEquals(listOf(G), a.lines.map { it.text })
        assertTrue(a.lines.single().stop)
        assertEquals(DayAdvice.Lines(emptyList()), PainLog.adviceFor(ProgressState(pain = mapOf(0 to PainEntry(5, 5))), 0, null, G))
    }

    @Test fun genericStopRowsAreHeadedPerArea() {
        val s = ProgressState(pain = mapOf(0 to PainEntry(7, null), 1 to PainEntry(2, 9)))
        val a = PainLog.adviceFor(s, 1, null, G) { n, score -> "Area $n at $score." } as DayAdvice.Lines
        assertEquals(listOf("Area 1 at 7.", "Area 2 at 9."), a.lines.map { it.heading })
        assertEquals(listOf("area1", "area2"), a.lines.map { it.areaId })
        assertTrue(a.lines.all { it.stop && it.text == G })
    }

    @Test fun oldJsonWithoutPainDecodes() {
        val s = AppJson.decodeFromString(ProgressState.serializer(), """{"programmeId":"fx","done":[0,1]}""")
        assertEquals(emptyMap<Int, PainEntry>(), s.pain)
        assertEquals(setOf(0, 1), s.done)
    }

    @Test fun painRoundTripsAndPartialEntriesDecode() {
        val s = PainLog.setPain(ProgressState("fx"), 2, PainEntry(1, null, "n"))
        assertEquals(s, AppJson.decodeFromString(ProgressState.serializer(), AppJson.encodeToString(ProgressState.serializer(), s)))
        val partial = AppJson.decodeFromString(ProgressState.serializer(), """{"pain":{"3":{"area2":4}}}""")
        assertEquals(PainEntry(null, 4, ""), partial.pain[3])
    }

    @Test fun painNeverReachesTheUpload() {
        val results = listOf(TestFixtures.result("r1"), TestFixtures.result("r2"))
        val before = ResultExport.toUploadJson(results)
        val marker = "pain-marker-note"
        val full = (0 until 28).fold(ProgressState("snowboard-5wk")) { s, d -> PainLog.setPain(s, d, PainEntry(9, 10, marker)) }
        assertEquals(28, full.pain.size)
        val after = ResultExport.toUploadJson(results)
        assertEquals(before, after)
        for (k in listOf(marker, "pain", "area1", "area2", "note")) assertFalse(k, after.contains(k))
    }

    // Security L2: stored progress bypasses setPain, so the load path cleans it too. Days the programme no longer
    // has keep their notes (a shortened re-import must not delete user data).
    @Test fun loadCleansStoredPainAndKeepsDaysOutsideTheProgramme() {
        val p = Programme("fx", "T", listOf(Week("W1", days = listOf(
            Day(0, "D0", 10, false, listOf(Item("a", "1"))), Day(1, "D1", 10, false, listOf(Item("a", "1")))))),
            mapOf("a" to Exercise("a", "k", "A", "x")))
        val stored = ProgressState("fx", pain = mapOf(
            0 to PainEntry(12, -1, "n".repeat(1500)), 1 to PainEntry(-2, null, ""), 9 to PainEntry(4, 11, "o".repeat(1500))))
        val root = AppJson.parseToJsonElement(ProgressCodec.encode(p, ProgrammeProgress(stored))) as kotlinx.serialization.json.JsonObject
        val loaded = ProgressCodec.decode(root, p).state
        assertEquals(setOf(0, 9), loaded.pain.keys)
        assertEquals(PainEntry(10, null, "n".repeat(PainLog.MAX_NOTE_CHARS)), loaded.pain[0])
        assertEquals(PainEntry(4, 10, "o".repeat(PainLog.MAX_NOTE_CHARS)), loaded.pain[9])
    }
}
