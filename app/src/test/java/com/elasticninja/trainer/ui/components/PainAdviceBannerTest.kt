package com.elasticninja.trainer.ui.components

import androidx.compose.ui.unit.dp
import com.elasticninja.trainer.data.PainAdviceLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented fixtures only. */
class PainAdviceBannerTest {
    private val caution = PainAdviceLine("area1", 4, false, "Area A at 4.", "Ease A")
    private val stop = PainAdviceLine("area2", 7, true, "Area B at 7.", "Stop text")

    @Test fun emptyStaysEmpty() = assertEquals(emptyList<PainAdviceLine>(), bannerLines(emptyList()))

    @Test fun stopLinesComeFirst() = assertEquals(listOf(stop, caution), bannerLines(listOf(caution, stop)))

    @Test fun announcesOnlyWhenStopSetGrows() {
        assertTrue(stopAdded(emptySet(), setOf("area1")))
        assertTrue(stopAdded(setOf("area1"), setOf("area1", "area2")))
        assertFalse(stopAdded(setOf("area1"), setOf("area1")))
        assertFalse(stopAdded(setOf("area1", "area2"), setOf("area2")))
        assertFalse(stopAdded(setOf("area1"), emptySet()))
    }

    @Test fun gridColumnsFitWidth() {
        assertEquals(6, gridColumns(347.dp))  // phone card at 1.0x
        assertEquals(1, gridColumns(40.dp))
        assertEquals(2, gridColumns(102.dp))  // 48 + 6 + 48 exactly
        assertEquals(1, gridColumns(101.dp))
    }
}
