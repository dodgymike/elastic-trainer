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

/**
 * Unique work [NAME], network required. A new job starts after the current one ends (APPEND_OR_REPLACE); with keep,
 * an existing job is left alone (KEEP).
 */
class WorkLogoutScheduler(context: Context) : LogoutScheduler {
    private val app = context.applicationContext

    override fun schedule(delayMs: Long, keep: Boolean) {
        val request = OneTimeWorkRequestBuilder<LogoutWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        val policy = if (keep) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE
        guarded { WorkManager.getInstance(app).enqueueUniqueWork(NAME, policy, request) }
    }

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
