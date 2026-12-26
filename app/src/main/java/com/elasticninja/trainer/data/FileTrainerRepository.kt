package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * JSON-file repository (D2). [dir] is app storage, [seedJson] returns the bundled programme,
 * [todayEpochDay] is injected for tests.
 */
class FileTrainerRepository(
    private val dir: File,
    private val seedJson: () -> String,
    private val todayEpochDay: () -> Long,
) : TrainerRepository {
    private val _data = MutableStateFlow<AppData?>(null)
    override val data: StateFlow<AppData?> = _data

    override suspend fun load(): Unit = TODO("ET-5")
    override suspend fun importBundle(json: String): ImportResult = TODO("ET-10")
    override suspend fun setEventDate(epochDay: Long): Unit = TODO("ET-5")
    override suspend fun saveOverride(exerciseId: String, override: TimingOverride): Unit = TODO("ET-5")
    override suspend fun recordResult(result: SessionResult): Unit = TODO("ET-5")

    companion object {
        const val SEED_ASSET = "programmes/snowboard-5wk.json"
    }
}
