package com.elasticninja.trainer.ui.home

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import com.elasticninja.trainer.account.AccountController
import com.elasticninja.trainer.account.AccountSession
import com.elasticninja.trainer.account.AuthApi
import com.elasticninja.trainer.account.HttpTransport
import com.elasticninja.trainer.account.NoAccountEvents
import com.elasticninja.trainer.account.StoredAccount
import com.elasticninja.trainer.account.TokenStore
import androidx.lifecycle.viewmodel.viewModelFactory
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.ImportResult
import com.elasticninja.trainer.data.ProgrammeProgress
import com.elasticninja.trainer.data.WriteError
import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.debug.DiagramFixtures
import com.elasticninja.trainer.domain.progress.CustomAchievement
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.safety.SafetyCopy
import com.elasticninja.trainer.domain.safety.SafetyPanel
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.ResultTest
import com.elasticninja.trainer.model.v2.Week
import com.elasticninja.trainer.ui.theme.TrainerTheme
import com.elasticninja.trainer.upload.UploadStatus
import com.elasticninja.trainer.upload.UploadSwitch
import java.time.LocalDate
import androidx.compose.runtime.LaunchedEffect
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.timer.TimerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/**
 * Debug builds only: the home screen on an INVENTED demo plan held in memory, for committed screenshots
 * (D9: no real programme text in git). `adb shell am start -n com.elasticninja.trainer/.ui.home.HomePreviewActivity
 * [--es tab progress|exercises|went|settings] [--ez done true] [--ei timer N] [--ez dayrun true] [--ez notice true] [--ei longname 1|2] [--ei page N] [--es account signedin|signedout|slow] [--ez uploads true] [--ei waiting N] [--ei held N] [--ei storagefull N] [--ez withafterrun true] [--ez reask true] [--ez withdaysdone true] [--ez daysdoneask true] [--ez cleargivenup true]`; `uploads`, `waiting`, `held` and `storagefull` set the in-memory upload switch; `withafterrun` forces UploadFeatures.SEND_ACTIVITY on for this preview only (the switch text naming after-run sessions) and `reask` shows the one-time after-run notice; `withdaysdone` forces UploadFeatures.SEND_DAYS_DONE on for this preview only (the switch text naming days done) and `daysdoneask` shows the one-time days-done notice; `cleargivenup` shows the given-up days-done clear line; `page` opens that Exercises page (0 first, 6 the summary); `tab` opens that tab first; `dayrun` starts "Run whole day" on today; `longname` gives the first exercise a long (1) or a longer, wrapping (2) invented name; `notice` offers the lock-screen notice again (in memory); `done` shows weeks 1 and 2 done, with today on week 2's rest day; `timer` starts the
 * timer for today's item N (0 timed, 1 reps, 3 sets, 5 a count-up test). Its runs and pace/rest edits are never stored.
 * `--ez afterrun true` puts three invented sessions in How it went's after-run list.
 * `--ez chooser true [--ez postrun false]` opens on the start chooser first (ET-69); `postrun false` hides the two post-run
 * choices (tapping them does nothing here; PostRunPreviewActivity shows the routine); with `timer` it shows the timer card.
 */
class HomePreviewActivity : ComponentActivity() {
    /** An after-run log in cacheDir: empty, or with three invented sessions over the last few days. */
    private fun demoAfterRunLog(fill: Boolean): com.elasticninja.trainer.data.routine.RoutineLog {
        val root = java.io.File(cacheDir, "home-preview-after-run")
        val log = com.elasticninja.trainer.data.routine.RoutineLog(java.io.File(root, "programmes"), root = root)
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            log.clear()
            if (fill) {
                val day = 86_400_000L
                val now = System.currentTimeMillis()
                listOf(Triple("full", true, 19), Triple("short", true, 6), Triple("full", false, 8)).forEachIndexed { i, (key, done, mins) ->
                    val at = now - (i * 2 + 1) * day / 2
                    log.record(com.elasticninja.trainer.model.SessionResult("demo-$i", "post-run-v1", key, at - mins * 60_000L, at, mins * 60, done, emptyList()))
                }
            }
        }
        return log
    }

    private val vm: HomeViewModel by viewModels {
        viewModelFactory { initializer { HomeViewModel(DemoSource(intent.getBooleanExtra("done", false), SafetyPanel.fallback(resources), intent.getBooleanExtra("notice", false), intent.getIntExtra("longname", 0))) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val timerItem = intent.getIntExtra("timer", -1)
        val dayRun = intent.getBooleanExtra("dayrun", false)
        val tab = HomeTab.from(intent.getStringExtra("tab"))
        val page = intent.getIntExtra("page", -1)
        val demoAccount = intent.getStringExtra("account")?.let { demoAccountController(it != "signedout", slow = it == "slow") }
        val chooserFirst = intent.getBooleanExtra("chooser", false)
        val postRun = intent.getBooleanExtra("postrun", StartFeatures.POST_RUN)
        // How it went's after-run list reads an invented log in cacheDir, never the app's; `--ez afterrun true` fills it.
        val afterRunLog = demoAfterRunLog(intent.getBooleanExtra("afterrun", false))
        val demoUploads = demoAccount?.let { DemoUploadSwitch(intent.getBooleanExtra("uploads", false), intent.getIntExtra("waiting", 0), intent.getIntExtra("held", 0), intent.getIntExtra("storagefull", 0),
            afterRun = intent.getBooleanExtra("withafterrun", false) || intent.getBooleanExtra("reask", false), reask = intent.getBooleanExtra("reask", false),
            daysDone = intent.getBooleanExtra("withdaysdone", false) || intent.getBooleanExtra("daysdoneask", false), daysDoneAsk = intent.getBooleanExtra("daysdoneask", false), clearGivenUp = intent.getBooleanExtra("cleargivenup", false)) }
        setContent {
            TrainerTheme {
                CompositionLocalProvider(LocalAccountController provides demoAccount, LocalUploadSwitch provides demoUploads,
                    com.elasticninja.trainer.ui.postrun.LocalRoutineLog provides afterRunLog) {
                    demoUploads?.let { AfterRunUploadNotice(it); DaysDoneUploadNotice(it) }
                    // "" the chooser, "today" or "progress" the home it opened; saved so rotation keeps it.
                    var picked by rememberSaveable { mutableStateOf(if (chooserFirst) "" else "home") }
                    when (picked) {
                        "" -> {
                            val ready = (vm.state.collectAsState().value as? HomeState.Ready)?.ui
                            val timer by TimerHub.state.collectAsState()
                            StartChooser(onToday = { picked = "today" }, onPostRun = {}, onProgress = { picked = "progress" },
                                today = ready?.let { StartGate.today(it.programme, it.state, it.today) },
                                timerRunning = timer != null, onBackToTimer = { picked = "progress" }, showPostRun = postRun,
                                postRunMinutes = { s -> com.elasticninja.trainer.ui.postrun.postRunAboutMinutes(
                                    (application as com.elasticninja.trainer.TrainerApplication).container.postRun, s.key) })
                        }
                        else -> HomeScreen(vm, onSelectionChanged = {}, initialTab = tab, initialPage = page, openToday = picked == "today",
                            onChooseActivity = if (chooserFirst) { { picked = "" } } else null)
                    }
                }
            }
            if (timerItem >= 0 && savedInstanceState == null) LaunchedEffect(Unit) {
                vm.state.first { it is HomeState.Ready }
                vm.startTimer(timerItem) { r -> TimerService.start(this@HomePreviewActivity, r.title, r.core(), r.programmeId, r.tag, r.record) }
            }
            if (dayRun && savedInstanceState == null) LaunchedEffect(Unit) {
                vm.state.first { it is HomeState.Ready }
                vm.startDayRun { r -> TimerService.start(this@HomePreviewActivity, r.title, r.core(), r.programmeId, r.tag, r.record) }
            }
        }
    }
}

/**
 * `--es account signedin|signedout|slow`: the Settings Account section over an invented account held in memory. Nothing
 * reaches a network (every call fails as offline) and nothing is stored.
 */
private fun ComponentActivity.demoAccountController(signedIn: Boolean, slow: Boolean): AccountController {
    val store = object : TokenStore {
        var saved: StoredAccount? = if (signedIn) StoredAccount("demo-user", "demo-refresh-token") else null
        override fun load() = saved
        override fun save(account: StoredAccount) { saved = account }
        override fun clear() { saved = null }
    }
    // `slow` (signed in) waits a minute before failing, to show a button mid-action.
    val offline = HttpTransport { if (slow) kotlinx.coroutines.delay(60_000); throw java.io.IOException("demo: no network") }
    val session = AccountSession(AuthApi(offline, System::currentTimeMillis), store, NoAccountEvents, System::currentTimeMillis)
    return AccountController(session, lifecycleScope)
}

/** The upload switch over memory only: nothing is queued, stored or sent. */
private class DemoUploadSwitch(on: Boolean, waiting: Int, held: Int, storageFull: Int, afterRun: Boolean, reask: Boolean,
    daysDone: Boolean = false, daysDoneAsk: Boolean = false, clearGivenUp: Boolean = false) : UploadSwitch {
    override val status = MutableStateFlow(UploadStatus(on || reask || daysDoneAsk, waiting.coerceAtLeast(0), held.coerceAtLeast(0), storageFull.coerceAtLeast(0),
        askAfterRun = reask, includesAfterRun = afterRun, askDaysDone = daysDoneAsk, includesDaysDone = daysDone, daysDoneClearGivenUp = clearGivenUp))
    override fun setUploads(on: Boolean) { status.value = status.value.copy(enabled = on, askAfterRun = false, askDaysDone = false) }
    override fun refresh() = Unit
    override fun answerAfterRun(keep: Boolean) { status.value = status.value.copy(enabled = keep, askAfterRun = false, askDaysDone = status.value.askDaysDone && keep) }
    override fun answerDaysDone(keep: Boolean) { status.value = status.value.copy(enabled = status.value.enabled && keep, askDaysDone = false) }
}

/** Today is day 3 of week 1 with days 1 and 2 done; with [weeksDone], today is day 14 and days 1 to 14 are done. */
private class DemoSource(weeksDone: Boolean, private val panel: SafetyPanel, private var offerNotice: Boolean = false, longName: Int = 0) : HomeSource {
    private val names = listOf("Easy start", "Build up", "Steady", "Last week")
    private val exercises = listOf(
        Exercise("march", "warm", when (longName) { 1 -> "Slow sideways stepping with overhead"; 2 -> "Slow sideways stepping with overhead reaches and a long pause between each careful repeat"; else -> "March in place" }, "Demo how-to.", cue = "Demo tip: easy pace."),
        Exercise("wallpush", "strength", "Wall push", "Demo how-to: hands on the wall, push away slowly.", gymName = "Chest press",
            cue = "Demo tip: slow on the way back.", easier = "Stand closer to the wall.", logsWeight = true),
        Exercise("stepup", "strength", "Step-ups", "Demo how-to.", gymName = "Box step-ups", easier = "Use a lower step."),
        Exercise("hold", "core", "Front hold", "Demo how-to.", cue = "Demo tip: keep breathing."),
        Exercise("reach", "cool", "Easy reach", "Demo how-to."),
        Exercise("balance", "test", "Balance check", "Demo how-to."),
    ).associate { it.key to it.copy(diagramKey = it.key) }
    private val programme = Programme(
        id = "demo-plan", title = "Demo plan",
        weeks = (0 until 4).map { w ->
            Week(names[w], text = "Demo text for week ${w + 1}.", days = (0 until 7).map { d ->
                val rest = d == 6
                Day(w * 7 + d, if (rest) "Rest" else "Demo day ${d + 1}", if (rest) 0 else 20 + w, rest,
                    if (rest) listOf(Item("reach", "5 min"))
                    else listOf(Item("march", "4 min"), Item("wallpush", "3 × 10"), Item("stepup", "3 × 30 sec each"), Item("hold", "4 × 30 sec"), Item("reach", "3 min"),
                        Item("balance", "Up to 2 min", resultKey = "demo")))
            })
        },
        exercises = exercises,
        tests = listOf(ResultTest("t1", "Sample hold", "Area one", "sec"), ResultTest("t2", "Sample reach", "Area two", "cm")),
        testColumns = mapOf(0 to 0, 1 to 1, 3 to 2),
        ownAchievements = listOf("Invented goal one", "Invented goal two"),
    )
    private var stored = ProgrammeProgress(
        if (weeksDone) ProgressState(programme.id, done = (0..13).toSet()).withStart(LocalDate.now().minusDays(13))
        else ProgressState(programme.id, done = setOf(0, 1), ticks = mapOf(2 to setOf(0)),
            weights = mapOf(0 to mapOf("home:wallpush" to "10 reps"), 1 to mapOf("home:wallpush" to "12 reps")),
            tests = mapOf("t1" to listOf("30", "", ""), "t2" to listOf("12", "", "")), own = setOf(0),
            custom = listOf(CustomAchievement("Invented custom goal"))).withStart(LocalDate.now().minusDays(2)),
    )

    // Invented debug poses, reused across the demo moves: two-frame reps and loops, a one-frame hold (D26).
    private val poses = DiagramFixtures.all.map { it.second }.let { f ->
        HandoverPoses(diagrams = mapOf("march" to f[3], "wallpush" to f[0], "stepup" to DiagramFixtures.stepUpFrames, "hold" to f[1], "reach" to f[0]))
    }

    override suspend fun selectedDesigner() = LoadedProgramme(programme, poses)
    override suspend fun load(programme: Programme): LoadResult = LoadResult.Ok(stored)
    override suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean { stored = progress; return true }
    override suspend fun safetyCopy() = SafetyCopy(null, panel)
    override suspend fun clearAll(): Boolean { stored = ProgrammeProgress(ProgressState(programme.id)); return true }
    override val writeError = MutableStateFlow<WriteError?>(null)
    override val recordsTimerRuns: Boolean get() = false
    override suspend fun timerNoticeAsked(): Boolean = !offerNotice
    override suspend fun markTimerNoticeAsked(): Boolean { offerNotice = false; return true }

    // ET-44 settings: a second, caution-flagged demo plan so the caution dialog and banner can be shown.
    override val settings = MutableStateFlow(UserSettings())
    private var selection = programme.id
    override suspend fun setName(name: String): Boolean { settings.value = settings.value.copy(name = name); return true }
    override suspend fun setKeepScreenOn(on: Boolean): Boolean { settings.value = settings.value.copy(keepScreenOn = on); return true }
    override suspend fun programmes() = listOf(
        ProgrammeChoice(programme.id, R.string.programme_title_designer, "Demo plan", false, null, selection == programme.id),
        ProgrammeChoice("demo-jumps", R.string.programme_title_five_week, "Demo jumping plan", true, R.string.programme_caution_jumping, selection == "demo-jumps"),
    )
    override suspend fun selectProgramme(id: String, cautionConfirmed: Boolean): Boolean { selection = id; return true }
    override suspend fun importBundle(json: String) = ImportResult.Invalid(listOf("not available in the preview"))
}
