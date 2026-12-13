package com.kidsee.app.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.kidsee.app.KidSeeApp
import com.kidsee.core.data.local.KidSeePreferences
import com.kidsee.core.domain.model.UserRole
import kotlinx.coroutines.flow.firstOrNull
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * 24/7 Background Watchdog Worker.
 * Ensures the KidSee child monitoring service is revived even if killed by aggressive OEM power managers
 * or after reboot when foreground service start exemptions are tight.
 */
class ChildKeepAliveWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val WORK_NAME = "KidSeeChildKeepAliveWorker"
        private const val IMMEDIATE_WORK_NAME = "KidSeeChildKeepAliveImmediate"

        fun schedule(context: Context) {
            try {
                val workRequest = PeriodicWorkRequestBuilder<ChildKeepAliveWorker>(
                    15, TimeUnit.MINUTES
                ).build()

                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    workRequest
                )
                Timber.d("ChildKeepAliveWorker periodic work scheduled")
            } catch (e: Exception) {
                Timber.e(e, "Failed to schedule ChildKeepAliveWorker")
            }
        }

        fun triggerImmediate(context: Context) {
            try {
                val request = OneTimeWorkRequestBuilder<ChildKeepAliveWorker>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(
                    IMMEDIATE_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request
                )
                Timber.d("ChildKeepAliveWorker immediate work enqueued")
            } catch (e: Exception) {
                Timber.e(e, "Failed to enqueue immediate ChildKeepAliveWorker")
            }
        }

        fun cancel(context: Context) {
            try {
                WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                WorkManager.getInstance(context).cancelUniqueWork(IMMEDIATE_WORK_NAME)
            } catch (e: Exception) {
                Timber.e(e, "Failed to cancel ChildKeepAliveWorker")
            }
        }
    }

    override suspend fun doWork(): Result {
        try {
            val prefs = KidSeePreferences(applicationContext)
            val role = try {
                prefs.roleFlow.firstOrNull()
            } catch (_: Exception) {
                null
            } ?: prefs.getBootRoleFallback()

            if (role == UserRole.CHILD) {
                if (!KidSeeChildService.isRunning) {
                    Timber.d("ChildKeepAliveWorker: KidSeeChildService was stopped, reviving!")
                    KidSeeChildService.start(applicationContext)
                }
                try {
                    (applicationContext as? KidSeeApp)?.stateManager?.startChildServices()
                } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Timber.e(e, "Error in ChildKeepAliveWorker doWork")
        }
        return Result.success()
    }
}
