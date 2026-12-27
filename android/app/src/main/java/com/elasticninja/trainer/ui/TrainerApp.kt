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
import com.elasticninja.trainer.ui.home.StartChooser
import com.elasticninja.trainer.ui.home.StartGate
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
    /** `open=today`: open today's exercises, as Progress' button does (ET-69). */
    const val HOME = "home?open={open}"
    fun home(openToday: Boolean = false) = if (openToday) "home?open=today" else "home"
    const val PROGRESS = "progress"
    const val SESSION = "session/{sessionId}"
    fun session(id: String) = "session/${android.net.Uri.encode(id)}"
}

@Composable
fun TrainerApp(container: AppContainer) {
    val data by container.repository.data.collectAsStateWithLifecycle()
    val loadError by container.loadError.collectAsStateWithLifecycle()
    // D39: decided once per fresh open and saved, so rotation and a return from the background keep the screen.
    val showChooser = rememberSaveable { StartGate.showChooser(saved = null, timerActive = TimerHub.state.value != null) }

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
    // D39: picks go on top of the chooser (back returns to it); "Choose activity" clears the stack down to it.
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
    NavHost(navController = nav, startDestination = startDestination) {
        composable(Routes.CHOOSER) {
            StartChooser(
                onToday = { open(true) },
                // ET-70 routes this to the post-run routine; until then StartFeatures.POST_RUN hides both choices.
                onPostRun = { _: PostRunSession -> },
                onProgress = { open(false) },
            )
        }
        composable(Routes.HOME, arguments = listOf(navArgument("open") { type = NavType.StringType; defaultValue = "" })) { entry ->
            val vm: HomeViewModel = viewModel(factory = viewModelFactory {
                initializer { HomeViewModel(ContainerHomeSource(container, context), createSavedStateHandle()) }
            })
            HomeScreen(vm, onSelectionChanged = onSelectionChanged, openToday = entry.arguments?.getString("open") == "today",
                onChooseActivity = chooseActivity)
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
                onChooseActivity = chooseActivity,
            )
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
