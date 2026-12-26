package com.elasticninja.trainer.ui.progress

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elasticninja.trainer.data.ProgressSummary
import com.elasticninja.trainer.data.TrainerRepository
import com.elasticninja.trainer.data.WriteError
import com.elasticninja.trainer.model.AppData
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ProgressUiState(val data: AppData, val summary: ProgressSummary)

class ProgressViewModel(
    private val repository: TrainerRepository,
    private val todayEpochDay: () -> Long,
) : ViewModel() {

    val state: StateFlow<ProgressUiState?> = repository.data
        .map { d -> d?.let { ProgressUiState(it, ProgressSummary.from(it, todayEpochDay())) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Last persistence failure from the repository, shown as a snackbar. */
    val writeError: StateFlow<WriteError?> = repository.writeError

    fun setEventDate(epochDay: Long) {
        viewModelScope.launch { repository.setEventDate(epochDay) }
    }

    /** Imports [json] and returns the message for the snackbar. */
    suspend fun import(json: String): String =
        ProgressText.importMessage(repository.importBundle(json))
}
