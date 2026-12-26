package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Invented fixtures only (D9). */
class HomeNavTest {
    private val programme = Programme(id = "fx", title = "Fixture", weeks = (0 until 2).map { w ->
        Week("W$w", days = (0 until 7).map { d -> Day(w * 7 + d, "Day ${d + 1}", 10, false, emptyList()) })
    }, exercises = emptyMap())

    @Test fun backFromTheOtherTabsGoesToProgressAndFromProgressLeaves() {
        assertNull(HomeNav.back(HomeTab.PROGRESS))
        for (tab in listOf(HomeTab.TODAY, HomeTab.WENT, HomeTab.SETTINGS)) assertEquals(HomeTab.PROGRESS, HomeNav.back(tab))
    }

    @Test fun theBarOrderIsProgressTodayHowItWentSettings() {
        assertEquals(listOf(HomeTab.PROGRESS, HomeTab.TODAY, HomeTab.WENT, HomeTab.SETTINGS), HomeTab.entries)
    }

    @Test fun aTabIsReadBackFromItsExtraOrSavedNameAndUnknownIsProgress() {
        assertEquals(HomeTab.WENT, HomeTab.from("went"))
        assertEquals(HomeTab.SETTINGS, HomeTab.from("SETTINGS"))
        assertEquals(HomeTab.TODAY, HomeTab.from(HomeTab.TODAY.name))
        assertEquals(HomeTab.PROGRESS, HomeTab.from(null))
        assertEquals(HomeTab.PROGRESS, HomeTab.from("nope"))
    }

    @Test fun aTrailMapTapSelectsTheDayAndSwitchesToToday() {
        val picked = mutableListOf<Int>()
        assertEquals(HomeTab.TODAY, HomeNav.trailTap(9) { picked += it })
        assertEquals(listOf(9), picked)
    }

    @Test fun settingsDoneReturnsToProgress() {
        assertEquals(HomeTab.PROGRESS, HomeNav.afterSettingsDone)
    }

    @Test fun stepDayCrossesWeeksAndStopsAtTheEnds() {
        assertEquals(7, HomeNav.stepDay(programme, 6, 1))
        assertEquals(6, HomeNav.stepDay(programme, 7, -1))
        assertNull(HomeNav.stepDay(programme, 0, -1))
        assertNull(HomeNav.stepDay(programme, 13, 1))
        assertNull(HomeNav.stepDay(programme, 99, 1))
    }

    @Test fun showMeScrollsToTheAdviceRowWhateverTheCardCount() {
        val rows = TodayRow.list(3, listOf(0, 1, 2))
        assertEquals(listOf("weeks", "sheet-top", "item-3-0", "item-3-1", "item-3-2", "sheet-bottom", "bottom-space"), rows.map { it.key })
        assertEquals(1, TodayRow.adviceIndex(rows))
        assertEquals(TodayRow.SheetTop, rows[TodayRow.adviceIndex(TodayRow.list(3, emptyList()))])
    }

    @Test fun rowKeysAreUnique() {
        val rows = TodayRow.list(0, (0 until 6).toList())
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
    }
}
