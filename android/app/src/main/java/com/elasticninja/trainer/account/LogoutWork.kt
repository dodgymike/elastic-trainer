package com.elasticninja.trainer.account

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

/** One logout retry ([LogoutRetry.runOnce]), which schedules the next itself; always succeeds (D34). */
class LogoutWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as? TrainerApplication)?.container?.logoutRetry?.runOnce()
        return Result.success()
    }
}

/** Unique work [NAME], network required. From inside the job the next one starts after it ends. */
class WorkLogoutScheduler(context: Context) : LogoutScheduler {
    private val app = context.applicationContext

    override fun schedule(delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<LogoutWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        guarded { WorkManager.getInstance(app).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request) }
    }

    override fun cancel() = guarded { WorkManager.getInstance(app).cancelUniqueWork(NAME) }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: IllegalStateException) {
            Log.w("Account", "logout job not scheduled (${e.javaClass.simpleName})")
        }
    }

    companion object {
        const val NAME = "logout"
    }
}
