package com.elasticninja.trainer.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull

object SaveErrors {
    fun message(detail: String): String = "Couldn't save: ${detail.ifBlank { "unknown error" }}"
}

/** Shows each repository write failure as a snackbar on [snackbar]. */
@Composable
fun SaveErrorEffect(writeError: StateFlow<String?>, snackbar: SnackbarHostState) {
    LaunchedEffect(writeError, snackbar) {
        writeError.filterNotNull().collect {
            snackbar.showSnackbar(SaveErrors.message(it), withDismissAction = true, duration = SnackbarDuration.Long)
        }
    }
}
