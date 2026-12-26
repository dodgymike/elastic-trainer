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
import com.elasticninja.trainer.ui.progress.ProgressScreen
import com.elasticninja.trainer.ui.progress.ProgressViewModel
import com.elasticninja.trainer.ui.session.SessionScreen
import com.elasticninja.trainer.ui.session.SessionViewModel
import com.elasticninja.trainer.ui.theme.TrainerColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object Routes {
    const val HOME = "home"
    const val PROGRESS = "progress"
    const val SESSION = "session/{sessionId}"
    fun session(id: String) = "session/${android.net.Uri.encode(id)}"
}

@Composable
fun TrainerApp(container: AppContainer) {
    val data by container.repository.data.collectAsStateWithLifecycle()
    val loadError by container.loadError.collectAsStateWithLifecycle()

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
                // Home is the start for the v2 designer programme; the 5-week plan keeps the v1 screens.
                val start by produceState<String?>(null, container) {
                    val designer = withContext(Dispatchers.IO) { ContainerHomeSource(container).selectedDesigner() }
                    value = if (designer != null) Routes.HOME else Routes.PROGRESS
                }
                when (val s = start) {
                    null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = TrainerColors.Accent) }
                    else -> AppNavHost(container, s)
                }
            }
        }
    }
}

@Composable
private fun AppNavHost(container: AppContainer, startDestination: String) {
    val nav = rememberNavController()
    NavHost(navController = nav, startDestination = startDestination) {
        composable(Routes.HOME) {
            val vm: HomeViewModel = viewModel(factory = viewModelFactory {
                initializer { HomeViewModel(ContainerHomeSource(container)) }
            })
            HomeScreen(vm, onNotDesigner = {
                nav.navigate(Routes.PROGRESS) { popUpTo(Routes.HOME) { inclusive = true }; launchSingleTop = true }
            })
        }
        composable(Routes.PROGRESS) {
            val vm: ProgressViewModel = viewModel(factory = viewModelFactory {
                initializer { ProgressViewModel(container.repository, container.todayEpochDay) }
            })
            ProgressScreen(vm, onOpenSession = { nav.navigate(Routes.session(it)) { launchSingleTop = true } })
        }
        composable(Routes.SESSION, arguments = listOf(navArgument("sessionId") { type = NavType.StringType })) { entry ->
            val sessionId = entry.arguments?.getString("sessionId").orEmpty()
            val appContext = LocalContext.current.applicationContext
            val vm: SessionViewModel = viewModel(factory = viewModelFactory {
                initializer { SessionViewModel(sessionId, container.repository, Speaker(appContext)) }
            })
            SessionScreen(vm, onExit = {
                // Guard against a double tap on Done/End popping twice.
                if (nav.currentDestination?.route == Routes.SESSION) {
                    if (!nav.popBackStack(Routes.PROGRESS, inclusive = false)) nav.navigate(Routes.PROGRESS)
                }
            })
        }
    }
}

@Composable
private fun CenteredMessage(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
    }
}
