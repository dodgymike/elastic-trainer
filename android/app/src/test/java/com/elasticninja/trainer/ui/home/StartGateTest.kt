package com.elasticninja.trainer.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartGateTest {
    @Test fun aFreshOpenShowsTheChooser() {
        assertTrue(StartGate.showChooser(saved = null, timerActive = false))
    }

    @Test fun aFreshOpenWithATimerOrDayRunOpenSkipsTheChooser() {
        assertFalse(StartGate.showChooser(saved = null, timerActive = true))
    }

    @Test fun rotationAndReturningFromTheBackgroundKeepTheSavedDecision() {
        // The chooser was shown: a timer started since (or not) does not change the restored screen.
        assertTrue(StartGate.showChooser(saved = true, timerActive = false))
        assertTrue(StartGate.showChooser(saved = true, timerActive = true))
        // It was skipped for a running timer: the timer may have ended since, but the user stays where they were.
        assertFalse(StartGate.showChooser(saved = false, timerActive = false))
        assertFalse(StartGate.showChooser(saved = false, timerActive = true))
    }

    @Test fun thePostRunKeysAreFullAndShort() {
        assertEquals(listOf("full", "short"), PostRunSession.entries.map { it.key })
    }
}
