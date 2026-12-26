package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.domain.progress.CustomAchievement
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.progress.TestScores
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Test

class ScoreInputTest {
    @Test fun commaBecomesPoint() {
        assertEquals("1.5", ScoreInput.sanitise("1,5"))
        assertEquals("1.5", ScoreInput.display("1,5"))
    }

    @Test fun acceptsPlainNumbers() {
        listOf("0", "12", "-5", "3.25", ".5", "-.5", "1e3", "2E-2").forEach { assertEquals(it, ScoreInput.sanitise(it)) }
    }

    @Test fun rejectsJunkAsBlank() {
        listOf("", "-", "1.", "abc", "1.2.3", "+5", "--1", "1e", " 5", "5 ").forEach { assertEquals(it, "", ScoreInput.sanitise(it)) }
    }

    @Test fun lengthIsCapped() {
        assertEquals("12345678", ScoreInput.sanitise("1234567890123"))
        assertEquals(ScoreInput.MAX_CHARS, ScoreInput.display("9".repeat(50)).length)
    }

    @Test fun domainStillHandlesANegativeStart() {
        assertEquals("+10", TestScores.change(listOf("-5", "", "5")))
    }

    @Test fun commaScoreFeedsChange() {
        val s = TestScores.setScore(ProgressState(), "k", 0, ScoreInput.sanitise("1,5"))
        val s2 = TestScores.setScore(s, "k", 2, ScoreInput.sanitise("2,5"))
        assertEquals("+1", TestScores.change(s2.tests.getValue("k")))
    }

    @Test fun scoresAndCustomAchievementsRoundTripThroughAppJson() {
        var s = TestScores.setScore(ProgressState(programmeId = "p"), "k", 0, "-5")
        s = TestScores.setScore(s, "k", 2, "1.5")
        s = s.copy(custom = listOf(CustomAchievement("goal", true)), own = setOf(1))
        val back = AppJson.decodeFromString<ProgressState>(AppJson.encodeToString(s))
        assertEquals(s, back)
    }
}

class ScoreInputFilterTest {
    @Test fun filterKeepsDigitsAndOnePoint() {
        assertEquals("12", ScoreInput.filter("1", "1 2"))
        assertEquals("1.2", ScoreInput.filter("1.", "1.2"))
        assertEquals("1.2", ScoreInput.filter("1.2", "1.2.3"))
        assertEquals("5", ScoreInput.filter("", "-5"))
        assertEquals("1.5", ScoreInput.filter("1", "1,5"))
    }

    @Test fun filterRejectsInsertionPastTheCapInsteadOfTruncating() {
        assertEquals("12345678", ScoreInput.filter("12345678", "123456789"))
        assertEquals("12345678", ScoreInput.filter("12345678", "912345678"))
    }

    @Test fun trailingPointSettlesAndCommitsWithoutWipingTheValue() {
        assertEquals("1", ScoreInput.settle("1."))
        assertEquals("1", ScoreInput.commit("1."))
        assertEquals("", ScoreInput.commit("."))
        assertEquals("1.5", ScoreInput.commit("1.5"))
    }

    @Test fun focusedFieldKeepsTypedTextWhateverArrivesLate() {
        // A stale or late stored value (the repository saves on IO) must not replace keystrokes.
        assertEquals("12", ScoreInput.shown(local = "12", stored = "1", focused = true))
        assertEquals("1.5", ScoreInput.shown(local = "1.5", stored = "1", focused = true))
        assertEquals("1", ScoreInput.shown(local = "12", stored = "1", focused = false))
    }

    @Test fun restoreCustomPutsTheGoalBack() {
        val s = com.elasticninja.trainer.domain.progress.ProgressState(custom = listOf(CustomAchievement("a"), CustomAchievement("c")))
        val back = com.elasticninja.trainer.domain.progress.Achievements.restoreCustom(s, 1, CustomAchievement("b", true))
        assertEquals(listOf("a", "b", "c"), back.custom.map { it.text })
        assertEquals(3, com.elasticninja.trainer.domain.progress.Achievements.restoreCustom(s, 9, CustomAchievement("z")).custom.size)
    }
}
