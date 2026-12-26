package com.elasticninja.trainer

import android.app.Application
import android.content.Context
import com.elasticninja.trainer.data.FileTrainerRepository
import com.elasticninja.trainer.data.TrainerRepository
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

    fun ensureLoaded() {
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
}
