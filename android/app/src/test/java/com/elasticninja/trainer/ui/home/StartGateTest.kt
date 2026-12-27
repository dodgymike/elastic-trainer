package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented fixtures only (D9). */
class StartGateTest {
    // Two weeks; the 7th day of each week is a rest day; day minutes are 20 + week.
    private val programme = Programme(id = "fx", title = "Fixture", weeks = (0 until 2).map { w ->
        Week("W$w", days = (0 until 7).map { d -> Day(w * 7 + d, "Day ${d + 1}", if (d == 6) 0 else 20 + w, d == 6, emptyList()) })
    }, exercises = emptyMap())
    private val today = LocalDate.of(2030, 3, 10)

    @Test fun aFreshOpenShowsTheChooserUnlessATimerOrDayRunIsOpen() {
        assertTrue(StartGate.showChooser(timerActive = false))
        assertFalse(StartGate.showChooser(timerActive = true))
    }

    @Test fun thePostRunKeysAreFullAndShort() {
        assertEquals(listOf("full", "short"), PostRunSession.entries.map { it.key })
    }

    @Test fun aDatedTrainingDayGivesItsNumberAcrossThePlanAndMinutes() {
        val state = ProgressState("fx").withStart(today.minusDays(8)) // today is the 9th day, week 2
        assertEquals(TodaySummary.Training(9, 21), StartGate.today(programme, state, today))
    }

    @Test fun aDatedRestDayIsRestAndADoneDayIsDone() {
        val rest = ProgressState("fx").withStart(today.minusDays(6))
        assertEquals(TodaySummary.Rest, StartGate.today(programme, rest, today))
        val done = ProgressState("fx", done = setOf(2)).withStart(today.minusDays(2))
        assertEquals(TodaySummary.Done, StartGate.today(programme, done, today))
        assertEquals(TodaySummary.Done, StartGate.today(programme, rest.copy(done = setOf(6)), today))
    }

    @Test fun withoutAStartDateItIsTheFirstDayNotDone() {
        assertEquals(TodaySummary.Next(3), StartGate.today(programme, ProgressState("fx", done = setOf(0, 1)), today))
    }

    @Test fun outsideThePlanItIsTheDayProgressOpens() {
        val before = ProgressState("fx").withStart(today.plusDays(3))
        assertEquals(TodaySummary.Next(1), StartGate.today(programme, before, today))
        val after = ProgressState("fx", done = setOf(0)).withStart(today.minusDays(30))
        assertEquals(TodaySummary.Next(2), StartGate.today(programme, after, today))
    }

    @Test fun aPlanWithNoDaysHasNoSummary() {
        assertNull(StartGate.today(Programme(id = "e", title = "Empty", weeks = emptyList(), exercises = emptyMap()), ProgressState("e"), today))
    }
}
