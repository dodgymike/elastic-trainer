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
class HomeNavTest {
    private val programme = Programme(id = "fx", title = "Fixture", weeks = (0 until 2).map { w ->
        Week("W$w", days = (0 until 7).map { d -> Day(w * 7 + d, "Day ${d + 1}", 10, false, emptyList()) })
    }, exercises = emptyMap())
    private val today = LocalDate.of(2030, 3, 10)

    @Test fun backFromTheOtherTabsGoesToProgressAndFromProgressLeaves() {
        assertNull(HomeNav.back(HomeTab.PROGRESS))
        for (tab in listOf(HomeTab.EXERCISES, HomeTab.WENT, HomeTab.SETTINGS)) assertEquals(HomeTab.PROGRESS, HomeNav.back(tab))
    }

    @Test fun theBarOrderIsProgressExercisesHowItWentSettings() {
        assertEquals(listOf(HomeTab.PROGRESS, HomeTab.EXERCISES, HomeTab.WENT, HomeTab.SETTINGS), HomeTab.entries)
    }

    @Test fun aTabIsReadBackFromItsExtraOrSavedNameAndUnknownIsProgress() {
        assertEquals(HomeTab.WENT, HomeTab.from("went"))
        assertEquals(HomeTab.SETTINGS, HomeTab.from("SETTINGS"))
        assertEquals(HomeTab.EXERCISES, HomeTab.from(HomeTab.EXERCISES.name))
        assertEquals(HomeTab.EXERCISES, HomeTab.from("today"))
        assertEquals(HomeTab.PROGRESS, HomeTab.from(null))
        assertEquals(HomeTab.PROGRESS, HomeTab.from("nope"))
    }

    @Test fun aTrailMapTapSelectsTheDayAndOpensExercisesAtTheTop() {
        val picked = mutableListOf<Int>()
        assertEquals(NavMove(HomeTab.EXERCISES, freshExercises = true), HomeNav.trailTap(9) { picked += it })
        assertEquals(listOf(9), picked)
    }

    @Test fun aBarTapKeepsEachTabWhereItWas() {
        for (tab in HomeTab.entries) assertFalse(HomeNav.tabTap(tab).freshExercises)
    }

    @Test fun startTodaysExercisesOpensTodayAtTheTop() {
        val picked = mutableListOf<Int>()
        val state = ProgressState("fx").withStart(today.minusDays(9))
        val move = HomeNav.openToday(programme, state, today) { picked += it }
        assertEquals(NavMove(HomeTab.EXERCISES, freshExercises = true), move)
        assertEquals(listOf(9), picked)
        // Without a start date it opens the first day not done, as at launch.
        picked.clear()
        HomeNav.openToday(programme, ProgressState("fx", done = setOf(0, 1)), today) { picked += it }
        assertEquals(listOf(2), picked)
        assertNull(HomeNav.openToday(programme.copy(weeks = emptyList()), ProgressState("fx"), today) { picked += it })
    }

    @Test fun calendarTodayNeedsAStartDateInsideThePlan() {
        assertNull(HomeNav.calendarToday(programme, ProgressState("fx"), today))
        assertEquals(3, HomeNav.calendarToday(programme, ProgressState("fx").withStart(today.minusDays(3)), today)?.index)
        assertNull(HomeNav.calendarToday(programme, ProgressState("fx").withStart(today.plusDays(1)), today))
        assertNull(HomeNav.calendarToday(programme, ProgressState("fx").withStart(today.minusDays(14)), today))
    }

    @Test fun howItWentSnapsAFutureDayBackToToday() {
        val todayDay = programme.days[4]
        assertEquals(4, HomeNav.wentDay(programme, 9, todayDay))
        assertNull(HomeNav.wentDay(programme, 4, todayDay))
        assertNull(HomeNav.wentDay(programme, 2, todayDay))
        assertNull(HomeNav.wentDay(programme, 9, null))
    }

    @Test fun stepDayCrossesWeeksAndStopsAtTheEnds() {
        assertEquals(7, HomeNav.stepDay(programme, 6, 1))
        assertEquals(6, HomeNav.stepDay(programme, 7, -1))
        assertNull(HomeNav.stepDay(programme, 0, -1))
        assertNull(HomeNav.stepDay(programme, 13, 1))
        assertNull(HomeNav.stepDay(programme, 99, 1))
    }

    @Test fun showMeScrollsToTheAdviceRowWhateverTheCardCount() {
        val rows = ExercisesRow.list(3, listOf(0, 1, 2))
        assertEquals(listOf("weeks", "sheet-top", "item-3-0", "item-3-1", "item-3-2", "sheet-bottom"), rows.map { it.key })
        assertEquals(1, ExercisesRow.adviceIndex(rows))
        assertEquals(ExercisesRow.SheetTop, rows[ExercisesRow.adviceIndex(ExercisesRow.list(3, emptyList()))])
    }

    @Test fun rowKeysAreUnique() {
        val rows = ExercisesRow.list(0, (0 until 6).toList())
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
        assertTrue(rows.all { it.key.isNotEmpty() })
    }
}
