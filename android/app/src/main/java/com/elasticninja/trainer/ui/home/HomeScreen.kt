package com.elasticninja.trainer.ui.home

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.timer.NotificationPermission
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.timer.TimerService
import com.elasticninja.trainer.ui.components.itemFigure
import com.elasticninja.trainer.ui.theme.TrainerColors
import kotlinx.coroutines.launch

/**
 * The v2 home (designer plan): four tabs, Progress, Today, How it went and Settings (D24). [onSelectionChanged] asks
 * the app to pick the start screen again (the selection is no longer this programme). [initialTab] is the first tab
 * shown (the debug preview's extra) and [initialPage] the Exercises page it opens on; after that the selected tab survives rotation and process death.
 * [openToday] opens today's exercises once, as Progress' button does; [onChooseActivity] adds "Do something else", the way back to the start chooser.
 */
@Composable
fun HomeScreen(
    vm: HomeViewModel, onSelectionChanged: () -> Unit, initialTab: HomeTab = HomeTab.PROGRESS, initialPage: Int = -1,
    openToday: Boolean = false, onChooseActivity: (() -> Unit)? = null,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val timer by TimerHub.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LifecycleResumeEffect(vm) { vm.onResume(); onPauseOrDispose { } }
    val context = LocalContext.current
    // The lock-screen notice is offered once (remembered in user.json); the timer runs either way.
    val noticeAsked by vm.timerNoticeAsked.collectAsStateWithLifecycle()
    val tickedTag by vm.tickedTimerTag.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val keepOn by vm.keepScreenOn.collectAsStateWithLifecycle()
    val go: (Int) -> Unit = { position ->
        if (position == DAY_RUN) vm.startDayRun { r -> TimerService.start(context, r.title, r.core(), r.programmeId, r.tag, r.record) }
        else vm.startTimer(position) { r -> TimerService.start(context, r.title, r.core(), r.programmeId, r.tag, r.record) }
    }
    // The item waiting on the lock-screen notice; the timer starts only once the notice (and any request) returns.
    var noticeFor by rememberSaveable { mutableStateOf<Int?>(null) }
    // The sheet hides once Allow is tapped; [noticeFor] stays for the permission callback.
    var noticeVisible by rememberSaveable { mutableStateOf(false) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        noticeFor?.let(go); noticeFor = null
    }
    val startTimer: (Int) -> Unit = { position ->
        if (!noticeAsked && NotificationPermission.shouldRequest(context)) { noticeFor = position; noticeVisible = true } else go(position)
    }

    val ready = (state as? HomeState.Ready)?.ui
    val failed = stringResource(R.string.home_save_failed)
    val retry = stringResource(R.string.home_retry)
    val dropped = stringResource(R.string.home_change_dropped)
    LaunchedEffect(ready?.dropped) {
        if ((ready?.dropped ?: 0) > 0) snackbar.showSnackbar(dropped, withDismissAction = true, duration = SnackbarDuration.Long)
    }
    LaunchedEffect(ready?.failures) {
        if (ready?.unsaved == true && ready.failures > 0) {
            val r = snackbar.showSnackbar(failed, actionLabel = retry, withDismissAction = true, duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) vm.retrySave()
        }
    }

    noticeFor?.takeIf { noticeVisible }?.let { position ->
        TimerNoticeSheet(
            onAllow = { vm.markTimerNoticeAsked(); noticeVisible = false; notifications.launch(NotificationPermission.PERMISSION) },
            onNotNow = { vm.markTimerNoticeAsked(); noticeVisible = false; noticeFor = null; go(position) },
        )
    }

    // A test save that finished, even after a rotation: close the timer and confirm it.
    val testSave by vm.testSave.collectAsStateWithLifecycle()
    val appContext = context.applicationContext
    LaunchedEffect(testSave) {
        val seconds = testSave.savedSeconds ?: return@LaunchedEffect
        if (timer?.tag == testSave.tag) TimerService.close(appContext)
        val saved = appContext.resources.getQuantityString(R.plurals.home_timer_saved, seconds, seconds)
        // The screen's scope, since consuming the result restarts this effect.
        scope.launch { snackbar.showSnackbar(saved, withDismissAction = true, duration = SnackbarDuration.Long) }
        vm.consumeTestSaved()
    }

    var tabName by rememberSaveable { mutableStateOf((if (openToday) HomeTab.EXERCISES else initialTab).name) }
    var todayPending by rememberSaveable { mutableStateOf(openToday) }
    // Opened on Settings (the chooser's gear, D39): back leaves home until another tab is picked.
    var backLeaves by rememberSaveable { mutableStateOf(initialTab == HomeTab.SETTINGS && !openToday) }
    val tab = HomeTab.from(tabName)
    HomeScaffold(
        tab, onTab = { if (it != tab) backLeaves = false; tabName = it.name }, ready = ready != null, snackbar = snackbar, backLeaves = backLeaves,
        // D39: hidden while a timer or Run whole day is open, so the running timer is not left by accident.
        onChooseActivity = onChooseActivity.takeIf { timer == null },
        panels = {
            TimerPanelSlot(
                timer, Modifier.padding(12.dp), keepScreenOn = keepOn,
                tickedOff = timer?.tag?.let { it.isNotEmpty() && it == tickedTag } == true,
                saveState = testSave,
                onSaveTest = { seconds -> vm.saveTimerTest(seconds) },
                figure = { t -> ready?.let { u -> itemFigure(u.programme, u.loaded.poses, u.mode, vm.timerItem(t.tag), t.snapshot.chain?.position) } },
            )
        },
    ) { bottom ->
        when (val s = state) {
            HomeState.Loading -> {
                val label = stringResource(R.string.home_loading)
                CircularProgressIndicator(Modifier.align(Alignment.Center).semantics { contentDescription = label }, color = TrainerColors.Accent)
            }
            HomeState.NotDesigner -> LaunchedEffect(Unit) { onSelectionChanged() }
            HomeState.Empty -> Text(stringResource(R.string.home_empty), Modifier.align(Alignment.Center).padding(24.dp),
                style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            HomeState.Unreadable -> Column(
                Modifier.align(Alignment.Center).padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(stringResource(R.string.home_unreadable), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                Button(onClick = vm::tryAgain, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.home_try_again)) }
            }
            is HomeState.Ready -> HomeTabHost(tab, { tabName = it.name; backLeaves = false }, s.ui, vm, onSelectionChanged, snackbar, scope, startTimer,
                dayRunActive = timer?.snapshot?.chain != null, bottom = bottom, initialPage = initialPage,
                openToday = todayPending, onOpenedToday = { todayPending = false })
        }
    }
}

/** The start key for "Run whole day" (D22); card items use their position (0 and up). */
internal const val DAY_RUN = -1

/** Asked once before the first timer: the notification lets the timer be paused or ended from the lock screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimerNoticeSheet(onAllow: () -> Unit, onNotNow: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onNotNow, containerColor = TrainerColors.Surface) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.home_timer_notice_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.home_timer_notice_text), style = MaterialTheme.typography.bodyLarge)
            Button(onClick = onAllow, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(stringResource(R.string.home_timer_notice_allow)) }
            OutlinedButton(onClick = onNotNow, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(stringResource(R.string.home_timer_notice_not_now)) }
        }
    }
}
