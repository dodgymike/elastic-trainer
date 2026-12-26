package com.elasticninja.trainer.domain.safety

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.PainCopy
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class SafetyDomainTest {
    private val copy = PainCopy(
        areas = listOf(
            PainCopy.Area("area1", "Area A", "Area A log", "Ease A"),
            PainCopy.Area("area2", "Area B", "Area B log", "Ease B"),
        ),
        stop = "Stop text", headingTemplate = "{label} is {score}", panelTitle = "Panel title",
        notLogged = "Nothing logged",
        rules = listOf(PainCopy.Rule("Rule one", "Body one"), PainCopy.Rule("Rule two", "Body two")),
        urgent = PainCopy.Rule("Urgent head", "Urgent body"), notTreatment = "Not treatment",
    )
    private val fallback = SafetyPanel("FB", listOf(SafetyRule("fh", "fb")), SafetyRule("fu", "fub"), "fn", "fnl", isFallback = true)
    private fun json(c: PainCopy = copy) = AppJson.encodeToString(PainCopy.serializer(), c)

    @Test fun panelMapsFromCopy() {
        val p = SafetyPanel.from(copy)
        assertEquals("Panel title", p.title)
        assertEquals(listOf(SafetyRule("Rule one", "Body one"), SafetyRule("Rule two", "Body two")), p.rules)
        assertEquals(SafetyRule("Urgent head", "Urgent body"), p.urgent)
        assertEquals("Not treatment", p.notTreatment)
        assertEquals("Nothing logged", p.notLogged)
        assertFalse(p.isFallback)
    }

    @Test fun sourceLoadsValidCopy() {
        val r = SafetyCopySource({ json() }, fallback).load()
        assertEquals(copy, r.copy)
        assertFalse(r.panel.isFallback)
    }

    @Test fun sourceFallsBackWhenMissingOversizeOrMalformed() {
        val bad = listOf<() -> String?>(
            { null }, { throw IOException("missing") }, { "x".repeat(PainCopy.MAX_BYTES + 1) }, { "not json" }, { "{}" },
        )
        for (reader in bad) {
            val r = SafetyCopySource(reader, fallback).load()
            assertNull(r.copy)
            assertSame(fallback, r.panel)
        }
    }

    @Test fun adviceNotLoggedWhenNoScores() =
        assertEquals(DayAdvice.NotLogged, DayAdvice.of(copy, null, null, null, null))

    @Test fun adviceForLoggedScoresSubstitutesHeading() {
        val a = DayAdvice.of(copy, 7, null, 2, null) as DayAdvice.Lines
        assertEquals(1, a.lines.size)
        assertEquals("Area A is 7", a.lines[0].heading)
        assertEquals("Stop text", a.lines[0].text)
    }

    @Test fun adviceHandlesMissingPreviousDay() {
        assertEquals(DayAdvice.Lines(emptyList()), DayAdvice.of(copy, 1, null, 2, null))
        val a = DayAdvice.of(copy, null, null, 4, null) as DayAdvice.Lines
        assertEquals(listOf("area2"), a.lines.map { it.areaId })
        assertEquals("Ease B", a.lines[0].text)
    }

    @Test fun previousDayAloneCountsAsLogged() {
        val a = DayAdvice.of(copy, null, 8, null, null) as DayAdvice.Lines
        assertEquals(listOf("area1"), a.lines.map { it.areaId })
    }

    @Test fun generatedAssetLoadsNonFallback() {
        val dir = System.getProperty("handover.assets")
        val f = dir?.let { File(it, SafetyCopySource.ASSET_PATH) }
        assumeTrue(f != null && f.isFile)
        val r = SafetyCopySource({ f!!.readText() }, fallback).load()
        assertNotNull(r.copy)
        assertFalse(r.panel.isFallback)
        assertTrue(r.panel.rules.isNotEmpty())
        assertEquals(2, r.copy!!.areas.size)
    }
}
