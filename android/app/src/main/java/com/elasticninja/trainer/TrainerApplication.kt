package com.elasticninja.trainer

import android.app.Application
import android.content.Context
import android.util.Log
import com.elasticninja.trainer.account.AccountController
import com.elasticninja.trainer.account.AccountEvents
import com.elasticninja.trainer.account.AccountSession
import com.elasticninja.trainer.account.AccountState
import com.elasticninja.trainer.account.FilePendingLogoutStore
import com.elasticninja.trainer.account.LogoutRetry
import com.elasticninja.trainer.account.WorkLogoutScheduler
import com.elasticninja.trainer.account.AuthApi
import com.elasticninja.trainer.account.BackendConfig
import com.elasticninja.trainer.account.FileTokenStore
import com.elasticninja.trainer.account.KeystoreCipher
import com.elasticninja.trainer.account.NoAccountEvents
import com.elasticninja.trainer.account.NoPendingLogouts
import com.elasticninja.trainer.account.UrlConnectionTransport
import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.CatalogSource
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
import com.elasticninja.trainer.data.routine.LoadedRoutine
import com.elasticninja.trainer.data.routine.RoutineLoader
import com.elasticninja.trainer.data.routine.RoutineLog
import com.elasticninja.trainer.data.routine.SeenFlag
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.upload.OutboxStore
import com.elasticninja.trainer.upload.UploadSettingsStore
import com.elasticninja.trainer.upload.BuiltInIds
import com.elasticninja.trainer.upload.DaysDoneRunner
import com.elasticninja.trainer.upload.DaysDoneStore
import com.elasticninja.trainer.upload.DaysDoneSync
import com.elasticninja.trainer.upload.HttpProgressSender
import com.elasticninja.trainer.upload.UploadFeatures
import com.elasticninja.trainer.upload.ProgrammeOrigin
import com.elasticninja.trainer.upload.UploadIdStore
import com.elasticninja.trainer.upload.HttpUploadSender
import com.elasticninja.trainer.upload.ResultsReply
import com.elasticninja.trainer.upload.SessionUploadTokens
import com.elasticninja.trainer.upload.StoreOutboxSaver
import com.elasticninja.trainer.upload.UploadCoordinator
import com.elasticninja.trainer.upload.UploadResultSource
import com.elasticninja.trainer.upload.UploadRunner
import com.elasticninja.trainer.upload.WorkUploadScheduler
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class TrainerApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}

/** Manual DI: one repository for the whole app, loaded once. */
class AppContainer(context: Context) {
    private companion object {
        const val RESULTS_WAIT_MS = 30_000L
    }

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

    /**
     * Every import is recorded in [uploadIds] before it commits, so its ids never upload raw (D28). Each saved result
     * is offered to the upload queue, which takes it only while signed in with uploads on (D34).
     */
    val repository: TrainerRepository = FileTrainerRepository(
        dir = app.filesDir,
        seedJson = ::seedText,
        todayEpochDay = todayEpochDay,
        recordImport = uploadIds::markImported,
        onResultSaved = { r -> uploads?.onResultSaved(r.id) },
    )

    /** Selection and per-programme v2 progress (D14); a change to days done is offered to the upload queue (D46). */
    val programmeStore = ProgrammeStore(
        File(app.filesDir, StorageLayout.PROGRAMMES_DIR), root = app.filesDir,
        onDoneChanged = { id, done -> if (UploadFeatures.SEND_DAYS_DONE) uploads?.onDaysDoneChanged(id, done) },
    )

    /** Post-run sessions, logged apart from programme progress (D40); a final one may upload (D44, [postRunFinal]). */
    val routineLog = RoutineLog(File(app.filesDir, StorageLayout.PROGRAMMES_DIR), root = app.filesDir)

    /** Set once the post-run safety text has been shown, so later visits open with it folded (D40). Local only. */
    val postRunSafetySeen = SeenFlag(File(app.filesDir, SeenFlag.POST_RUN_SAFETY_FILE))

    /**
     * A post-run session record [resultId] is final (left, finished or ended early): offered to the upload queue,
     * which takes it once, only with UploadFeatures.SEND_ACTIVITY on and after-run uploads agreed (D44).
     */
    fun postRunFinal(resultId: String) {
        uploads?.let { u -> scope.launch { u.onPostRunFinal(resultId) } }
    }

    /** A post-run record's first save: if it could not upload right now, it never will (D44). */
    fun postRunStarted(resultId: String) {
        uploads?.let { u -> scope.launch { u.onPostRunStarted(resultId) } }
    }

    /** The built-in post-run routine (D38), or null if its asset is missing or invalid. */
    val postRun: LoadedRoutine? by lazy { RoutineLoader.fromAssets { app.assets.open(it) } }

    /** Results waiting to upload, under noBackupFilesDir: they hold account ids (D29). */
    val outbox = OutboxStore(OutboxStore.location(app.noBackupFilesDir, app.filesDir))

    /** The "Upload my results" choice and the account it was given for, also under noBackupFilesDir (D29). */
    val uploadSettings = UploadSettingsStore(UploadSettingsStore.location(app.noBackupFilesDir, app.filesDir))

    /** Days done last sent and waiting, per account and programme, also under noBackupFilesDir (D46). */
    val daysDoneStore = DaysDoneStore(DaysDoneStore.location(app.noBackupFilesDir, app.filesDir))

    /**
     * Upload bodies for [results] with imported plans' ids swapped (D28). Built in: results of the 28-day and 5-week
     * plans whose ids are all those plans' own codes, unless an imported plan has used the programme id (recorded, or
     * the current v1 bundle when it came from an import).
     */
    suspend fun prepareUpload(results: List<SessionResult>, nowMs: Long): ResultExport.UploadPlan {
        val (known, current) = builtIns()
        return uploadIds.prepare(results, { ProgrammeOrigin.of(known, it, current) }, nowMs)
    }

    /** The days-done `{programmeId}` (D46), through the same swap as results; [save] false never makes a new swap. */
    private suspend fun progressPathId(programmeId: String, save: Boolean): String? {
        val (known, current) = builtIns()
        return uploadIds.progressProgrammeId(programmeId, { ProgrammeOrigin.of(known, it, current) }, save)
    }

    /** Built-in programmes' ids, and the current v1 bundle's id when it came from an import. */
    private suspend fun builtIns(): Pair<Map<String, Set<String>>, Set<String>> {
        val data = repository.data.filterNotNull().first()
        val current = setOfNotNull(data.bundle.programme.id.takeIf { data.user.importId.isNotEmpty() })
        val known = withContext(Dispatchers.IO) {
            val seed = AppJson.decodeFromString(ProgrammeBundle.serializer(), seedText())
            val v1 = mapOf(seed.programme.id to BuiltInIds.v1(seed))
            val routine = postRun?.routine?.let { mapOf(it.id to BuiltInIds.routine(it)) }.orEmpty()
            (designer?.programme?.let { mapOf(it.id to BuiltInIds.designer(it)) + v1 } ?: v1) + routine
        }
        return known to current
    }

    /** The day-based programmes, whose days done may upload (D46). */
    private suspend fun dayProgrammes() = catalog().entries.mapNotNull { (it.source as? CatalogSource.Designer)?.loaded?.programme }

    /**
     * The days-done notice was agreed (ET-80 calls this after UploadSettingsStore.acceptDaysDone): the days already
     * done are sent once, stamped at the agreement (D46).
     */
    fun daysDoneAgreed() {
        if (UploadFeatures.SEND_DAYS_DONE) uploads?.daysDoneAgreed()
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
     * and saved result (post-run sessions too) plus old copies (quarantined, temp, a leftover import journal), resets the start date to
     * today, keeps the event date and the pace/rest overrides. Timer runs that finished before the clear are
     * acknowledged unsaved. The upload outbox and upload id table are emptied too; a logout waiting to be retried is kept (D34). Nothing unless
     * [confirm].
     */
    suspend fun clearAllProgress(confirm: Boolean): Boolean {
        if (!confirm) return false
        val cleared = timerResults.clearing(System.currentTimeMillis()) {
            // Before the upload id table is wiped, so an imported plan's clear goes under the id it was sent with (D46).
            if (UploadFeatures.SEND_DAYS_DONE) uploads?.clearingDaysDone(dayProgrammes().map { it.id })
            val programmes = clearAllProgress(programmeStore, repository, confirm = true, outbox = outbox, uploadIds = uploadIds)
            // Post-run sessions go too (D40), even if a part above failed.
            routineLog.clear() && programmes
        }
        uploads?.clearedAll()
        return cleared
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

    /** Told about sign-in, sign-out and account deletion: the upload queue reacts (D34). */
    private val accountEvents: AccountEvents get() = uploads ?: NoAccountEvents

    private val transport: UrlConnectionTransport by lazy {
        UrlConnectionTransport(backendConfig.baseUrl, UrlConnectionTransport.userAgent(versionName()))
    }

    /** Retries a logout the server could not confirm; the old token is sealed in noBackupFilesDir (D34). */
    val logoutRetry: LogoutRetry? by lazy {
        if (!backendConfig.enabled) null else LogoutRetry(
            store = FilePendingLogoutStore(app.noBackupFilesDir, KeystoreCipher(FilePendingLogoutStore.KEY_ALIAS)),
            api = AuthApi(transport, System::currentTimeMillis),
            scheduler = WorkLogoutScheduler(app),
            nowMs = System::currentTimeMillis,
            log = { Log.w("Account", it) },
        )
    }

    /**
     * The upload queue, switch and job (D34), or null when the backend is not configured: then nothing is queued and
     * no job runs. Replies are read up to about 1 MB; more counts as no reply.
     */
    val uploads: UploadCoordinator? by lazy {
        if (!backendConfig.enabled) return@lazy null
        val uploadTransport = UrlConnectionTransport(backendConfig.baseUrl, UrlConnectionTransport.userAgent(versionName()), ResultsReply.MAX_BODY_CHARS)
        val tokens = SessionUploadTokens { account }
        val runner = UploadRunner(
            nowMs = System::currentTimeMillis,
            random = Random.Default,
            results = UploadResultSource { ids ->
                val data = withTimeoutOrNull(RESULTS_WAIT_MS) { repository.data.filterNotNull().first() } ?: throw IOException("results not loaded")
                val wanted = ids.toSet()
                // Post-run sessions are kept in their own log (D40, D44); only final ones are ever queued.
                data.user.results.filter { it.id in wanted } + routineLog.load().filter { it.id in wanted }
            },
            preparer = ::prepareUpload,
            sender = HttpUploadSender(uploadTransport, System::currentTimeMillis),
            tokens = tokens,
            saver = StoreOutboxSaver(outbox),
        )
        val daysDone = if (!UploadFeatures.SEND_DAYS_DONE) null else DaysDoneSync(
            store = daysDoneStore,
            runner = DaysDoneRunner(
                System::currentTimeMillis, Random.Default, daysDoneStore, HttpProgressSender(uploadTransport, System::currentTimeMillis),
                tokens, pathId = { progressPathId(it, save = true) }, log = { Log.w("Upload", it) },
            ),
            doneDays = { dayProgrammes().associate { it.id to programmeStore.load(it).state.done } },
            existingPathId = { progressPathId(it, save = false) },
        )
        UploadCoordinator(
            outbox, uploadSettings, ::signedInUser, runner, WorkUploadScheduler(app), scope, System::currentTimeMillis,
            endSession = { u -> account?.accountGone(u) },
            log = { Log.w("Upload", it) },
            daysDone = daysDone,
        )
    }

    /** The signed-in account id, reading the saved session first if it has not been read yet. */
    private suspend fun signedInUser(): String? {
        val a = account ?: return null
        if (a.state.value is AccountState.Loading) a.load()
        return (a.state.value as? AccountState.SignedIn)?.userId
    }

    /** The Google sign-in session, or null when the backend is not configured. Tokens live in noBackupFilesDir. */
    val account: AccountSession? by lazy {
        if (!backendConfig.enabled) null else AccountSession(
            api = AuthApi(transport, System::currentTimeMillis),
            store = FileTokenStore(app.noBackupFilesDir, KeystoreCipher()),
            events = accountEvents,
            nowMs = System::currentTimeMillis,
            log = { Log.w("Account", it) },
            pendingLogouts = logoutRetry ?: NoPendingLogouts,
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
        uploads?.let { u ->
            scope.launch {
                u.start()
                // After-run sessions left open when the app closed become final after a while (D44).
                u.finaliseStalePostRuns(routineLog.load())
            }
        }
        logoutRetry?.let { r -> scope.launch { r.resume() } }
        // With days done off (or no backend) nothing of theirs stays on the phone from a build that had them on (D46).
        if (!UploadFeatures.SEND_DAYS_DONE || !backendConfig.enabled) scope.launch {
            if (!daysDoneStore.deleteAll()) Log.w("Upload", "upload: could not delete days done")
        }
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
