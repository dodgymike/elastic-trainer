package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.PainAdviceLine
import org.junit.Assert.assertEquals
import org.junit.Test

/** Invented fixtures only. */
class PainAdviceBannerTest {
    private val caution = PainAdviceLine("area1", 4, false, "Area A at 4.", "Ease A")
    private val stop = PainAdviceLine("area2", 7, true, "Area B at 7.", "Stop text")

    @Test fun emptyStaysEmpty() = assertEquals(emptyList<PainAdviceLine>(), bannerLines(emptyList(), false, "G"))

    @Test fun stopLinesComeFirst() = assertEquals(listOf(stop, caution), bannerLines(listOf(caution, stop), false, "G"))

    @Test fun fallbackAddsGenericStop() {
        val shown = bannerLines(emptyList(), true, "G")
        assertEquals(listOf("G"), shown.map { it.text })
        assertEquals(true, shown.single().stop)
    }

    @Test fun fallbackIsNotDuplicated() = assertEquals(listOf(stop), bannerLines(listOf(stop), true, "G"))
}
