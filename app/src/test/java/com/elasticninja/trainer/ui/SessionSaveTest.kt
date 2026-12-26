package com.elasticninja.trainer.ui

import com.elasticninja.trainer.audio.Voice
import com.elasticninja.trainer.data.ImportResult
import com.elasticninja.trainer.data.TestFixtures
import com.elasticninja.trainer.data.TrainerRepository
import com.elasticninja.trainer.data.WriteError
import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.model.UserState
import com.elasticninja.trainer.ui.session.SessionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionSaveTest {

    private class FakeRepo(var ok: Boolean) : TrainerRepository {
        override val data = MutableStateFlow<AppData?>(AppData(TestFixtures.bundle(), UserState("p", 0, 30)))
        override val writeError = MutableStateFlow<WriteError?>(null)
        val attempts = mutableListOf<SessionResult>()
        override suspend fun load() = Unit
        override suspend fun importBundle(json: String) = ImportResult.Ok(0, 0)
        override suspend fun setEventDate(epochDay: Long) = Unit
        val overrideSaves = mutableListOf<Triple<String, String, TimingOverride>>()
        override suspend fun saveOverride(programmeId: String, exerciseId: String, override: TimingOverride): Boolean {
            overrideSaves += Triple(programmeId, exerciseId, override)
            return true
        }
        override suspend fun recordResult(result: SessionResult): Boolean { attempts += result; return ok }
    }

    private class FakeVoice : Voice {
        override var muted = false
        val lines = mutableListOf<String>()
        override fun speak(text: String, flush: Boolean) { lines += text }
        override fun shutdown() = Unit
    }

    // Unconfined: launches run eagerly and the tick loop parks on a delay that virtual time never passes.
    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private fun skippedToEnd(repo: FakeRepo, voice: Voice): SessionViewModel {
        val vm = SessionViewModel("s1", repo, voice, clock = { 0L })
        repeat(20) { if (vm.isRunning) vm.skip() }
        assertFalse(vm.isRunning)
        return vm
    }

    /** Jumps the clock past the whole session, so every set completes in full. */
    private fun completedToEnd(repo: FakeRepo): SessionViewModel {
        var now = 0L
        val vm = SessionViewModel("s1", repo, FakeVoice(), clock = { now })
        now = 10_000_000L
        vm.skip()
        assertFalse(vm.isRunning)
        return vm
    }

    @Test fun failedWriteKeepsDoneRetrying() = runBlocking {
        val repo = FakeRepo(ok = false)
        val vm = completedToEnd(repo)
        assertFalse(vm.finish())
        assertFalse(vm.finish())
        repo.ok = true
        assertTrue(vm.finish())
        val tries = repo.attempts.size
        assertTrue(vm.finish()) // already saved: no duplicate write
        assertEquals(tries, repo.attempts.size)
    }

    @Test fun skippedSessionSpeaksHonestFinish() {
        val voice = FakeVoice()
        skippedToEnd(FakeRepo(ok = true), voice)
        assertEquals("No sets logged. Try again when you're ready.", voice.lines.last())
    }

    @Test fun skippedSessionIsNotSaved() = runBlocking {
        val repo = FakeRepo(ok = true)
        val vm = skippedToEnd(repo, FakeVoice())
        assertTrue(vm.finish())
        assertTrue(repo.attempts.isEmpty())
    }

    @Test fun timingChangesAreSavedPerProgrammeAndStartFromTheKeyedValue() {
        val repo = FakeRepo(ok = true)
        repo.data.value = repo.data.value!!.let { it.copy(user = it.user.copy(overrides = mapOf("p:a" to TimingOverride(4.0, 50)))) }
        val vm = SessionViewModel("s1", repo, FakeVoice(), clock = { 0L })
        assertEquals(50, vm.ui.value!!.restSeconds)
        vm.changeRestSeconds(+1)
        val (programme, exercise, saved) = repo.overrideSaves.last()
        assertEquals("p" to "a", programme to exercise)
        assertEquals(4.0, saved.repSeconds!!, 0.0) // the keyed pace carries over
        assertEquals(vm.ui.value!!.restSeconds, saved.restSeconds)
    }
}
