package com.elasticninja.trainer.data

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** Pins the backup include/exclude sets (D11) so a later edit cannot silently widen or narrow them. */
class BackupRulesTest {
    private fun rules(parent: Element, tag: String) =
        (0 until parent.getElementsByTagName(tag).length)
            .map { parent.getElementsByTagName(tag).item(it) as Element }
            .map { it.getAttribute("domain") + ":" + it.getAttribute("path") }.toSet()

    private fun root(name: String): Element = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/res/xml/$name")).documentElement

    private val includes = setOf("file:${StorageLayout.USER_FILE}", "file:${StorageLayout.BUNDLE_FILE}", "file:${StorageLayout.PROGRAMMES_DIR}")
    private val excludes = setOf("file:${StorageLayout.IMPORT_JOURNAL}", "file:${StorageLayout.TMP_DIR}",
        "file:${StorageLayout.QUARANTINE_DIR}", "database:.", "sharedpref:.", "external:.")

    @Test fun legacyRulesPinned() {
        val r = root("backup_rules.xml")
        assertEquals(includes, rules(r, "include"))
        assertEquals(excludes, rules(r, "exclude"))
    }

    @Test fun cloudBackupPinnedAndNeedsEncryption() {
        val c = root("data_extraction_rules.xml").getElementsByTagName("cloud-backup").item(0) as Element
        assertEquals("true", c.getAttribute("disableIfNoEncryptionCapabilities"))
        assertEquals(includes, rules(c, "include"))
        assertEquals(excludes, rules(c, "exclude"))
    }

    @Test fun deviceTransferPinned() {
        val d = root("data_extraction_rules.xml").getElementsByTagName("device-transfer").item(0) as Element
        assertEquals(includes, rules(d, "include"))
        assertEquals(excludes, rules(d, "exclude"))
    }

    @Test fun manifestAllowsBackupWithBothRuleFiles() {
        val m = File("src/main/AndroidManifest.xml").readText()
        assertTrue(m.contains("""android:allowBackup="true""""))
        assertTrue(m.contains("@xml/data_extraction_rules") && m.contains("@xml/backup_rules"))
    }
}
