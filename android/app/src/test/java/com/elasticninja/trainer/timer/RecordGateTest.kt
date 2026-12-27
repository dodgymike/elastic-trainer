package com.elasticninja.trainer.timer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordGateTest {
    @Test fun aRecordedRunReportsAndFilesItsEditsUnderItsProgramme() {
        assertTrue(RecordGate.reportsRuns(true))
        assertEquals("p1", RecordGate.rest(true, RestEdit("ex", 45, persist = true), "p1")?.programmeId)
        assertEquals(PaceEdit("ex", 2.5, "p1"), RecordGate.pace(true, PaceEdit("ex", 2.5), "p1"))
        assertNull(RecordGate.rest(true, null, "p1"))
    }

    @Test fun aPreviewRunKeepsNothing() {
        assertFalse(RecordGate.reportsRuns(false))
        assertNull(RecordGate.rest(false, RestEdit("ex", 45, persist = true), "p1"))
        assertNull(RecordGate.pace(false, PaceEdit("ex", 2.5), "p1"))
    }
}
