package com.elasticninja.trainer.ui.home

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.UserPrefs
import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.ui.progress.ProgressText
import com.elasticninja.trainer.ui.progress.declaredSize
import com.elasticninja.trainer.ui.theme.TrainerColors
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the settings panel needs from the home screen, provided around [SettingsSlot] so the slot keeps its
 * signature: the view model, the home snackbar (messages are announced there) and a scope that outlives the panel.
 */
class SettingsHost(val vm: HomeViewModel, val snackbar: SnackbarHostState, val scope: CoroutineScope)

val LocalSettingsHost = staticCompositionLocalOf<SettingsHost?> { null }

private const val DAY_MS = 86_400_000L

/**
 * The settings panel (the Settings screen), in order: programme (caution-gated) and file import, start date,
 * keep screen on, name, the account section (only with a backend), then "Clear all" (confirmed, through [HomeViewModel.clearAll]). The name saves as it is typed, so there is no Done (D24).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsPanel(
    host: SettingsHost,
    programme: Programme,
    state: ProgressState,
    onEdit: ProgressEdit,
    onProgrammeChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm = host.vm
    val settings by vm.settings.collectAsStateWithLifecycle()
    val choices by vm.programmes.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val fmt = rememberLongDate()
    var pickingDate by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val busy by vm.busy.collectAsStateWithLifecycle()
    // Null until the user types, so the stored name shows once it has loaded.
    var typed by rememberSaveable { mutableStateOf<String?>(null) }

    fun say(text: String) { host.scope.launch { host.snackbar.showSnackbar(text, withDismissAction = true, duration = SnackbarDuration.Long) } }

    val switched = stringResource(R.string.settings_programme_switched)
    val switchFailed = stringResource(R.string.settings_programme_failed)
    val cleared = stringResource(R.string.settings_clear_done)
    val clearFailed = stringResource(R.string.settings_clear_failed)
    val removed = stringResource(R.string.settings_start_removed)
    val undo = stringResource(R.string.settings_undo)
    val unreadable = stringResource(R.string.settings_import_unreadable)

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        host.scope.launch {
            val text = try {
                withContext(Dispatchers.IO) {
                    ProgressText.checkDeclaredSize(context.contentResolver.declaredSize(uri))
                    context.contentResolver.openInputStream(uri)?.use { ProgressText.readCapped(it) }
                        ?: throw java.io.IOException("Could not open the file")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(unreadable)
                return@launch
            }
            vm.importBundle(text) { say(ProgressText.importMessage(it)) }
        }
    }

    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.settings_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)

        SectionHeading(R.string.settings_programme)
        Help(R.string.settings_programme_help)
        ProgrammePicker(choices, enabled = !busy) { choice, confirmed ->
            focus.clearFocus(force = true)
            vm.selectProgramme(choice, confirmed) { ok ->
                say(if (ok) switched else switchFailed)
                if (ok) onProgrammeChanged()
            }
        }
        OutlinedButton(
            onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(stringResource(R.string.settings_import), textAlign = TextAlign.Center) }
        Help(R.string.settings_import_help)

        HorizontalDivider(color = TrainerColors.Track)
        val start = state.start
        SectionHeading(R.string.settings_start)
        Text(start?.let(fmt) ?: stringResource(R.string.settings_start_none), style = MaterialTheme.typography.bodyLarge)
        DayProgress.readyToRideFrom(programme, state)?.let {
            Text(stringResource(R.string.settings_start_ready, fmt(it)), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        } ?: Help(R.string.settings_start_help)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { pickingDate = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (start == null) R.string.settings_start_set else R.string.settings_start_change))
            }
            if (start != null) TextButton(onClick = {
                onEdit { it.withStart(null) }
                val generation = vm.clearGeneration
                host.scope.launch {
                    val r = host.snackbar.showSnackbar(removed, actionLabel = undo, withDismissAction = true, duration = SnackbarDuration.Long)
                    // A "Clear all" since then wins: Undo must not bring a date back into cleared progress.
                    if (r == SnackbarResult.ActionPerformed && vm.clearGeneration == generation) onEdit { s -> if (s.start == null) s.withStart(start) else s }
                }
            }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_start_remove))
            }
        }

        HorizontalDivider(color = TrainerColors.Track)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(value = settings.keepScreenOn, role = Role.Switch, onValueChange = vm::setKeepScreenOn),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_screen_on), style = MaterialTheme.typography.bodyLarge)
                Help(R.string.settings_screen_on_help)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = settings.keepScreenOn, onCheckedChange = null)
        }

        HorizontalDivider(color = TrainerColors.Track)
        OutlinedTextField(
            value = typed ?: settings.name,
            onValueChange = { v -> UserPrefs.cleanName(v).let { typed = it; vm.setName(it) } },
            label = { Text(stringResource(R.string.settings_name)) },
            supportingText = { Text(stringResource(R.string.settings_name_help)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            modifier = Modifier.fillMaxWidth(),
        )

        // Optional Google sign-in (D30); nothing unless the build has a backend.
        AccountSection(host)

        // The destructive action sits apart, after a gap and a line.
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = TrainerColors.Outline)
        OutlinedButton(
            onClick = { confirmClear = true },
            enabled = !busy,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(stringResource(R.string.settings_clear)) }
    }

    if (pickingDate) {
        val picker = rememberDatePickerState(initialSelectedDateMillis = (state.start ?: LocalDate.now()).toEpochDay() * DAY_MS)
        DatePickerDialog(
            onDismissRequest = { pickingDate = false },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { ms ->
                        val date = LocalDate.ofEpochDay(Math.floorDiv(ms, DAY_MS))
                        onEdit { it.withStart(date) }
                    }
                    pickingDate = false
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_save)) }
            },
            dismissButton = {
                TextButton(onClick = { pickingDate = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_cancel)) }
            },
        ) {
            DatePicker(state = picker, title = { Text(stringResource(R.string.settings_start_picker), Modifier.padding(start = 24.dp, top = 16.dp)) })
        }
    }

    if (confirmClear) {
        val error = MaterialTheme.colorScheme.error
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.settings_clear_title)) },
            // Scrolls, so the buttons stay reachable at large font sizes.
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(stringResource(R.string.settings_clear_body)) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    // A focused score cell ignores the stored value (ScoreTable), so drop focus before clearing.
                    focus.clearFocus(force = true)
                    vm.clearAll { ok -> say(if (ok) cleared else clearFailed) }
                }, colors = ButtonDefaults.textButtonColors(contentColor = error), modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.settings_clear_yes))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_clear_no)) }
            },
        )
    }
}

@Composable
private fun SectionHeading(res: Int) =
    Text(stringResource(res), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

@Composable
private fun Help(res: Int) = Text(stringResource(res), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)

/**
 * Radio list of programmes. A caution plan asks first (D21); [onApply] gets the choice and whether its caution
 * was confirmed. Shared by the settings panel and the v1 progress screen.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProgrammePicker(choices: List<ProgrammeChoice>, enabled: Boolean, onApply: (ProgrammeChoice, Boolean) -> Unit) {
    var confirmId by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        choices.forEach { c ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .selectable(selected = c.selected, enabled = enabled, role = Role.RadioButton) {
                        when (val step = ProgrammeSwitch.onPick(c)) {
                            ProgrammeSwitch.Step.None -> Unit
                            is ProgrammeSwitch.Step.Confirm -> confirmId = step.choice.id
                            is ProgrammeSwitch.Step.Apply -> onApply(step.choice, false)
                        }
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = c.selected, onClick = null, enabled = enabled)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(c.title(), style = MaterialTheme.typography.bodyLarge, fontWeight = if (c.selected) FontWeight.Bold else FontWeight.Normal)
                    c.cautionRes?.let { Text(stringResource(it), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
    val pending = confirmId?.let { id -> choices.firstOrNull { it.id == id } }
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { confirmId = null },
            title = { Text(stringResource(R.string.settings_caution_title)) },
            text = {
                Text(listOfNotNull(pending.cautionRes?.let { stringResource(it) }, stringResource(R.string.settings_caution_body)).joinToString(" "))
            },
            confirmButton = {
                // Side by side as [Not now] [Switch]; when they must stack, Switch goes on top and Not now below it.
                // Laid out right to left so the first child (Switch) takes the end of the first row.
                val ltr = LocalLayoutDirection.current
                CompositionLocalProvider(LocalLayoutDirection provides if (ltr == LayoutDirection.Ltr) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompositionLocalProvider(LocalLayoutDirection provides ltr) {
                            TextButton(onClick = { confirmId = null; onApply(pending, true) }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(stringResource(R.string.settings_caution_yes))
                            }
                            TextButton(onClick = { confirmId = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(stringResource(R.string.settings_caution_no))
                            }
                        }
                    }
                }
            },
        )
    }
}

/**
 * Shown on a home screen while a caution plan is selected; null draws nothing. [hintRes] says how to change plan
 * on that screen. The info icon keeps it distinct from the set-aside notice.
 */
@Composable
fun CautionBanner(choice: ProgrammeChoice?, hintRes: Int, modifier: Modifier = Modifier) {
    if (choice == null || !choice.caution) return
    val reason = choice.cautionRes?.let { stringResource(it) } ?: ""
    Row(
        modifier.fillMaxWidth().border(2.dp, TrainerColors.Accent, RoundedCornerShape(8.dp)).padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(Icons.Outlined.Info, contentDescription = null, tint = TrainerColors.Text, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(hintRes, reason).trim(), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun ProgrammeChoice.title(): String = customTitle ?: stringResource(titleRes)

@Composable
private fun rememberLongDate(): (LocalDate) -> String {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val f = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    return { it.format(f) }
}
