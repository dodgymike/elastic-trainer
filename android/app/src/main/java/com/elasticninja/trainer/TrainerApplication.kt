package com.elasticninja.trainer

import android.app.Application
import android.content.Context
import android.util.Log
import com.elasticninja.trainer.account.AccountController
import com.elasticninja.trainer.account.AccountEvents
import com.elasticninja.trainer.account.AccountSession
import com.elasticninja.trainer.account.AuthApi
import com.elasticninja.trainer.account.BackendConfig
import com.elasticninja.trainer.account.FileTokenStore
import com.elasticninja.trainer.account.KeystoreCipher
import com.elasticninja.trainer.account.NoAccountEvents
import com.elasticninja.trainer.account.UrlConnectionTransport
import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.FileTrainerRepository
import com.elasticninja.trainer.data.ProgrammeCatalog
import com.elasticninja.trainer.data.ProgrammeStore
import com.elasticninja.trainer.data.ResultExport
import com.elasticninja.trainer.data.StorageLayout
import com.elasticninja.trainer.data.TimerResults
import com.elasticninja.trainer.data.TrainerRepository
import com.elasticninja.trainer.data.clearAllProgress
import com.elasticninja.trainer.data.handover.AssetProgrammeSource
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.upload.OutboxStore
import com.elasticninja.trainer.upload.UploadSettingsStore
import com.elasticninja.trainer.upload.BuiltInIds
import com.elasticninja.trainer.upload.ProgrammeOrigin
import com.elasticninja.trainer.upload.UploadIdStore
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
import kotlinx.coroutines.withContext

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

    /** Random ids for imported plans' ids before upload (D28); phone-only, so outside backed-up storage. */
    val uploadIds = UploadIdStore(UploadIdStore.location(app.noBackupFilesDir, app.filesDir))

    private fun seedText(): String = app.assets.open(FileTrainerRepository.SEED_ASSET).bufferedReader().use { it.readText() }

    /** Every import is recorded in [uploadIds] before it commits, so its ids never upload raw (D28). */
    val repository: TrainerRepository = FileTrainerRepository(
        dir = app.filesDir,
        seedJson = ::seedText,
        todayEpochDay = todayEpochDay,
        recordImport = uploadIds::markImported,
    )

    /** Selection and per-programme v2 progress (D14). */
    val programmeStore = ProgrammeStore(File(app.filesDir, StorageLayout.PROGRAMMES_DIR), root = app.filesDir)

    /** Results waiting to upload, under noBackupFilesDir: they hold account ids (D29). */
    val outbox = OutboxStore(OutboxStore.location(app.noBackupFilesDir, app.filesDir))

    /** The "Upload my results" choice and the account it was given for, also under noBackupFilesDir (D29). */
    val uploadSettings = UploadSettingsStore(UploadSettingsStore.location(app.noBackupFilesDir, app.filesDir))

    /**
     * Upload bodies for [results] with imported plans' ids swapped (D28). Built in: results of the 28-day and 5-week
     * plans whose ids are all those plans' own codes, unless an imported plan has used the programme id (recorded, or
     * the current v1 bundle when it came from an import).
     */
    suspend fun prepareUpload(results: List<SessionResult>, nowMs: Long): ResultExport.UploadPlan {
        val data = repository.data.filterNotNull().first()
        val current = setOfNotNull(data.bundle.programme.id.takeIf { data.user.importId.isNotEmpty() })
        val known = withContext(Dispatchers.IO) {
            val seed = AppJson.decodeFromString(ProgrammeBundle.serializer(), seedText())
            val v1 = mapOf(seed.programme.id to BuiltInIds.v1(seed))
            designer?.programme?.let { mapOf(it.id to BuiltInIds.designer(it)) + v1 } ?: v1
        }
        return uploadIds.prepare(results, { ProgrammeOrigin.of(known, it, current) }, nowMs)
    }

    /** The 28-day designer programme, or null in a build without the handover (then only the 5-week plan exists). */
    private val designer: LoadedProgramme? by lazy { AssetProgrammeSource { app.assets.open(it) }.load() }

    /** Waits for the repository, since the 5-week entry is its bundle. Reads the asset on the IO dispatcher. */
    suspend fun catalog(): ProgrammeCatalog = withContext(Dispatchers.IO) {
        ProgrammeCatalog.build(designer, repository.data.filterNotNull().first().bundle)
    }

    /** The saved choice; with none, an existing v1 user (any results on the v1 plan) stays on it (D14). */
    suspend fun selectedProgrammeId(): String {
        val data = repository.data.filterNotNull().first()
        val hasV1Results = data.user.results.any { it.programmeId == data.bundle.programme.id }
        return programmeStore.selectedEntry(catalog(), hasV1Results).id
    }

    /**
     * "Clear all" like the page's "clear everything" (D11, D14 amended by ET-52): removes every tick, score, note
     * and saved result plus old copies (quarantined, temp, a leftover import journal), resets the start date to
     * today, keeps the event date and the pace/rest overrides. Timer runs that finished before the clear are
     * acknowledged unsaved. The upload outbox and upload id table are emptied too. Nothing unless [confirm].
     */
    suspend fun clearAllProgress(confirm: Boolean): Boolean {
        if (!confirm) return false
        return timerResults.clearing(System.currentTimeMillis()) { clearAllProgress(programmeStore, repository, confirm = true, outbox = outbox, uploadIds = uploadIds) }
    }

    private val timerResults = TimerResults(
        repository,
        { Log.w("TimerResults", it) },
        knownProgramme = { catalog().entry(it) != null },
        selectedProgrammeId = ::selectedProgrammeId,
    )
    private val collecting = AtomicBoolean(false)

    /** Backend settings from the build (D30); without both values there is no account section. */
    val backendConfig: BackendConfig = BackendConfig.from(BuildConfig.BACKEND_URL, BuildConfig.GOOGLE_WEB_CLIENT_ID, BuildConfig.DEBUG)

    /** Told about sign-in, sign-out and account deletion; the results outbox replaces the no-op. */
    val accountEvents: AccountEvents = NoAccountEvents

    /** The Google sign-in session, or null when the backend is not configured. Tokens live in noBackupFilesDir. */
    val account: AccountSession? by lazy {
        if (!backendConfig.enabled) null else AccountSession(
            api = AuthApi(UrlConnectionTransport(backendConfig.baseUrl, UrlConnectionTransport.userAgent(versionName())), System::currentTimeMillis),
            store = FileTokenStore(app.noBackupFilesDir, KeystoreCipher()),
            events = accountEvents,
            nowMs = System::currentTimeMillis,
            log = { Log.w("Account", it) },
        )
    }

    /** Settings account actions, on the application scope so rotation or leaving Settings never cancels one. */
    val accountController: AccountController? by lazy { account?.let { AccountController(it, scope) { m -> Log.w("Account", m) } } }

    @Suppress("DEPRECATION") // getPackageInfo(String, PackageInfoFlags) needs API 33
    private fun versionName(): String? = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()

    fun ensureLoaded() {
        if (collecting.compareAndSet(false, true)) {
            timerResults.collect(scope, TimerHub.pendingResults, TimerHub::acknowledge, TimerHub.pendingRestOverrides, TimerHub::acknowledgeRest,
                TimerHub.pendingPaceOverrides, TimerHub::acknowledgePace)
        }
        if (!loadStarted.compareAndSet(false, true)) return
        account?.let { a -> scope.launch { a.load() } }
        scope.launch {
            try {
                repository.load()
            } catch (t: Throwable) {
                Log.w("TrainerData", "load failed: ${t.javaClass.simpleName}")
                _loadError.value = "Close the app and open it again."
                loadStarted.set(false)
            }
        }
    }
}
