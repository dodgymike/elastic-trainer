package com.elasticninja.trainer.ui

import com.elasticninja.trainer.data.ImportResult
import com.elasticninja.trainer.ui.progress.ProgressText
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgressTextTest {

    @Test fun countdownFarAway() {
        assertEquals(ProgressText.Countdown("35 days to go", null, "35", "days to go"), ProgressText.countdown(35))
        assertEquals("7", ProgressText.countdown(7).number)
        assertEquals("days to go", ProgressText.countdown(7).unit)
        assertEquals("7 days to go", ProgressText.countdown(7).headline)
    }

    @Test fun countdownEventWeek() {
        assertEquals(ProgressText.Countdown("Event week!", "1 day to go"), ProgressText.countdown(1))
        assertEquals(ProgressText.Countdown("Event week!", "6 days to go"), ProgressText.countdown(6))
        assertEquals(ProgressText.Countdown("Event week!", "It starts today"), ProgressText.countdown(0))
    }

    @Test fun countdownPassed() {
        assertEquals("Event passed", ProgressText.countdown(-1).headline)
        assertNull(ProgressText.countdown(-1).detail)
        assertNull(ProgressText.countdown(-1).number)
        assertNull(ProgressText.countdown(0).number)
    }

    @Test fun eventDateFormats() {
        val day = LocalDate.of(2027, 1, 30).toEpochDay()
        assertEquals("Sat 30 Jan 2027", ProgressText.eventDate(day, Locale.UK))
    }

    @Test fun importOkMessage() {
        assertEquals("Imported 12 exercises, 20 sessions", ProgressText.importMessage(ImportResult.Ok(12, 20)))
        assertEquals("Imported 1 exercise, 1 session", ProgressText.importMessage(ImportResult.Ok(1, 1)))
    }

    @Test fun importErrorsShowFirstFew() {
        val msg = ProgressText.importMessage(ImportResult.Invalid(listOf("a", "b", "c", "d", "e")))
        assertEquals("Import failed: a; b; c (+2 more)", msg)
        assertEquals("Import failed: the file is not a valid programme",
            ProgressText.importMessage(ImportResult.Invalid(emptyList())))
    }

    @Test fun startButtonCopy() {
        assertEquals("Start: Legs & core", ProgressText.startButton("Legs & core"))
        assertEquals("~25 min", ProgressText.startDetail(25))
    }

    @Test fun readCappedAcceptsUpToLimitAndStripsBom() {
        val bytes = "\uFEFF{\"a\":1}".toByteArray()
        assertEquals("{\"a\":1}", ProgressText.readCapped(ByteArrayInputStream(bytes), limit = bytes.size))
    }

    @Test(expected = ProgressText.TooLargeException::class)
    fun readCappedRefusesOverLimit() {
        ProgressText.readCapped(ByteArrayInputStream(ByteArray(1_000_001)))
    }

    @Test fun readCappedAcceptsExactlyOneMegabyte() {
        assertEquals(1_000_000, ProgressText.readCapped(ByteArrayInputStream(ByteArray(1_000_000) { 'x'.code.toByte() })).length)
    }

    @Test fun declaredSizeOverOneMegabyteIsRefused() {
        ProgressText.checkDeclaredSize(null)
        ProgressText.checkDeclaredSize(1_000_000)
        try {
            ProgressText.checkDeclaredSize(1_000_001)
            org.junit.Assert.fail("expected TooLargeException")
        } catch (e: ProgressText.TooLargeException) {
            assertEquals("File is larger than 1 MB", e.message)
        }
    }

    @Test fun readerStopsAfterLimitPlusOneChars() {
        var served = 0L
        val endless = object : java.io.Reader() {
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                java.util.Arrays.fill(cbuf, off, off + len, 'x'); served += len; return len
            }
            override fun close() = Unit
        }
        try {
            ProgressText.readCapped(endless)
            org.junit.Assert.fail("expected TooLargeException")
        } catch (_: ProgressText.TooLargeException) {
        }
        assertEquals(1_000_001L, served)
    }
}
