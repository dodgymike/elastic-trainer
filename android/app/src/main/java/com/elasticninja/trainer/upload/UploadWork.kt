package com.elasticninja.trainer.upload

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.elasticninja.trainer.TrainerApplication
import java.util.concurrent.TimeUnit

/**
 * The upload job: one [UploadCoordinator.runNow]. Always succeeds; the coordinator schedules the next run from the
 * runner's hint instead of WorkManager's retry (D34). Does nothing in a build without a backend.
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? TrainerApplication)?.container ?: return Result.success()
        val uploads = container.uploads ?: return Result.success()
        container.ensureLoaded()
        uploads.runNow()
        return Result.success()
    }
}

/** Unique work [NAME], network required, delayed by the coordinator's hint (never sooner). */
class WorkUploadScheduler(context: Context) : UploadScheduler {
    private val app = context.applicationContext

    override fun schedule(delayMs: Long, mode: ScheduleMode) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        val policy = when (mode) {
            ScheduleMode.Keep -> ExistingWorkPolicy.KEEP
            ScheduleMode.Replace -> ExistingWorkPolicy.REPLACE
            ScheduleMode.AfterCurrent -> ExistingWorkPolicy.APPEND_OR_REPLACE
        }
        guarded { WorkManager.getInstance(app).enqueueUniqueWork(NAME, policy, request) }
    }

    override fun cancel() = guarded { WorkManager.getInstance(app).cancelUniqueWork(NAME) }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: IllegalStateException) { // WorkManager not initialised: nothing can run anyway.
            Log.w("Upload", "job not scheduled (${e.javaClass.simpleName})")
        }
    }

    companion object {
        const val NAME = "upload"
    }
}
