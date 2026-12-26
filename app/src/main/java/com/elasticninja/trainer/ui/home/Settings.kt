package com.elasticninja.trainer.ui.home

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** HomeScreen provides its view model here, so [SettingsSlot] keeps its signature (ET-37 slots). */
val LocalHomeViewModel = staticCompositionLocalOf<HomeViewModel?> { null }

private const val DAY_MS = 86_400_000L

/**
 * The settings panel under the header's gear: name, start date, programme (caution-gated), keep screen on,
 * import and "Clear all" (confirmed, through [HomeViewModel.clearAll]). Results are announced in one status line.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsPanel(
    vm: HomeViewModel,
    programme: Programme,
    state: ProgressState,
    onEdit: ProgressEdit,
    onProgrammeChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val choices by vm.programmes.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fmt = rememberLongDate()
    var status by rememberSaveable { mutableStateOf<String?>(null) }
    var pickingDate by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    // Null until the user types, so the stored name shows once it has loaded.
    var typed by rememberSaveable { mutableStateOf<String?>(null) }

    val switched = stringResource(R.string.settings_programme_switched)
    val switchFailed = stringResource(R.string.settings_programme_failed)
    val cleared = stringResource(R.string.settings_clear_done)
    val clearFailed = stringResource(R.string.settings_clear_failed)
    val removed = stringResource(R.string.settings_start_removed)

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = try {
                withContext(Dispatchers.IO) {
                    ProgressText.checkDeclaredSize(context.contentResolver.declaredSize(uri))
                    context.contentResolver.openInputStream(uri)?.use { ProgressText.readCapped(it) }
                        ?: throw java.io.IOException("Could not open the file")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status = "Import failed: ${e.message ?: "could not read the file"}"
                return@launch
            }
            vm.importBundle(text) { status = ProgressText.importMessage(it) }
        }
    }

    Column(
        modifier.fillMaxWidth().border(1.dp, TrainerColors.Outline, RoundedCornerShape(8.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.settings_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        status?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
        }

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

        HorizontalDivider(color = TrainerColors.Track)
        val start = state.start
        Text(stringResource(R.string.settings_start), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(start?.let(fmt) ?: stringResource(R.string.settings_start_none), style = MaterialTheme.typography.bodyLarge)
        DayProgress.readyToRideFrom(programme, state)?.let {
            Text(stringResource(R.string.settings_start_ready, fmt(it)), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        } ?: Text(stringResource(R.string.settings_start_help), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { pickingDate = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (start == null) R.string.settings_start_set else R.string.settings_start_change))
            }
            if (start != null) TextButton(onClick = { onEdit { it.withStart(null) }; status = removed }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_start_remove))
            }
        }

        HorizontalDivider(color = TrainerColors.Track)
        Text(stringResource(R.string.settings_programme), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.settings_programme_help), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)
        ProgrammePicker(choices, enabled = !busy) { choice, confirmed ->
            focus.clearFocus(force = true)
            busy = true
            vm.selectProgramme(choice, confirmed) { ok ->
                busy = false
                status = if (ok) switched else switchFailed
                if (ok) onProgrammeChanged()
            }
        }

        HorizontalDivider(color = TrainerColors.Track)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(value = settings.keepScreenOn, role = Role.Switch, onValueChange = vm::setKeepScreenOn),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_screen_on), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.width(12.dp))
            Switch(checked = settings.keepScreenOn, onCheckedChange = null)
        }

        HorizontalDivider(color = TrainerColors.Track)
        OutlinedButton(
            onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(stringResource(R.string.settings_import)) }
        Text(stringResource(R.string.settings_import_help), color = TrainerColors.TextMuted, style = MaterialTheme.typography.bodyMedium)

        HorizontalDivider(color = TrainerColors.Track)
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
                        status = context.getString(R.string.settings_start_saved, fmt(date))
                    }
                    pickingDate = false
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_save)) }
            },
            dismissButton = {
                TextButton(onClick = { pickingDate = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_cancel)) }
            },
        ) {
            DatePicker(state = picker, title = { Text(stringResource(R.string.settings_start), Modifier.padding(start = 24.dp, top = 16.dp)) })
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.settings_clear_title)) },
            text = { Text(stringResource(R.string.settings_clear_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    // A focused score cell ignores the stored value (ScoreTable), so drop focus before clearing.
                    focus.clearFocus(force = true)
                    busy = true
                    vm.clearAll { ok -> busy = false; status = if (ok) cleared else clearFailed }
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_clear_yes)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}

/**
 * Radio list of programmes. A caution plan asks first (D19); [onApply] gets the choice and whether its caution
 * was confirmed. Shared by the settings panel and the v1 progress screen.
 */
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
                TextButton(onClick = { confirmId = null; onApply(pending, true) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.settings_caution_yes))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmId = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.settings_caution_no))
                }
            },
        )
    }
}

/** Shown on the home screens while a caution plan is selected; null draws nothing. */
@Composable
fun CautionBanner(choice: ProgrammeChoice?, modifier: Modifier = Modifier) {
    if (choice == null || !choice.caution) return
    val reason = choice.cautionRes?.let { stringResource(it) } ?: ""
    Text(
        stringResource(R.string.settings_caution_banner, reason).trim(),
        modifier.fillMaxWidth().border(2.dp, TrainerColors.Accent, RoundedCornerShape(8.dp)).padding(12.dp),
        style = MaterialTheme.typography.bodyLarge,
    )
}

@Composable
private fun ProgrammeChoice.title(): String = customTitle ?: stringResource(titleRes)

@Composable
private fun rememberLongDate(): (LocalDate) -> String {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val f = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    return { it.format(f) }
}
