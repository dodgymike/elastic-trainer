package com.elasticninja.trainer.account

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class TokenStoreTest {
    private val dir: File = Files.createTempDirectory("tokens").toFile()
    private val store = FileTokenStore(dir, FakeCipher())
    private val file = File(dir, FileTokenStore.FILE)

    @After fun cleanup() { dir.deleteRecursively() }

    @Test fun emptyIsSignedOut() = assertNull(store.load())

    @Test fun roundTripIsSealedOnDisk() {
        store.save(StoredAccount("u1", "refresh-secret-1"))
        assertEquals(StoredAccount("u1", "refresh-secret-1"), store.load())
        val raw = file.readText() + String(java.util.Base64.getDecoder().decode(file.readText().trim()))
        assertFalse(raw.contains("refresh-secret-1"))
        assertFalse(raw.contains("u1\""))
        assertEquals(listOf(FileTokenStore.FILE), dir.list()!!.toList()) // no temp file left behind
    }

    @Test fun saveReplacesTheOldToken() {
        store.save(StoredAccount("u1", "r1"))
        store.save(StoredAccount("u1", "r2"))
        assertEquals(StoredAccount("u1", "r2"), FileTokenStore(dir, FakeCipher()).load())
    }

    @Test fun unreadableFileIsSignedOutAndRemoved() {
        file.writeText("not base64 !!")
        assertNull(store.load())
        assertFalse(file.exists())
        // Sealed with another key (as after a restore to a new phone): also signed out.
        file.writeText(java.util.Base64.getEncoder().encodeToString("{\"userId\":\"u1\",\"refreshToken\":\"r1\"}".toByteArray()))
        assertNull(store.load())
        assertFalse(file.exists())
    }

    @Test fun invalidContentIsSignedOut() {
        FileTokenStore(dir, FakeCipher()).save(StoredAccount("bad id!", "r1"))
        assertNull(store.load())
        assertFalse(file.exists())
    }

    @Test fun clearDeletes() {
        store.save(StoredAccount("u1", "r1"))
        store.clear()
        assertFalse(file.exists())
        store.clear() // nothing to delete is fine
        assertNull(store.load())
    }
}
