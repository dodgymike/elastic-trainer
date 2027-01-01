package com.elasticninja.trainer.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The repository offers each durably saved result to the upload queue (D34), and only those. */
class ResultSavedHookTest {
    private val dir = Files.createTempDirectory("hook").toFile()

    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun calledAfterASaveAndNeverForAFailedOne() = runTest {
        val seen = mutableListOf<String>()
        var failWrites = false
        val ops = object : FileOps by RealFileOps {
            override fun writeSynced(file: File, text: String) {
                if (failWrites) throw java.io.IOException("disk full")
                RealFileOps.writeSynced(file, text)
            }
        }
        val repo = FileTrainerRepository(dir, { TestFixtures.seedText }, { 5000 }, ops, onResultSaved = { seen += it.id })
        repo.load()
        assertTrue(repo.recordResult(TestFixtures.result("r1")))
        assertEquals(listOf("r1"), seen)
        failWrites = true
        assertFalse(repo.recordResult(TestFixtures.result("r2")))
        assertEquals(listOf("r1"), seen)
    }

    @Test fun aFailingHookDoesNotFailTheSave() = runTest {
        val repo = FileTrainerRepository(dir, { TestFixtures.seedText }, { 5000 }, onResultSaved = { error("queue broken") })
        repo.load()
        assertTrue(repo.recordResult(TestFixtures.result("r1")))
        assertEquals(listOf("r1"), repo.data.value!!.user.results.map { it.id })
    }
}
