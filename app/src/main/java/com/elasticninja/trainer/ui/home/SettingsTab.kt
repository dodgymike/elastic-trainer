package com.elasticninja.trainer.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope

/**
 * Settings (D24): the ET-44 panel as a screen of its own. Its messages go to the shared [snackbar]; Done returns to
 * Progress through [onDone].
 */
@Composable
internal fun SettingsTab(
    ui: HomeUi, vm: HomeViewModel, snackbar: SnackbarHostState, scope: CoroutineScope, onSelectionChanged: () -> Unit, onDone: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val done by rememberUpdatedState(onDone)
    val host = remember(vm, snackbar, scope) { SettingsHost(vm, snackbar, scope) { done() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
        CompositionLocalProvider(LocalSettingsHost provides host) {
            SettingsSlot(ui.programme, ui.state, vm::edit, onProgrammeChanged = {
                focus.clearFocus() // a focused field would ignore the new programme's values
                onSelectionChanged()
            })
        }
        Spacer(Modifier.height(96.dp))
    }
}
