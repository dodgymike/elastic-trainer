package com.elasticninja.trainer.data

import com.elasticninja.trainer.upload.DaysDoneStore
import com.elasticninja.trainer.upload.OutboxStore
import com.elasticninja.trainer.upload.UploadIdStore
import com.elasticninja.trainer.upload.UploadSettingsStore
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

    private fun children(e: Element) = (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<Element>()

    /** Any <exclude> outside an <include> set fails lintVitalRelease and does nothing, so there must be none. */
    @Test fun legacyRulesPinned() {
        val r = root("backup_rules.xml")
        assertEquals(includes, rules(r, "include"))
        assertEquals(emptySet<String>(), rules(r, "exclude"))
        children(r).forEach { assertEquals("clientSideEncryption", it.getAttribute("requireFlags")) }
        assertEquals(3, children(r).size)
    }

    @Test fun extractionRulesHaveExactlyOneSectionOfEach() {
        val r = root("data_extraction_rules.xml")
        assertEquals(listOf("cloud-backup", "device-transfer"), children(r).map { it.tagName })
    }

    @Test fun cloudBackupPinnedAndNeedsEncryption() {
        val c = children(root("data_extraction_rules.xml")).single { it.tagName == "cloud-backup" }
        assertEquals("true", c.getAttribute("disableIfNoEncryptionCapabilities"))
        assertEquals(includes, rules(c, "include"))
        assertEquals(emptySet<String>(), rules(c, "exclude"))
        assertEquals(3, children(c).size)
    }

    @Test fun deviceTransferPinned() {
        val d = children(root("data_extraction_rules.xml")).single { it.tagName == "device-transfer" }
        assertEquals(includes, rules(d, "include"))
        assertEquals(emptySet<String>(), rules(d, "exclude"))
        assertEquals(3, children(d).size)
    }

    /**
     * The sign-in tokens (D30) live in noBackupFilesDir, outside the "file" domain; no rule may use a domain that
     * reaches it ("root" covers the whole data dir) or name the token file.
     */
    @Test fun noRuleCoversTheAccountTokens() {
        listOf("backup_rules.xml", "data_extraction_rules.xml").forEach { name ->
            val r = root(name)
            val all = listOf("include", "exclude").flatMap { tag ->
                (0 until r.getElementsByTagName(tag).length).map { r.getElementsByTagName(tag).item(it) as Element }
            }
            all.forEach {
                assertEquals("$name: ${it.getAttribute("path")}", "file", it.getAttribute("domain"))
                val path = it.getAttribute("path")
                assertFalse(path.contains("no_backup") || path.contains(com.elasticninja.trainer.account.FileTokenStore.FILE) || path.startsWith(".."))
            }
        }
    }

    /** The outbox and upload consent live in noBackupFilesDir and must never be named by a rule (D29). */
    @Test fun noRuleNamesTheOutboxOrUploadConsent() {
        val r = root("data_extraction_rules.xml")
        val all = rules(root("backup_rules.xml"), "include") + rules(root("backup_rules.xml"), "exclude") +
            rules(r, "include") + rules(r, "exclude")
        val banned = listOf(OutboxStore.DIR, OutboxStore.FILE, UploadSettingsStore.DIR, UploadSettingsStore.FILE, UploadIdStore.FILE, DaysDoneStore.FILE, "no_backup")
        all.forEach { rule ->
            val path = rule.substringAfter(':').trimStart('/', '.')
            banned.forEach { assertFalse("$rule names $it", path.startsWith(it) || path.contains("/$it")) }
            assertEquals("only filesDir is backed up", "file", rule.substringBefore(':'))
        }
    }

    /** D28: the upload id table is phone-only, under noBackupFilesDir/upload/. */
    @Test fun uploadIdTableIsUnderNoBackup() {
        val app = File("src/main/java/com/elasticninja/trainer/TrainerApplication.kt").readText()
        assertTrue(app.contains("UploadIdStore(UploadIdStore.location(app.noBackupFilesDir, app.filesDir))"))
    }

    /** D46: the days-done sync store holds account ids and is phone-only, under noBackupFilesDir/upload/. */
    @Test fun daysDoneStoreIsUnderNoBackup() {
        val app = File("src/main/java/com/elasticninja/trainer/TrainerApplication.kt").readText()
        assertTrue(app.contains("DaysDoneStore(DaysDoneStore.location(app.noBackupFilesDir, app.filesDir))"))
        val root = java.nio.file.Files.createTempDirectory("backup").toFile()
        try {
            val files = File(root, "files")
            assertEquals(File(root, "no_backup/${UploadSettingsStore.DIR}").canonicalFile, DaysDoneStore.location(File(root, "no_backup"), files))
            assertThrows(IllegalArgumentException::class.java) { DaysDoneStore.location(File(files, "nb"), files) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun manifestAllowsBackupWithBothRuleFiles() {
        val app = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml")).getElementsByTagName("application").item(0) as Element
        val ns = "http://schemas.android.com/apk/res/android"
        assertEquals("true", app.getAttributeNS(ns, "allowBackup").ifEmpty { app.getAttribute("android:allowBackup") })
        assertEquals("@xml/data_extraction_rules", app.getAttribute("android:dataExtractionRules"))
        assertEquals("@xml/backup_rules", app.getAttribute("android:fullBackupContent"))
    }
}
