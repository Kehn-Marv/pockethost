package dev.pockethost.jobs

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.pockethost.PocketHostApp
import java.util.concurrent.TimeUnit

/**
 * Wakes the durable job queue when PocketHost is not otherwise running.
 *
 * While Hosting Mode is on, the in-process dispatcher runs jobs the moment they are due. When it is
 * off, Android may stop the process at any time, so the earliest pending job is handed to
 * WorkManager (JobScheduler), which runs it under Android's normal background rules: it can be
 * deferred by Doze and App Standby, and it runs at most ~10 minutes. Timing is therefore best
 * effort outside Hosting Mode, and the docs say so.
 */
class JobWakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val graph = (applicationContext as PocketHostApp).graph
        graph.jobs.recoverIfNeeded()
        graph.jobs.engine.runDue()
        return Result.success()
    }

    companion object {
        private const val NAME = "pockethost-job-wake"

        fun schedule(context: Context, atMillis: Long, needsNetwork: Boolean) {
            val delay = (atMillis - System.currentTimeMillis()).coerceAtLeast(0)
            val request = OneTimeWorkRequestBuilder<JobWakeWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(if (needsNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(NAME)
        }
    }
}
