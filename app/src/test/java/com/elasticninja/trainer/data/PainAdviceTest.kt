package com.elasticninja.trainer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logic only, against invented copy; the real wording is checked by PainCopyWordingTest. */
class PainAdviceTest {
    private val copy = PainCopy(
        areas = listOf(
            PainCopy.Area("area1", "Area A", "Area A, 0–10", "Ease text A."),
            PainCopy.Area("area2", "Area B", "Area B, 0–10", "Ease text B."),
        ),
        stop = "Stop text.",
        headingTemplate = "{label} scored {score}.",
        panelTitle = "Panel", notLogged = "None",
        rules = listOf(PainCopy.Rule("Rule", "Rule text.")),
        urgent = PainCopy.Rule("Urgent", "Urgent text."),
        notTreatment = "Note.",
    )

    private fun a(today: Int?, prev: Int? = null) = PainAdvice.advise(copy, today, prev, null, null)
    private fun b(today: Int?, prev: Int? = null) = PainAdvice.advise(copy, null, null, today, prev)

    @Test fun area1ThreeGivesNothing() = assertEquals(emptyList<PainAdviceLine>(), a(3))

    @Test fun area1FourAndFiveEaseOff() {
        for (s in listOf(4, 5)) assertEquals(listOf(PainAdviceLine("area1", s, false, "Area A scored $s.", "Ease text A.")), a(s))
    }

    @Test fun area1SixStops() =
        assertEquals(listOf(PainAdviceLine("area1", 6, true, "Area A scored 6.", "Stop text.")), a(6))

    @Test fun area2ThreeGivesNothing() = assertEquals(emptyList<PainAdviceLine>(), b(3))

    @Test fun area2FourAndFiveEaseOff() {
        for (s in listOf(4, 5)) assertEquals(listOf(PainAdviceLine("area2", s, false, "Area B scored $s.", "Ease text B.")), b(s))
    }

    @Test fun area2SixStops() =
        assertEquals(listOf(PainAdviceLine("area2", 6, true, "Area B scored 6.", "Stop text.")), b(6))

    @Test fun previousDaySixWithTodayTwoStillStops() {
        assertEquals(listOf(PainAdviceLine("area1", 6, true, "Area A scored 6.", "Stop text.")), a(2, 6))
        assertEquals(listOf(PainAdviceLine("area2", 6, true, "Area B scored 6.", "Stop text.")), b(2, 6))
    }

    @Test fun nothingLoggedGivesNothing() = assertTrue(PainAdvice.advise(copy, null, null, null, null).isEmpty())

    @Test fun area1IsListedBeforeArea2() =
        assertEquals(listOf("area1", "area2"), PainAdvice.advise(copy, 4, null, 7, null).map { it.areaId })

    @Test fun parseReadsTheExtractorSchema() {
        val json = """{"areas":[{"id":"area1","label":"L1","logLabel":"L1, 0–10","ease":"E1"},
            {"id":"area2","label":"L2","logLabel":"L2, 0–10","ease":"E2"}],"stop":"S’","headingTemplate":"{label} at {score}.",
            "panelTitle":"P","notLogged":"N","rules":[{"heading":"H","text":"T"}],"urgent":{"heading":"U","text":"UT"},"notTreatment":"NT"}"""
        val parsed = PainCopy.parse(json)!!
        assertEquals("S\u2019", parsed.stop)
        assertEquals("L2 at 4.", parsed.heading(parsed.areas[1], 4))
    }

    @Test fun parseRejectsOversizedMalformedOrWrongShapedCopy() {
        assertNull(PainCopy.parse("{\"stop\":\"" + "x".repeat(PainCopy.MAX_BYTES) + "\"}"))
        assertNull(PainCopy.parse("not json"))
        assertNull(PainCopy.parse("{}"))
        val oneArea = AppJson.encodeToString(PainCopy.serializer(), copy.copy(areas = copy.areas.take(1)))
        assertNull(PainCopy.parse(oneArea))
        assertEquals(copy, PainCopy.parse(AppJson.encodeToString(PainCopy.serializer(), copy)))
    }

    @Test fun parseRejectsDeeplyNestedCopyUnderTheSizeCap() {
        val deep = "[".repeat(32_000) + "]".repeat(32_000)
        assertTrue(deep.length <= PainCopy.MAX_BYTES)
        assertNull(PainCopy.parse(deep))
        assertNull(PainCopy.parse("{\"areas\":" + "[".repeat(10) + "]".repeat(10) + "}"))
    }

    @Test fun headingFillsBothTokensInOnePass() {
        val tricky = copy.copy(headingTemplate = "{label} at {score}.")
        assertEquals("{score} at 4.", tricky.heading(PainCopy.Area("area1", "{score}", "x", "y"), 4))
        assertEquals("Area B at 6.", tricky.heading(copy.areas[1], 6))
    }
}
