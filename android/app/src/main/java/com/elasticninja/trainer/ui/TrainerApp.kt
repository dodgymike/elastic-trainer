package com.elasticninja.trainer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import android.content.Context
import androidx.lifecycle.createSavedStateHandle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavType
import com.elasticninja.trainer.ui.home.AfterRunUploadNotice
import com.elasticninja.trainer.ui.home.DaysDoneUploadNotice
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.elasticninja.trainer.AppContainer
import com.elasticninja.trainer.audio.Speaker
import com.elasticninja.trainer.ui.home.ContainerHomeSource
import com.elasticninja.trainer.ui.home.HomeScreen
import com.elasticninja.trainer.ui.home.HomeViewModel
import com.elasticninja.trainer.ui.home.ProgrammeChoice
import com.elasticninja.trainer.ui.home.ProgrammeSwitch
import com.elasticninja.trainer.ui.home.PostRunSession
import com.elasticninja.trainer.ui.postrun.PostRunScreen
import com.elasticninja.trainer.ui.postrun.postRunAboutMinutes
import com.elasticninja.trainer.ui.home.HomeTab
import com.elasticninja.trainer.ui.home.StartChooser
import com.elasticninja.trainer.ui.home.StartGate
import com.elasticninja.trainer.ui.home.TodaySummary
import com.elasticninja.trainer.ui.home.LoadResult
import com.elasticninja.trainer.data.ProgressSummary
import java.time.LocalDate
import java.time.ZoneId
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.ui.progress.ProgressScreen
import com.elasticninja.trainer.ui.progress.ProgressViewModel
import com.elasticninja.trainer.ui.session.SessionScreen
import com.elasticninja.trainer.ui.session.SessionViewModel
import com.elasticninja.trainer.ui.theme.TrainerColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object Routes {
    const val CHOOSER = "start"
    /** `open=today`: open today's exercises, as Progress' button does (ET-69); `open=settings`: the chooser's gear. */
    const val HOME = "home?open={open}"
    fun home(openToday: Boolean = false) = if (openToday) "home?open=today" else "home"
    const val HOME_SETTINGS = "home?open=settings"
    const val PROGRESS = "progress"
    const val SESSION = "session/{sessionId}"
    /** The post-run routine (ET-70): `full` or `short`. */
    const val POST_RUN = "postrun/{session}"
    fun postRun(session: PostRunSession) = "postrun/${session.key}"
    fun session(id: String) = "session/${android.net.Uri.encode(id)}"
}

@Composable
fun TrainerApp(container: AppContainer) {
    val data by container.repository.data.collectAsStateWithLifecycle()
    val loadError by container.loadError.collectAsStateWithLifecycle()
    // D39: decided once per fresh open and saved, so rotation and a return from the background keep the screen.
    val showChooser = rememberSaveable { StartGate.showChooser(timerActive = TimerHub.state.value != null) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when {
            data == null && loadError != null -> CenteredMessage("Couldn't load your programme.\n$loadError")
            data == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    CircularProgressIndicator(color = TrainerColors.Accent)
                    Text("Loading your programme…", style = MaterialTheme.typography.titleLarge)
                }
            }
            else -> {
                // A fresh open starts on the chooser (D39); then home for the v2 programme, the v1 screens for the 5-week plan.
                val context = LocalContext.current
                val start by produceState<String?>(null, container) { value = startRoute(container, context) }
                when (val s = start) {
                    null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = TrainerColors.Accent) }
                    else -> AppNavHost(container, if (showChooser) Routes.CHOOSER else s)
                }
                // Over any screen, once, for accounts that switched uploads on before after-run uploads (D42, D44),
                // then days done (D46); the second waits for the first.
                container.uploads?.let { AfterRunUploadNotice(it); DaysDoneUploadNotice(it) }
            }
        }
    }
}

@Composable
private fun AppNavHost(container: AppContainer, startDestination: String) {
    val nav = rememberNavController()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // The selection changed (or turned out not to be the designer programme): start again on the right screen.
    val onSelectionChanged: () -> Unit = {
        scope.launch {
            val route = startRoute(container, context)
            // Home and settings may both report one change; the home reloads itself, so only a new route navigates.
            if (nav.currentDestination?.route != route) {
                // The chooser stays underneath when it is there, so back still returns to it (D39).
                val chooser = runCatching { nav.getBackStackEntry(Routes.CHOOSER) }.isSuccess
                nav.navigate(if (route == Routes.HOME) Routes.home() else route) {
                    if (chooser) popUpTo(Routes.CHOOSER) else popUpTo(nav.graph.id) { inclusive = true }
                    launchSingleTop = true
                }
            }
        }
    }
    // D39: picks go on top of the chooser (back returns to it); "Do something else" clears the stack down to it.
    val open: (openToday: Boolean) -> Unit = { openToday ->
        scope.launch {
            val route = startRoute(container, context)
            nav.navigate(if (route == Routes.HOME) Routes.home(openToday) else route) { launchSingleTop = true }
        }
    }
    val chooseActivity: () -> Unit = {
        if (nav.currentDestination?.route != Routes.CHOOSER) {
            nav.navigate(Routes.CHOOSER) { popUpTo(nav.graph.id) { inclusive = true }; launchSingleTop = true }
        }
    }
    // D39: "Do something else" is left out while a timer or Run whole day is open.
    val timer by TimerHub.state.collectAsStateWithLifecycle()
    NavHost(navController = nav, startDestination = startDestination) {
        composable(Routes.CHOOSER) {
            // Read again when progress or the plan changes; no subtitle when it can't be read.
            val appData by container.repository.data.collectAsStateWithLifecycle()
            val today by produceState<TodaySummary?>(null, appData) { value = todaySummary(container, context) }
            val postRunMinutes = remember { PostRunSession.entries.associateWith { postRunAboutMinutes(container.postRun, it.key) } }
            StartChooser(
                onToday = { open(true) },
                // On top of the chooser, so back (or leaving the routine) returns to it (D39, D40).
                onPostRun = { s -> nav.navigate(Routes.postRun(s)) { launchSingleTop = true } },
                postRunMinutes = { s -> postRunMinutes[s] },
                onProgress = { open(false) },
                today = today,
                // Home shows the open timer's panel on every tab, so the way back to it is the plain home.
                timerRunning = timer != null,
                onBackToTimer = { open(false) },
                // D39: home's Settings tab on top of the chooser; the 5-week plan's settings are its screen's menu.
                onSettings = {
                    scope.launch {
                        val route = startRoute(container, context)
                        nav.navigate(if (route == Routes.HOME) Routes.HOME_SETTINGS else route) { launchSingleTop = true }
                    }
                },
            )
        }
        composable(Routes.HOME, arguments = listOf(navArgument("open") { type = NavType.StringType; defaultValue = "" })) { entry ->
            val vm: HomeViewModel = viewModel(factory = viewModelFactory {
                initializer { HomeViewModel(ContainerHomeSource(container, context), createSavedStateHandle()) }
            })
            val openArg = entry.arguments?.getString("open")
            HomeScreen(vm, onSelectionChanged = onSelectionChanged, openToday = openArg == "today",
                initialTab = if (openArg == "settings") HomeTab.SETTINGS else HomeTab.PROGRESS, onChooseActivity = chooseActivity)
        }
        composable(Routes.PROGRESS) {
            val vm: ProgressViewModel = viewModel(factory = viewModelFactory {
                initializer { ProgressViewModel(container.repository, container.todayEpochDay) }
            })
            // ET-44: the way back from the v1 plan to the designer home (caution-gated like the settings panel).
            val source = remember { ContainerHomeSource(container, context) }
            // Keyed on the bundle, so the list is read again after a file import replaces the 5-week plan.
            val appData by container.repository.data.collectAsStateWithLifecycle()
            val choices by produceState(emptyList<ProgrammeChoice>(), source, appData?.bundle) {
                value = runCatching { withContext(Dispatchers.IO) { source.programmes() } }.getOrDefault(emptyList())
            }
            ProgressScreen(
                vm,
                onOpenSession = { nav.navigate(Routes.session(it)) { launchSingleTop = true } },
                programmes = choices,
                onPickProgramme = { c, confirmed ->
                    val ok = ProgrammeSwitch.allowed(c, confirmed) &&
                        runCatching { withContext(Dispatchers.IO) { source.selectProgramme(c.id, confirmed) } }.getOrDefault(false)
                    if (ok) onSelectionChanged()
                    ok
                },
                onChooseActivity = chooseActivity.takeIf { timer == null },
            )
        }
        composable(Routes.POST_RUN, arguments = listOf(navArgument("session") { type = NavType.StringType })) { entry ->
            val session = entry.arguments?.getString("session").orEmpty()
            PostRunScreen(session, onClose = {
                // Guard against a double close popping twice; with nothing under it, go to the chooser.
                if (nav.currentDestination?.route == Routes.POST_RUN && !nav.popBackStack()) chooseActivity()
            })
        }
        composable(Routes.SESSION, arguments = listOf(navArgument("sessionId") { type = NavType.StringType })) { entry ->
            val sessionId = entry.arguments?.getString("sessionId").orEmpty()
            val appContext = LocalContext.current.applicationContext
            val vm: SessionViewModel = viewModel(factory = viewModelFactory {
                initializer { SessionViewModel(sessionId, container.repository, Speaker(appContext)) }
            })
            val user by container.repository.data.collectAsStateWithLifecycle()
            SessionScreen(vm, keepScreenOn = user?.user?.keepScreenOn ?: true, onExit = {
                // Guard against a double tap on Done/End popping twice.
                if (nav.currentDestination?.route == Routes.SESSION) {
                    if (!nav.popBackStack(Routes.PROGRESS, inclusive = false)) nav.navigate(Routes.PROGRESS)
                }
            })
        }
    }
}

/** What "Today's training" holds: today's day for the designer programme, else the 5-week plan's next session. */
private suspend fun todaySummary(container: AppContainer, context: Context): TodaySummary? = withContext(Dispatchers.IO) {
    runCatching {
        val source = ContainerHomeSource(container, context)
        val designer = source.selectedDesigner()
        if (designer == null) {
            container.repository.data.value?.let { StartGate.legacy(ProgressSummary.from(it, container.todayEpochDay())) }
        } else {
            val progress = when (val r = source.load(designer.programme)) {
                is LoadResult.Ok -> r.progress
                is LoadResult.SetAside -> r.progress
                LoadResult.Unreadable -> null
            }
            progress?.let { StartGate.today(designer.programme, it.state, LocalDate.now(ZoneId.systemDefault())) }
        }
    }.getOrNull()
}

/** Home for the v2 designer programme, else the v1 progress screen; v1 when the selection can't be read. */
private suspend fun startRoute(container: AppContainer, context: Context): String = withContext(Dispatchers.IO) {
    val designer = runCatching { ContainerHomeSource(container, context).selectedDesigner() }.getOrNull()
    if (designer != null) Routes.HOME else Routes.PROGRESS
}

@Composable
private fun CenteredMessage(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
    }
}
