package com.elasticninja.trainer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Checks the extracted pain copy against the designer page word for word. Both files are
 * local-only (D9): it skips without the page, and fails if the page is there but the JSON
 * isn't, unless the page doesn't match design/handover.sha256. No real wording lives here.
 */
class PainCopyWordingTest {
    private lateinit var copy: PainCopy
    private lateinit var page: String

    private fun firstExisting(vararg paths: String) = paths.map(::File).firstOrNull { it.isFile }

    @Before fun load() {
        // Gradle passes these once handover assets are wired in; the relative paths are the fallback.
        val json = System.getProperty("handover.assets")?.let { File(it, "copy/pain-copy.json") }?.takeIf { it.isFile }
            ?: firstExisting("build/generated/handover/assets/copy/pain-copy.json", "app/build/generated/handover/assets/copy/pain-copy.json")
        val html = System.getProperty("handover.page")?.let(::File)?.takeIf { it.isFile }
            ?: firstExisting("../../design/handover/index.html", "../design/handover/index.html")
        assumeTrue("designer page not present", html != null)
        if (json == null) {
            // A changed, unapproved page produces no JSON by design, so that case skips.
            val pin = firstExisting("../../design/handover.sha256", "../design/handover.sha256")
            if (pin != null) assumeTrue("designer page does not match design/handover.sha256", sha256(html!!) == pinnedHash(pin))
        }
        assertTrue("run scripts/generate-handover-assets.sh", json != null)
        copy = assertNotNull(PainCopy.parse(json!!.readText(Charsets.UTF_8)))
        page = html!!.readText(Charsets.UTF_8)
    }

    private fun sha256(f: File): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    /** First token of the pin file, so both a bare hash and "hash  filename" work. */
    private fun pinnedHash(f: File): String = f.readText().trim().split(Regex("\\s+")).first().lowercase()

    private fun <T> assertNotNull(v: T?): T { assertTrue("pain-copy.json did not parse", v != null); return v!! }

    private fun assertInPage(text: String) = assertTrue("not in page: $text", page.contains(text))

    @Test fun stopTextIsFromThePage() {
        assertTrue(copy.stop.isNotBlank())
        assertInPage("const stop='${copy.stop}';")
    }

    @Test fun bothEaseTextsAreFromThePage() {
        assertEquals(listOf("area1", "area2"), copy.areas.map { it.id })
        for (area in copy.areas) {
            assertTrue(area.ease.isNotBlank())
            assertInPage("<strong>${area.label} at \${")
            assertInPage(".</strong> ${area.ease}`")
        }
    }

    @Test fun headingRendersAsThePageDoes() {
        val area = copy.areas.first()
        val line = PainAdvice.advise(copy, 4, null, null, null).single()
        assertEquals(copy.heading(area, 4), line.heading)
        assertTrue(line.heading.startsWith(area.label) && line.heading.endsWith(" 4."))
        // The page builds the same heading inside <strong>…</strong> with the score interpolated.
        assertInPage("<strong>${copy.headingTemplate.replace("{label}", area.label).substringBefore("{score}")}")
    }

    @Test fun safetyPanelIsFromThePage() {
        assertInPage("<summary>${copy.panelTitle}</summary>")
        for (r in copy.rules) assertInPage("<h3>${r.heading}</h3><p>${r.text}</p>")
        assertInPage("<strong>${copy.urgent.heading}</strong> ${copy.urgent.text}</p>")
        assertInPage("<p>${copy.notTreatment}</p>")
        for (area in copy.areas) assertInPage("<label>${area.logLabel}<select")
        assertInPage("<option value=\"\">${copy.notLogged}</option>")
    }
}
