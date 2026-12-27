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
    private val G = "Generic stop"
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
            { null }, { throw IOException("missing") }, { "x".repeat(PainCopy.MAX_BYTES + 1) }, { "not json" }, { "{}" }, { throw RuntimeException("boom") },
            { json(copy.copy(areas = copy.areas + copy.areas[0])) },
        )
        for (reader in bad) {
            val r = SafetyCopySource(reader, fallback).load()
            assertNull(r.copy)
            assertSame(fallback, r.panel)
        }
    }

    @Test fun adviceNotLoggedWhenNoScores() =
        assertEquals(DayAdvice.NotLogged, DayAdvice.of(copy, G, null, null, null, null))

    @Test fun adviceForLoggedScoresSubstitutesHeading() {
        val a = DayAdvice.of(copy, G, 7, null, 2, null) as DayAdvice.Lines
        assertEquals(1, a.lines.size)
        assertEquals("Area A is 7", a.lines[0].heading)
        assertEquals("Stop text", a.lines[0].text)
    }

    @Test fun adviceHandlesMissingPreviousDay() {
        assertEquals(DayAdvice.Lines(emptyList()), DayAdvice.of(copy, G, 1, null, 2, null))
        val a = DayAdvice.of(copy, G, null, null, 4, null) as DayAdvice.Lines
        assertEquals(listOf("area2"), a.lines.map { it.areaId })
        assertEquals("Ease B", a.lines[0].text)
    }

    @Test fun previousDayAloneCountsAsLogged() {
        val a = DayAdvice.of(copy, G, null, 8, null, null) as DayAdvice.Lines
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

    @Test fun fallbackPanelIsFlaggedAndUsesResolver() {
        val p = SafetyPanel.fallback { "s$it" }
        assertTrue(p.isFallback)
        assertTrue(p.rules.isNotEmpty())
    }

    private fun lines(a: DayAdvice) = (a as DayAdvice.Lines).lines

    @Test fun boundariesThreeFourFiveSix() {
        assertTrue(lines(DayAdvice.of(copy, G, 3, null, 3, null)).isEmpty())
        assertFalse(lines(DayAdvice.of(copy, G, 4, null, null, null))[0].stop)
        assertFalse(lines(DayAdvice.of(copy, G, 5, null, null, null))[0].stop)
        assertTrue(lines(DayAdvice.of(copy, G, 6, null, null, null))[0].stop)
    }

    @Test fun allZeroScoresGiveEmptyLinesNotNotLogged() =
        assertEquals(DayAdvice.Lines(emptyList()), DayAdvice.of(copy, G, 0, 0, 0, 0))

    @Test fun noCopyGivesGenericStopOnlyAboveFive() {
        assertEquals(DayAdvice.Lines(emptyList()), DayAdvice.of(null, G, 5, null, 2, null))
        val l = lines(DayAdvice.of(null, G, 2, null, 6, null))
        assertEquals(1, l.size)
        assertTrue(l[0].stop)
        assertEquals(G, l[0].text)
    }

    @Test fun wrongAreaCountDoesNotThrow() {
        val three = copy.copy(areas = copy.areas + copy.areas[0])
        assertEquals(DayAdvice.Lines(emptyList()), DayAdvice.of(three, G, 4, null, null, null))
        assertEquals(G, lines(DayAdvice.of(three, G, 7, null, null, null))[0].text)
        assertTrue(com.elasticninja.trainer.data.PainAdvice.advise(three, 9, null, 9, null).isEmpty())
    }
}
