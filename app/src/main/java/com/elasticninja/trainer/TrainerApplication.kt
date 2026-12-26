package com.elasticninja.trainer

import android.app.Application
import android.content.Context
import com.elasticninja.trainer.data.FileTrainerRepository
import com.elasticninja.trainer.data.ProgrammeCatalog
import com.elasticninja.trainer.data.ProgrammeStore
import com.elasticninja.trainer.data.TimerResults
import com.elasticninja.trainer.data.TrainerRepository
import com.elasticninja.trainer.data.handover.AssetProgrammeSource
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.timer.TimerHub
import java.io.File
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class TrainerApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}

/** Manual DI: one repository for the whole app, loaded once. */
class AppContainer(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadStarted = AtomicBoolean(false)
    private val _loadError = MutableStateFlow<String?>(null)

    /** Set if [ensureLoaded] failed; the UI shows it instead of spinning forever. */
    val loadError: StateFlow<String?> = _loadError

    val todayEpochDay: () -> Long = { LocalDate.now().toEpochDay() }

    val repository: TrainerRepository = FileTrainerRepository(
        dir = app.filesDir,
        seedJson = { app.assets.open(FileTrainerRepository.SEED_ASSET).bufferedReader().use { it.readText() } },
        todayEpochDay = todayEpochDay,
    )

    /** Selection and per-programme v2 progress (D14). */
    val programmeStore = ProgrammeStore(File(app.filesDir, PROGRAMMES_DIR))

    /** The 28-day designer programme, or null in a build without the handover (then only the 5-week plan exists). */
    private val designer: LoadedProgramme? by lazy { AssetProgrammeSource { app.assets.open(it) }.load() }

    /** Waits for the repository, since the 5-week entry is its bundle. Call off the main thread. */
    suspend fun catalog(): ProgrammeCatalog =
        ProgrammeCatalog.build(designer, repository.data.filterNotNull().first().bundle)

    suspend fun selectedProgrammeId(): String = catalog().selected(programmeStore.selectedId()).id

    private val timerResults = TimerResults(repository, ::selectedProgrammeId)
    private val collecting = AtomicBoolean(false)

    fun ensureLoaded() {
        if (collecting.compareAndSet(false, true)) {
            timerResults.collect(scope, TimerHub.pendingResults, TimerHub::acknowledge, TimerHub.pendingRestOverrides, TimerHub::acknowledgeRest)
        }
        if (!loadStarted.compareAndSet(false, true)) return
        scope.launch {
            try {
                repository.load()
            } catch (t: Throwable) {
                _loadError.value = t.message ?: t.javaClass.simpleName
                loadStarted.set(false)
            }
        }
    }

    private companion object { const val PROGRAMMES_DIR = "programmes" }
}
