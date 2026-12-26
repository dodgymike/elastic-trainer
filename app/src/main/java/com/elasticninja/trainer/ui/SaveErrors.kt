package com.elasticninja.trainer.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.elasticninja.trainer.data.WriteError
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull

object SaveErrors {
    fun message(detail: String): String = "Couldn't save: ${detail.ifBlank { "unknown error" }}"
}

/** Shows each repository write failure as a snackbar on [snackbar]; a repeated failure has a new id, so it shows again. */
@Composable
fun SaveErrorEffect(writeError: StateFlow<WriteError?>, snackbar: SnackbarHostState) {
    LaunchedEffect(writeError, snackbar) {
        writeError.filterNotNull().collect {
            snackbar.showSnackbar(SaveErrors.message(it.message), withDismissAction = true, duration = SnackbarDuration.Long)
        }
    }
}
