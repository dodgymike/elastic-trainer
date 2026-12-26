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

    @Test fun aFreshDayAndLogHowItWentFocusTheDayHeadingButABarTapDoesNot() {
        assertTrue(HomeNav.trailTap(3) {}.focusDay)
        assertEquals(NavMove(HomeTab.WENT, focusDay = true), HomeNav.logWent())
        assertFalse(HomeNav.logWent().freshExercises)
        for (tab in HomeTab.entries) assertFalse(HomeNav.tabTap(tab).focusDay)
    }

    @Test fun onlyTheTabAMoveWentToTakesItsFocus() {
        val fresh = HomeNav.trailTap(3) {}
        assertTrue(HomeNav.takesDayFocus(fresh, HomeTab.EXERCISES))
        assertFalse(HomeNav.takesDayFocus(fresh, HomeTab.WENT))
        assertTrue(HomeNav.takesDayFocus(HomeNav.logWent(), HomeTab.WENT))
        assertFalse(HomeNav.takesDayFocus(HomeNav.tabTap(HomeTab.WENT), HomeTab.WENT))
        assertFalse(HomeNav.takesDayFocus(null, HomeTab.EXERCISES))
    }

    @Test fun aFocusRequestIsDroppedWhenAnotherTabShows() {
        val fresh = HomeNav.trailTap(3) {}
        assertEquals(fresh, HomeNav.keepFocusRequest(fresh, HomeTab.EXERCISES))
        assertNull(HomeNav.keepFocusRequest(fresh, HomeTab.SETTINGS))
        assertNull(HomeNav.keepFocusRequest(HomeNav.logWent(), HomeTab.PROGRESS))
        assertNull(HomeNav.keepFocusRequest(null, HomeTab.WENT))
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

    @Test fun howItWentNextStopsAtADatedTodayAndIsFreeWithoutOne() {
        val todayDay = programme.days[4]
        assertEquals(4, HomeNav.wentNext(programme, 3, todayDay))
        assertNull(HomeNav.wentNext(programme, 4, todayDay))
        assertNull(HomeNav.wentNext(programme, 9, todayDay)) // already past today (no snap yet): still no further
        // Without a dated today it steps freely, across weeks, and stops only at the end.
        assertEquals(7, HomeNav.wentNext(programme, 6, null))
        assertNull(HomeNav.wentNext(programme, 13, null))
    }

    @Test fun howItWentSnapsOnlyOnARealEntry() {
        val todayDay = programme.days[4]
        assertEquals(4, HomeNav.enterWent(HomeTab.EXERCISES, HomeTab.WENT, programme, 9, todayDay))
        assertEquals(4, HomeNav.enterWent(HomeTab.PROGRESS, HomeTab.WENT, programme, 9, todayDay))
        // The same tab composed again (rotation, process restore) is not an entry, so the chosen day stays.
        assertNull(HomeNav.enterWent(HomeTab.WENT, HomeTab.WENT, programme, 9, todayDay))
        assertNull(HomeNav.enterWent(HomeTab.WENT, HomeTab.EXERCISES, programme, 9, todayDay))
        assertNull(HomeNav.enterWent(HomeTab.EXERCISES, HomeTab.WENT, programme, 2, todayDay))
        assertTrue(HomeNav.entered(HomeTab.PROGRESS, HomeTab.WENT))
        assertFalse(HomeNav.entered(HomeTab.SETTINGS, HomeTab.SETTINGS))
    }

    @Test fun progressButtonNeverClaimsTodayOutsideThePlan() {
        val inside = ProgressState("fx").withStart(today.minusDays(3))
        assertEquals(StartLabel.START_TODAY, HomeNav.startLabel(programme, inside, today))
        assertEquals(StartLabel.SEE_TODAY, HomeNav.startLabel(programme, inside.copy(done = setOf(3)), today))
        // Before the start and after the last day the button opens the next day and says so.
        assertEquals(StartLabel.OPEN_NEXT, HomeNav.startLabel(programme, ProgressState("fx").withStart(today.plusDays(2)), today))
        assertEquals(StartLabel.OPEN_NEXT, HomeNav.startLabel(programme, ProgressState("fx").withStart(today.minusDays(20)), today))
        // Without a start date it keeps the launch rule's labels.
        assertEquals(StartLabel.START_TODAY, HomeNav.startLabel(programme, ProgressState("fx"), today))
        assertNull(HomeNav.startLabel(programme.copy(weeks = emptyList()), ProgressState("fx"), today))
    }
}
