package com.elasticninja.trainer.ui.postrun

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import android.content.Context
import com.elasticninja.trainer.AppContainer
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.data.routine.SeenFlag
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.ui.components.PainAdviceBanner
import com.elasticninja.trainer.ui.home.ContainerHomeSource
import com.elasticninja.trainer.ui.home.HomeNav
import com.elasticninja.trainer.ui.home.LoadResult
import com.elasticninja.trainer.ui.home.RunButtonText
import com.elasticninja.trainer.ui.home.dayAdviceLines
import androidx.compose.runtime.produceState
import androidx.lifecycle.createSavedStateHandle
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.elasticninja.trainer.TrainerApplication
import com.elasticninja.trainer.data.routine.LoadedRoutine
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.timer.TimerService
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.ui.components.DiagramMotion
import com.elasticninja.trainer.ui.components.FigureMotion
import com.elasticninja.trainer.ui.components.diagramFor
import com.elasticninja.trainer.ui.home.CardAction
import com.elasticninja.trainer.ui.home.CardDetails
import com.elasticninja.trainer.ui.home.DayCardDetails
import com.elasticninja.trainer.ui.home.DayCardRules
import com.elasticninja.trainer.ui.home.DiagramSlot
import com.elasticninja.trainer.ui.home.ExercisePage
import com.elasticninja.trainer.ui.home.ExercisePager
import com.elasticninja.trainer.ui.home.LocalRunWords
import com.elasticninja.trainer.ui.home.PagerIndicator
import com.elasticninja.trainer.ui.home.PagerWords
import com.elasticninja.trainer.ui.home.RunWords
import com.elasticninja.trainer.ui.home.TimerPanelSlot
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.TrainerType
import kotlinx.coroutines.launch

/**
 * "After your run" (ET-70, D40): one post-run session, [session] "full" or "short". The approved safety text and the
 * wrist-guard tip first, "Run the whole routine", then the exercise pager as on the Exercises tab. Sessions are logged
 * on their own (never programme progress); [onClose] runs once anything done is saved.
 */
@Composable
fun PostRunScreen(session: String, onClose: () -> Unit) {
    val container = (LocalContext.current.applicationContext as TrainerApplication).container
    val loaded = container.postRun
    if (loaded == null || loaded.routine.session(session) == null) {
        PostRunUnavailable(onClose)
        return
    }
    // One per session key; reset on leaving, so the next visit is a fresh session. The saved state keeps the record's
    // id, so a screen restored after process death carries on with the same record.
    val vm: PostRunViewModel = viewModel(key = "post-run-$session", factory = viewModelFactory {
        initializer { PostRunViewModel(loaded, session, container.routineLog, System::currentTimeMillis, TimerHub.state, createSavedStateHandle(),
            onFinal = container::postRunFinal, onFirstSave = container::postRunStarted) }
    })
    val data by container.repository.data.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Today's pain log, as the day cards read it: its stop advice shows here too.
    val today by produceState<TodayAdvice?>(null, data) { value = todayAdvice(container, context) }
    val advice = today?.let { dayAdviceLines(it.copy, it.state, it.day) }.orEmpty()
    PostRunContent(vm, keepScreenOn = data?.user?.keepScreenOn ?: true, onClose = onClose, safetySeen = container.postRunSafetySeen,
        advice = advice)
}

/** What today's advice needs: the pain copy, the programme's progress and today's day. */
internal class TodayAdvice(val copy: PainCopy?, val state: ProgressState, val day: Day)

/** Today's day of the selected designer programme (null without one, or outside its dates) and its progress. */
private suspend fun todayAdvice(container: AppContainer, context: Context): TodayAdvice? = withContext(Dispatchers.IO) {
    runCatching {
        val source = ContainerHomeSource(container, context)
        val programme = source.selectedDesigner()?.programme ?: return@runCatching null
        val progress = when (val r = source.load(programme)) {
            is LoadResult.Ok -> r.progress
            is LoadResult.SetAside -> r.progress
            LoadResult.Unreadable -> return@runCatching null
        }
        val day = HomeNav.calendarToday(programme, progress.state, LocalDate.now()) ?: return@runCatching null
        TodayAdvice(source.safetyCopy().copy, progress.state, day)
    }.getOrNull()
}

/** The chooser's "About N min" figure for [session] (the whole run, to the nearest minute), or null without the routine. */
fun postRunAboutMinutes(loaded: LoadedRoutine?, session: String): Int? =
    loaded?.takeIf { it.routine.session(session) != null }?.let { PostRunPlan.aboutMinutes(it, session) }

/**
 * The screen for [vm]. [safetySeen] folds the safety text after its first showing; [advice] is today's pain advice
 * (shown at the top when it says stop). [initialPage] opens that page and [autoStart] starts its timer as its
 * Start button would (the debug preview).
 */
@Composable
internal fun PostRunContent(
    vm: PostRunViewModel, keepScreenOn: Boolean, onClose: () -> Unit, safetySeen: SeenFlag,
    advice: List<PainAdviceLine> = emptyList(), initialPage: Int = -1, autoStart: Boolean = false,
) {
    val context = LocalContext.current
    val routine = vm.routine
    val items = vm.items
    val progress by vm.progress.collectAsStateWithLifecycle()
    val save by vm.save.collectAsStateWithLifecycle()
    val timer by TimerHub.state.collectAsStateWithLifecycle()
    val myTag by vm.activeTag.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val t = timer?.takeIf { it.tag == myTag && myTag != null }
    val single = t != null && vm.isSingle(t.tag)
    val runPositions = t?.let { vm.runPositions(it.tag) }.orEmpty()
    // The item the open timer runs: a card's own, or a whole run's current exercise.
    val runningPosition = when {
        t == null -> null
        single -> runPositions.firstOrNull()
        else -> t.snapshot.chain?.position
    }
    val positions = items.map { it.position }
    val ticked = items.map { progress.statusOf(it.position) != ItemStatus.TODO }
    val names = items.map { it.name }
    val counts = progress.counts(items) { PostRunPlan.pagerMs(routine, it) }
    val pageList = ExercisePager.pages(0, positions)
    val todo = items.filter { progress.statusOf(it.position) == ItemStatus.TODO }
    val runMinutes = remember(todo.map { it.position }) {
        if (todo.isEmpty()) 0 else PostRunPlan.aboutMinutes((PostRunPlan.chain(routine, todo).snapshot(0).chain?.leftMs ?: 0L) / 1000)
    }
    var asking by rememberSaveable { mutableStateOf(false) }
    var failedLeave by rememberSaveable { mutableStateOf(false) }
    val stopActive = advice.any { it.stop }
    // Open on the first visit only; folded once a timer starts, Run is tapped or an item is ticked (D40).
    var safetyOpen by rememberSaveable { mutableStateOf(!safetySeen.seen()) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { safetySeen.markSeen() } }
    val closeMine = { if (TimerHub.state.value?.tag == myTag && myTag != null) TimerService.close(context) }
    val leave: () -> Unit = {
        closeMine()
        vm.saveNow { ok -> if (ok) { vm.reset(); onClose() } else failedLeave = true }
    }
    val timerRunning = t != null && !t.snapshot.finished
    val partlyDone = progress.anyDone && !progress.completed(items)
    val tryLeave: () -> Unit = { if (timerRunning || (t == null && partlyDone)) asking = true else leave() }
    BackHandler(onBack = tryLeave)
    val start: (PostRunTimer?) -> Unit = { r ->
        if (r != null) {
            safetyOpen = false
            TimerService.start(context, r.title, r.core, routine.id, r.tag, record = false)
        }
    }
    var autoStarted by rememberSaveable { mutableStateOf(false) }
    if (autoStart && initialPage >= 0 && !autoStarted) LaunchedEffect(Unit) { autoStarted = true; start(vm.startItem(initialPage)) }

    val wide = LocalConfiguration.current.screenWidthDp >= 600
    var panelPx by remember { mutableIntStateOf(0) }
    val bottom = with(LocalDensity.current) { panelPx.toDp() } + 16.dp
    val words = RunWords(
        over = R.string.postrun_run_over, endTitle = R.string.postrun_run_end_title, restart = R.string.postrun_run_restart,
        restartTitle = R.string.postrun_run_restart_title, someDone = R.string.postrun_run_some_done, noneDone = R.string.postrun_run_none_done,
    )
    Scaffold(containerColor = TrainerColors.Background) { pad ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(pad)) {
            val viewport = maxHeight
            val outer = rememberScrollState()
            var headPx by remember { mutableIntStateOf(0) }
            val headDp = with(LocalDensity.current) { headPx.toDp() }
            // A page dragged up scrolls the head away first, as on the Exercises tab.
            val collapse = remember(outer) {
                object : NestedScrollConnection {
                    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                        if (available.y >= 0f) return Offset.Zero
                        return Offset(0f, -outer.dispatchRawDelta(-available.y))
                    }
                }
            }
            Column(Modifier.fillMaxSize().verticalScroll(outer)) {
                Column(
                    Modifier.fillMaxWidth().background(TrainerColors.Surface).padding(bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TitleRow(vm.sessionKey, onClose = tryLeave)
                    // Today's stop advice, as on the day's cards; it announces itself when it appears.
                    if (stopActive) PainAdviceBanner(advice, Modifier.padding(horizontal = 14.dp))
                    SafetyCard(routine.safety, routine.tips, safetyOpen, { safetyOpen = it }, Modifier.padding(horizontal = 14.dp))
                    // As on the day: no hands-free run while today's advice says stop (ExercisesTab's DayRunOffNote).
                    when (PostRunPlan.runControl(stopActive, todo.size)) {
                        PostRunPlan.RunControl.BUTTON -> RunAllButton(todo.size, runMinutes, again = progress.anyDone,
                            onClick = { start(vm.startAll()) }, modifier = Modifier.padding(horizontal = 14.dp))
                        PostRunPlan.RunControl.OFF_NOTE -> Text(stringResource(R.string.postrun_run_off), Modifier.padding(horizontal = 14.dp),
                            color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyLarge)
                        PostRunPlan.RunControl.NONE -> Unit
                    }
                }
                val pager = rememberPagerState(initialPage = if (initialPage >= 0) initialPage.coerceIn(0, items.size) else ExercisePager.firstUnticked(ticked)) { pageList.size }
                // A card's own timer that finished moves on to the next item left, once per run, while its page shows.
                var handled by rememberSaveable { mutableStateOf<String?>(null) }
                val finishedSingle = t?.takeIf { single && it.snapshot.finished }?.tag
                LaunchedEffect(finishedSingle) {
                    val tag = finishedSingle ?: return@LaunchedEffect
                    if (tag == handled) return@LaunchedEffect
                    handled = tag
                    val page = runningPosition?.let { ExercisePager.pageOf(positions, it) } ?: return@LaunchedEffect
                    if (page != pager.currentPage) return@LaunchedEffect
                    val target = ExercisePager.advanceTarget(ticked, page)
                    pager.animateScrollToPage(target)
                    TimerService.close(context)
                }
                // A whole run: the pager follows its exercise, then shows the summary.
                val follow = if (t != null && !single) ExercisePager.followRun(positions, t.snapshot.chain?.position ?: -1, t.snapshot.finished) else null
                LaunchedEffect(follow) { if (follow != null && follow != pager.currentPage) pager.animateScrollToPage(follow) }
                PagerIndicator(
                    names, ticked, counts, page = pager.currentPage, settled = pager.settledPage,
                    live = t == null || single, showMinutes = t == null || single, compact = viewport < 480.dp,
                    onGo = { scope.launch { pager.animateScrollToPage(it) } },
                    modifier = Modifier.onSizeChanged { headPx = it.height },
                    words = PagerWords(R.string.postrun_summary, R.string.postrun_announce_summary, R.string.postrun_to_summary),
                )
                HorizontalPager(
                    pager,
                    Modifier.fillMaxWidth().height((viewport - headDp).coerceAtLeast(viewport * 0.4f)).nestedScroll(collapse),
                    contentPadding = PaddingValues(end = if (pager.currentPage >= pageList.size - 1) 0.dp else 24.dp),
                    pageSpacing = 8.dp,
                    key = { pageList.getOrNull(it)?.key ?: "page-$it" },
                    verticalAlignment = Alignment.Top,
                ) { page ->
                    Column(
                        Modifier.fillMaxSize().background(TrainerColors.Surface).border(1.dp, TrainerColors.Outline.copy(alpha = 0.35f))
                            .verticalScroll(rememberScrollState()).padding(bottom = bottom),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when (val p = pageList.getOrNull(page)) {
                            is ExercisePage.Card -> items.firstOrNull { it.position == p.position }?.let { item ->
                                val motion = if (t != null && runningPosition == item.position && !t.snapshot.finished) {
                                    val frames = item.exercise.diagramKey?.let { diagramFor(vm.loaded.poses, it, Mode.HOME) }?.size ?: 0
                                    FigureMotion.from(t.snapshot, frames)
                                } else null
                                PostRunCard(
                                    vm.loaded, item, progress.statusOf(item.position), wide, motion,
                                    onDone = { vm.setDone(item.position, it); safetyOpen = false },
                                    onSkip = { vm.setSkipped(item.position, it) },
                                    onStart = { start(vm.startItem(item.position)) },
                                    stopActive = stopActive,
                                )
                            }
                            is ExercisePage.Summary -> {
                                val firstLeft = items.firstOrNull { progress.statusOf(it.position) == ItemStatus.TODO }
                                SummaryPage(
                                    left = todo.map { it.name }, firstLeft = firstLeft?.name, completed = progress.completed(items),
                                    anyDone = progress.anyDone, save = save,
                                    onBack = { firstLeft?.let { f -> ExercisePager.pageOf(positions, f.position)?.let { scope.launch { pager.animateScrollToPage(it) } } } },
                                    onFinish = leave,
                                )
                            }
                            null -> Unit
                        }
                    }
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { panelPx = it.height }) {
                // Only this screen's own run says "routine"; a programme's Run whole day keeps its own words.
                CompositionLocalProvider(LocalRunWords provides if (t != null) words else RunWords()) {
                    TimerPanelSlot(
                        timer, Modifier.padding(12.dp), keepScreenOn = keepScreenOn,
                        tickedOff = t != null && single && runningPosition?.let { progress.statusOf(it) == ItemStatus.DONE } == true,
                        figure = { s -> figureFor(vm, s, myTag) },
                    )
                }
            }
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(stringResource(R.string.postrun_leave_title)) },
        text = {
            Text(listOfNotNull(
                stringResource(R.string.postrun_leave_timer).takeIf { timerRunning },
                stringResource(if (progress.anyDone) R.string.postrun_leave_saved else R.string.postrun_leave_nothing),
            ).joinToString(" "))
        },
        confirmButton = { Button(onClick = { asking = false }) { Text(stringResource(R.string.postrun_leave_cancel)) } },
        dismissButton = { TextButton(onClick = { asking = false; leave() }) { Text(stringResource(R.string.postrun_leave_confirm)) } },
    )
    if (failedLeave) AlertDialog(
        onDismissRequest = { failedLeave = false },
        title = { Text(stringResource(R.string.postrun_save_failed_title)) },
        text = { Text(stringResource(R.string.postrun_save_failed) + " " + stringResource(R.string.postrun_save_failed_kept)) },
        confirmButton = { Button(onClick = { failedLeave = false; leave() }) { Text(stringResource(R.string.postrun_try_again)) } },
        dismissButton = { TextButton(onClick = { failedLeave = false; vm.reset(); onClose() }) { Text(stringResource(R.string.postrun_leave_unsaved)) } },
    )
}

/** The pose frames of the exercise this screen's open timer runs (a whole run's current one), or null. */
private fun figureFor(vm: PostRunViewModel, s: TimerState, myTag: String?) =
    s.takeIf { it.tag == myTag }?.let { st ->
        val position = if (vm.isSingle(st.tag)) vm.runPositions(st.tag)?.firstOrNull() else st.snapshot.chain?.position
        vm.items.firstOrNull { it.position == position }?.exercise?.diagramKey?.let { diagramFor(vm.loaded.poses, it, Mode.HOME) }
    }

@Composable
private fun TitleRow(sessionKey: String, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose, modifier = Modifier.size(56.dp)) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.postrun_close), tint = TrainerColors.Text, modifier = Modifier.size(28.dp))
        }
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }) {
            Text(stringResource(R.string.postrun_title), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(if (sessionKey == PostRunPlan.SHORT) R.string.postrun_session_short else R.string.postrun_session_full),
                style = MaterialTheme.typography.titleMedium, color = TrainerColors.TextMuted)
        }
    }
}

/** The approved safety text, [open] or folded (the header toggles it); the tips (wrist guards) always show under it. */
@Composable
private fun SafetyCard(safety: String, tips: List<String>, open: Boolean, onOpen: (Boolean) -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.fillMaxWidth().border(2.dp, TrainerColors.Accent, shape).padding(horizontal = 14.dp, vertical = 8.dp).animateContentSize(),
    ) {
        val state = stringResource(if (open) R.string.daycard_expanded else R.string.daycard_collapsed)
        val action = stringResource(if (open) R.string.postrun_safety_hide else R.string.postrun_safety_show)
        // One TalkBack node: the heading, its state and what a double tap does.
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = action) { onOpen(!open) }
                .semantics(mergeDescendants = true) { stateDescription = state; heading() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.postrun_safety_heading), Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = TrainerColors.Text)
        }
        // No gap under the header's 48 dp touch row: folded, the tip follows straight on.
        if (open) Text(safety, Modifier.widthIn(max = 600.dp).padding(bottom = 6.dp), style = MaterialTheme.typography.bodyLarge)
        tips.forEach { TipLine(it, Modifier.padding(bottom = 2.dp)) }
    }
}

/** "Tip: …", bold label first. */
@Composable
internal fun TipLine(tip: String, modifier: Modifier = Modifier) = Text(
    buildAnnotatedString {
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(stringResource(R.string.postrun_tip)) }
        append(' '); append(tip)
    },
    modifier.widthIn(max = 600.dp), style = MaterialTheme.typography.bodyLarge,
)

@Composable
private fun RunAllButton(count: Int, minutes: Int, again: Boolean, onClick: () -> Unit, modifier: Modifier) {
    OutlinedButton(onClick = onClick, modifier = modifier.heightIn(min = 48.dp), border = BorderStroke(1.dp, TrainerColors.Text)) {
        Icon(Icons.Filled.PlayArrow, contentDescription = null,
            tint = TrainerColors.Text, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        RunButtonText(
            stringResource(if (again) R.string.postrun_run_rest else R.string.postrun_run_all),
            pluralStringResource(if (again) R.plurals.postrun_run_rest_sub else R.plurals.postrun_run_all_sub, count, count, minutes),
        )
    }
}

/** A day-card-like page: tick row, the figure (moving while its timer runs), cue, Start, How to sheet, equipment and why. */
@Composable
private fun PostRunCard(
    loaded: LoadedRoutine, item: PostRunItem, status: ItemStatus, wide: Boolean, motion: DiagramMotion?,
    onDone: (Boolean) -> Unit, onSkip: (Boolean) -> Unit, onStart: () -> Unit, stopActive: Boolean,
) {
    val ex = item.exercise
    val done = status == ItemStatus.DONE
    Column(Modifier.background(TrainerColors.Surface).padding(horizontal = 14.dp)) {
        HorizontalDivider(color = TrainerColors.Track)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(value = done, role = Role.Checkbox, onValueChange = onDone).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = done, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = TrainerColors.Done))
            Spacer(Modifier.width(12.dp))
            val nameColor = if (status == ItemStatus.TODO) TrainerColors.Text else TrainerColors.TextMuted
            val doseStyle = TrainerType.Stat.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize)
            if (LocalDensity.current.fontScale >= 1.5f) {
                Column(Modifier.weight(1f)) {
                    Text(ex.name, fontWeight = FontWeight.Bold, color = nameColor)
                    Text(item.item.dose, style = doseStyle)
                }
            } else {
                Text(ex.name, Modifier.weight(1f), fontWeight = FontWeight.Bold, color = nameColor)
                Text(item.item.dose, style = doseStyle, textAlign = TextAlign.End, modifier = Modifier.padding(start = 8.dp))
            }
        }
        if (item.item.optional) OptionalRow(ex.name, status == ItemStatus.SKIPPED, onSkip, Modifier.padding(start = 48.dp, bottom = 8.dp))
        val frames = ex.diagramKey?.let { diagramFor(loaded.poses, it, Mode.HOME) }
        val details: @Composable () -> Unit = {
            DayCardDetails(
                CardDetails(
                    cue = ex.cue?.takeIf { it.isNotBlank() }, howTo = ex.howTo, easier = DayCardRules.easier(ex.easier),
                    weightBox = false, weight = "", lastTime = null,
                    action = if (item.plan is TimerPlan.Reps) CardAction.COUNT_REPS else CardAction.START_TIMER,
                ),
                ex.name, CARD_DAY, item.position, ex, Mode.HOME, onEdit = {},
                onStartTimer = onStart.takeIf { status != ItemStatus.SKIPPED }, stopActive = stopActive,
            )
            ex.equipment?.takeIf { it.isNotBlank() }?.let { LabelLine(stringResource(R.string.postrun_equipment), it) }
            ex.why?.takeIf { it.isNotBlank() }?.let { LabelLine(stringResource(R.string.postrun_why), it) }
        }
        if (wide && frames != null) {
            Row(Modifier.padding(start = 48.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(Modifier.weight(1f)) { DiagramSlot(ex.diagramKey!!, Mode.HOME, loaded.poses, ex.name, motion = motion) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) { details() }
            }
        } else {
            Column(Modifier.padding(start = 48.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ex.diagramKey?.let { DiagramSlot(it, Mode.HOME, loaded.poses, ex.name, motion = motion) }
                details()
            }
        }
    }
}

/** An optional item: "Optional", then Skip this one (or Skipped with Do it after all). */
@Composable
private fun OptionalRow(name: String, skipped: Boolean, onSkip: (Boolean) -> Unit, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(if (skipped) R.string.postrun_skipped else R.string.postrun_optional),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = TrainerColors.TextMuted, fontWeight = FontWeight.Bold)
        val label = stringResource(if (skipped) R.string.postrun_unskip_label else R.string.postrun_skip_label, name)
        OutlinedButton(
            onClick = { onSkip(!skipped) },
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = label },
            border = BorderStroke(1.dp, TrainerColors.Outline),
        ) { Text(stringResource(if (skipped) R.string.postrun_unskip else R.string.postrun_skip), color = TrainerColors.Text) }
    }
}

@Composable
private fun LabelLine(label: String, text: String) = Text(
    buildAnnotatedString {
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(label) }
        append(' '); append(text)
    },
    Modifier.widthIn(max = 600.dp), style = MaterialTheme.typography.bodyLarge,
)

/** After the last exercise: what is left, then Back to the first one left, and Finish (or End early) and save. */
@Composable
private fun SummaryPage(
    left: List<String>, firstLeft: String?, completed: Boolean, anyDone: Boolean, save: SaveStatus,
    onBack: () -> Unit, onFinish: () -> Unit,
) {
    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (left.isNotEmpty()) Text(stringResource(R.string.pager_summary_left, left.joinToString(", ")), style = MaterialTheme.typography.titleLarge)
        if (firstLeft != null) Button(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.pager_back_to, firstLeft)) }
        val label = stringResource(if (completed) R.string.postrun_finish else R.string.postrun_finish_early)
        if (anyDone) Text(stringResource(R.string.postrun_separate), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyLarge)
        if (!anyDone) Text(stringResource(R.string.postrun_nothing_yet), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyLarge)
        else if (completed) Button(onClick = onFinish, enabled = save != SaveStatus.SAVING, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
        else OutlinedButton(onClick = onFinish, enabled = save != SaveStatus.SAVING, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
        val status = when (save) {
            SaveStatus.SAVING -> stringResource(R.string.postrun_saving)
            SaveStatus.SAVED -> stringResource(R.string.postrun_saved)
            SaveStatus.FAILED -> stringResource(R.string.postrun_save_failed_title) + ". " + stringResource(R.string.postrun_save_failed)
            SaveStatus.IDLE -> null
        }
        status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge) }
    }
}

@Composable
private fun PostRunUnavailable(onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    Scaffold(containerColor = TrainerColors.Background) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.postrun_unavailable), style = MaterialTheme.typography.titleLarge)
            Button(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.postrun_close)) }
        }
    }
}

/** DayCardDetails keys its How to sheet by day and position; routine cards use a day index no programme has. */
private val CARD_DAY = Day(index = -1, title = "", minutes = 0, restDay = false, items = emptyList())

/** The routine's riding tips (the wrist-guard line), for the Progress tab under the safety notes; nothing without the routine. */
@Composable
fun RidingTips(modifier: Modifier = Modifier) {
    val tips = (LocalContext.current.applicationContext as TrainerApplication).container.postRun?.routine?.tips.orEmpty()
    RidingTips(tips, modifier)
}

@Composable
fun RidingTips(tips: List<String>, modifier: Modifier = Modifier) {
    if (tips.isEmpty()) return
    Column(modifier.fillMaxWidth().widthIn(max = 600.dp).padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.postrun_tip_heading), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        tips.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
    }
}
