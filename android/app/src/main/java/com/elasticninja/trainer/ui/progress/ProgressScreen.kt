package com.elasticninja.trainer.ui.progress

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.SessionProgress
import com.elasticninja.trainer.data.WeekProgress
import com.elasticninja.trainer.ui.SaveErrorEffect
import com.elasticninja.trainer.ui.home.CautionBanner
import com.elasticninja.trainer.ui.home.ProgrammeChoice
import com.elasticninja.trainer.ui.home.ProgrammePicker
import com.elasticninja.trainer.ui.theme.TrainerColors
import com.elasticninja.trainer.ui.theme.WeekMarker
import com.elasticninja.trainer.ui.theme.TrainerType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val DAY_MS = 86_400_000L

/** The provider's OpenableColumns.SIZE, or null when it does not report one. */
internal fun ContentResolver.declaredSize(uri: Uri): Long? = runCatching {
    query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
        val col = c.getColumnIndex(OpenableColumns.SIZE)
        if (col >= 0 && c.moveToFirst() && !c.isNull(col)) c.getLong(col) else null
    }
}.getOrNull()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProgressScreen(
    viewModel: ProgressViewModel,
    onOpenSession: (String) -> Unit,
    programmes: List<ProgrammeChoice> = emptyList(),
    /** ET-44: switches programme (the caution, if any, was confirmed); false when it couldn't, shown as a message. */
    onPickProgramme: (suspend (ProgrammeChoice, Boolean) -> Boolean)? = null,
    /** ET-69: back to the start chooser, shown as the top bar's navigation icon when given. */
    onChooseActivity: (() -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var menuOpen by remember { mutableStateOf(false) }
    var pickingDate by rememberSaveable { mutableStateOf(false) }
    var choosingProgramme by rememberSaveable { mutableStateOf(false) }
    SaveErrorEffect(viewModel.writeError, snackbar)

    val unreadable = stringResource(R.string.settings_import_unreadable)
    val switchFailed = stringResource(R.string.settings_programme_failed)
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val message = try {
                val text = withContext(Dispatchers.IO) {
                    ProgressText.checkDeclaredSize(context.contentResolver.declaredSize(uri))
                    context.contentResolver.openInputStream(uri)?.use { ProgressText.readCapped(it) }
                        ?: throw java.io.IOException("Could not open the file")
                }
                viewModel.import(text)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                unreadable // a fixed message: raw exception text is not for people
            }
            snackbar.showSnackbar(message, withDismissAction = true)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Your training") },
                navigationIcon = {
                    if (onChooseActivity != null) IconButton(onClick = onChooseActivity, modifier = Modifier.size(56.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.start_choose_activity))
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                actions = {
                    Box {
                        IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(56.dp)) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.settings_import_menu)) },
                                onClick = {
                                    menuOpen = false
                                    importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                                },
                            )
                            if (onPickProgramme != null && programmes.size > 1) DropdownMenuItem(
                                text = { Text(stringResource(R.string.settings_change_programme)) },
                                onClick = { menuOpen = false; choosingProgramme = true },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        val ui = state
        if (ui == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("Loading…", style = MaterialTheme.typography.titleLarge)
            }
            return@Scaffold
        }
        val summary = ui.summary
        val programme = ui.data.bundle.programme
        val next = summary.weeks.flatMap { it.sessions }.firstOrNull { it.isNext }
            ?: summary.nextSession?.let { s -> summary.weeks.flatMap { it.sessions }.firstOrNull { it.session.id == s.id } }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            programmes.firstOrNull { it.selected && it.caution }?.let { c -> item(key = "caution") { CautionBanner(c, R.string.settings_caution_banner_v1) } }
            item {
                Header(
                    programmeName = programme.name,
                    event = programme.event,
                    daysToEvent = summary.daysToEvent,
                    eventEpochDay = ui.data.user.eventEpochDay,
                    onChangeDate = { pickingDate = true },
                )
            }
            item {
                StatsRow(
                    percent = summary.completionPercent,
                    done = summary.sessionsDone,
                    total = summary.sessionsTotal,
                    minutes = summary.totalActiveMinutes,
                    reps = summary.totalReps,
                )
            }
            item {
                if (next != null) {
                    Button(
                        onClick = { onOpenSession(next.session.id) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(32.dp))
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(ProgressText.startButton(next.session.title), style = MaterialTheme.typography.titleLarge)
                            Text(ProgressText.startDetail(next.estimatedMinutes), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                } else if (summary.sessionsTotal > 0) {
                    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp)) {
                        Text(
                            "Programme complete. Enjoy your ${programme.event}!",
                            modifier = Modifier.fillMaxWidth().padding(20.dp),
                            style = MaterialTheme.typography.titleLarge,
                        )
                    }
                }
            }
            summary.weeks.forEach { week ->
                item(key = "week-${week.week}") {
                    WeekHeader(week, current = week.week == summary.currentWeek, totalWeeks = programme.weeks)
                }
                items(week.sessions, key = { it.session.id }) { sp ->
                    SessionRow(sp, current = week.week == summary.currentWeek, onClick = { onOpenSession(sp.session.id) })
                }
            }
        }

        if (choosingProgramme && onPickProgramme != null) {
            AlertDialog(
                onDismissRequest = { choosingProgramme = false },
                title = { Text(stringResource(R.string.settings_programme)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.settings_programme_help))
                        ProgrammePicker(programmes, enabled = true) { c, confirmed ->
                            choosingProgramme = false
                            scope.launch { if (!onPickProgramme(c, confirmed)) snackbar.showSnackbar(switchFailed, withDismissAction = true) }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { choosingProgramme = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                },
            )
        }

        if (pickingDate) {
            val pickerState = rememberDatePickerState(initialSelectedDateMillis = ui.data.user.eventEpochDay * DAY_MS)
            DatePickerDialog(
                onDismissRequest = { pickingDate = false },
                confirmButton = {
                    TextButton(onClick = {
                        pickerState.selectedDateMillis?.let { viewModel.setEventDate(Math.floorDiv(it, DAY_MS)) }
                        pickingDate = false
                    }) { Text("Save") }
                },
                dismissButton = { TextButton(onClick = { pickingDate = false }) { Text("Cancel") } },
            ) {
                DatePicker(state = pickerState, title = { Text("Event date", Modifier.padding(start = 24.dp, top = 16.dp)) })
            }
        }
    }
}

@Composable
private fun Header(programmeName: String, event: String, daysToEvent: Long, eventEpochDay: Long, onChangeDate: () -> Unit) {
    val countdown = ProgressText.countdown(daysToEvent)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(programmeName, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        if (event.isNotBlank()) {
            Text(event, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(12.dp))
        if (countdown.number != null && countdown.unit != null) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(countdown.number, style = TrainerType.Big, color = TrainerColors.Accent)
                Text(" ${countdown.unit}", style = MaterialTheme.typography.headlineMedium,
                    color = TrainerColors.Accent, maxLines = 1, modifier = Modifier.padding(bottom = 8.dp))
            }
        } else {
            Text(countdown.headline, style = TrainerType.Big, color = TrainerColors.Accent)
        }
        countdown.detail?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Event date", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(ProgressText.eventDate(eventEpochDay), style = MaterialTheme.typography.titleMedium)
            }
            OutlinedButton(onClick = onChangeDate, modifier = Modifier.heightIn(min = 56.dp)) { Text("Change") }
        }
    }
}

@Composable
private fun StatsRow(percent: Int, done: Int, total: Int, minutes: Int, reps: Int) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("$percent%", style = TrainerType.Stat)
                Spacer(Modifier.width(8.dp))
                Text("complete", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 3.dp))
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { (percent / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(10.dp),
                color = TrainerColors.Accent,
                trackColor = TrainerColors.Track,
                drawStopIndicator = {},
            )
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth()) {
                Stat("$done / $total", "sessions", Modifier.weight(1f))
                Stat("$minutes", "active min", Modifier.weight(1f))
                Stat("$reps", "reps", Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    Column(modifier) {
        Text(value, style = TrainerType.Stat, maxLines = 1)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun WeekHeader(week: WeekProgress, current: Boolean, totalWeeks: Int) {
    val doneCount = week.sessions.count { it.done }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        WeekMarker(week.week, filled = doneCount == week.sessions.size && week.sessions.isNotEmpty(), size = 22.dp)
        Spacer(Modifier.width(8.dp))
        Text(
            "Week ${week.week} of $totalWeeks",
            style = MaterialTheme.typography.titleLarge,
            color = if (current) TrainerColors.Accent else MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.semantics { heading() },
        )
        if (current) {
            Spacer(Modifier.width(8.dp))
            Badge("This week", TrainerColors.AccentFill)
        }
        Spacer(Modifier.weight(1f))
        Text("$doneCount / ${week.sessions.size} done", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SessionRow(sp: SessionProgress, current: Boolean, onClick: () -> Unit) {
    val s = sp.session
    Surface(
        onClick = onClick,
        color = if (current) TrainerColors.SurfaceHigh else MaterialTheme.colorScheme.surface,
        contentColor = TrainerColors.Text,
        shape = RoundedCornerShape(14.dp),
        border = if (sp.isNext) BorderStroke(2.dp, TrainerColors.Accent) else null,
        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(s.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                val detail = listOf("Day ${s.day}", s.focus.takeIf { it.isNotBlank() }, "~${sp.estimatedMinutes} min")
                    .filterNotNull().joinToString(" · ")
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            when {
                sp.done -> Icon(Icons.Filled.CheckCircle, contentDescription = "Done", tint = TrainerColors.Done,
                    modifier = Modifier.size(32.dp))
                sp.isNext -> Badge("Next", TrainerColors.AccentFill)
            }
        }
    }
}

@Composable
private fun Badge(text: String, color: androidx.compose.ui.graphics.Color) {
    Surface(color = color, shape = RoundedCornerShape(8.dp)) {
        Text(text, color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}
