package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented fixtures only (D9). */
class DayCardRulesTest {
    private val weighted = Exercise("aa", "strength", "Move A", "Do A.", gymName = "Gym A", gymHowTo = "Do gym A.",
        cue = "Tip A.", gymCue = "Gym tip A.", easier = "Smaller range.", logsWeight = true)
    private val plain = Exercise("bb", "warm", "Move B", "Do B.")
    private fun day(i: Int, vararg items: Item) = Day(i, "Day $i", 20, false, items.toList())
    private val empty = ProgressState("p")

    @Test fun actionFollowsTheDosePlan() {
        assertEquals(CardAction.START_TIMER, DayCardRules.action(Item("aa", "4 × 30 sec")))
        assertEquals(CardAction.START_TIMER, DayCardRules.action(Item("aa", "4 min")))
        assertEquals(CardAction.START_TIMER, DayCardRules.action(Item("aa", "3 × 30 sec each")))
        assertEquals(CardAction.COUNT_REPS, DayCardRules.action(Item("aa", "3 × 10")))
        assertEquals(CardAction.COUNT_REPS, DayCardRules.action(Item("aa", "2 × 8 each leg")))
        // A test item counts up (with a cap), still behind "Start timer", even with a rep-like dose.
        assertEquals(CardAction.START_TIMER, DayCardRules.action(Item("aa", "Max", resultKey = "r1")))
        assertEquals(CardAction.START_TIMER, DayCardRules.action(Item("aa", "3 × 10", resultKey = "r1")))
        // The page never times rest or pack, even with a dose.
        assertEquals(CardAction.NONE, DayCardRules.action(Item("rest", "5 min")))
        assertEquals(CardAction.NONE, DayCardRules.action(Item("pack", "5 min")))
    }

    @Test fun easierLowercasesTheFirstLetterLikeThePage() {
        assertEquals("smaller range.", DayCardRules.easier("Smaller range."))
        assertEquals("already lower", DayCardRules.easier("already lower"))
        assertEquals("1 set only", DayCardRules.easier("1 set only"))
        assertNull(DayCardRules.easier(null))
        assertNull(DayCardRules.easier(""))
        assertNull(DayCardRules.easier("   "))
    }

    @Test fun weightBoxOnlyForMovesThatLogWeights() {
        val d = day(3, Item("aa", "3 × 10"), Item("bb", "4 min"))
        var s = DayProgress.logWeight(empty, d, Mode.HOME, "bb", "9 kg")
        s = DayProgress.logWeight(s, day(1), Mode.HOME, "bb", "8 kg")
        val b = DayCardRules.details(s, d, d.items[1], plain, Mode.HOME)
        assertFalse(b.weightBox)
        assertEquals("", b.weight)
        assertNull(b.lastTime)
        assertTrue(DayCardRules.details(empty, d, d.items[0], weighted, Mode.HOME).weightBox)
    }

    @Test fun lastTimeIsPerPlaceAndFromEarlierDaysOnly() {
        val d = day(5, Item("aa", "3 × 10"))
        var s = DayProgress.logWeight(empty, day(1), Mode.HOME, "aa", "5 kg")
        s = DayProgress.logWeight(s, day(2), Mode.GYM, "aa", "20 kg")
        s = DayProgress.logWeight(s, day(4), Mode.HOME, "aa", "")
        s = DayProgress.logWeight(s, d, Mode.HOME, "aa", "6 kg")
        s = DayProgress.logWeight(s, day(7), Mode.HOME, "aa", "7 kg")
        val home = DayCardRules.details(s, d, d.items[0], weighted, Mode.HOME)
        assertEquals("6 kg", home.weight)
        assertEquals("5 kg", home.lastTime)
        val gym = DayCardRules.details(s, d, d.items[0], weighted, Mode.GYM)
        assertEquals("", gym.weight)
        assertEquals("20 kg", gym.lastTime)
        assertNull(DayCardRules.details(s, day(1, Item("aa", "3 × 10")), d.items[0], weighted, Mode.HOME).lastTime)
    }

    @Test fun textFollowsTheModeWithHomeFallback() {
        val d = day(0, Item("aa", "3 × 10"), Item("bb", "4 min"))
        val home = DayCardRules.details(empty, d, d.items[0], weighted, Mode.HOME)
        assertEquals("Tip A.", home.cue)
        assertEquals("Do A.", home.howTo)
        assertEquals("smaller range.", home.easier)
        val gym = DayCardRules.details(empty, d, d.items[0], weighted, Mode.GYM)
        assertEquals("Gym tip A.", gym.cue)
        assertEquals("Do gym A.", gym.howTo)
        val b = DayCardRules.details(empty, d, d.items[1], plain, Mode.GYM)
        assertNull(b.cue)
        assertEquals("Do B.", b.howTo)
        assertNull(b.easier)
        assertTrue(b.hasSheet)
    }

    @Test fun sheetHiddenOnlyWhenEmpty() {
        val bare = Exercise("cc", "cool", "Move C", "  ")
        val d = day(0, Item("cc", "4 min"))
        assertFalse(DayCardRules.details(empty, d, d.items[0], bare, Mode.HOME).hasSheet)
        assertTrue(DayCardRules.details(empty, d, d.items[0], bare.copy(easier = "Less."), Mode.HOME).hasSheet)
        assertTrue(DayCardRules.details(empty, d, d.items[0], bare.copy(logsWeight = true), Mode.HOME).hasSheet)
    }
}
