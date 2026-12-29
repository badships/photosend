package com.photosend.android.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.photosend.android.model.AppContainerProvider
import com.photosend.android.model.BackgroundSyncScheduler
import com.photosend.android.model.SyncResult
import com.photosend.android.model.Target
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Best-effort periodic background sync worker restricted strictly to unmetered Wi-Fi + charging.
 * No aggressive OEM keep-alive workarounds are used.
 */
class BackgroundSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as? AppContainerProvider)?.appContainer
            ?: return Result.failure()

        val eligibleTargets = container.targetRepository.targets.value
            .filter { it.dayOneModeCompleted && it.backgroundSyncEnabled }

        if (eligibleTargets.isEmpty()) {
            return Result.success()
        }

        var hadFailure = false
        for (target in eligibleTargets) {
            try {
                when (container.syncCoordinator.syncTarget(target.id)) {
                    is SyncResult.Success -> Unit
                    is SyncResult.Failure -> hadFailure = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                hadFailure = true
            }
        }

        return if (hadFailure && runAttemptCount < MAX_RETRY_ATTEMPTS) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "photosend_background_sync"
        private const val MAX_RETRY_ATTEMPTS = 2
    }
}

/**
 * Schedules a single periodic WorkManager job when any target opts into background sync,
 * and cancels it immediately when all targets disable it.
 */
class WorkManagerBackgroundSyncScheduler(
    context: Context,
) : BackgroundSyncScheduler {

    private val appContext: Context = context.applicationContext

    override fun syncSchedule(targets: List<Target>) {
        val workManager = WorkManager.getInstance(appContext)
        val hasEnabledTarget = targets.any { it.backgroundSyncEnabled }

        if (!hasEnabledTarget) {
            workManager.cancelUniqueWork(BackgroundSyncWorker.UNIQUE_WORK_NAME)
            return
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresCharging(true)
            .build()

        val request = PeriodicWorkRequestBuilder<BackgroundSyncWorker>(
            REPEAT_INTERVAL_HOURS,
            TimeUnit.HOURS,
        )
            .setConstraints(constraints)
            .build()

        workManager.enqueueUniquePeriodicWork(
            BackgroundSyncWorker.UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    companion object {
        private const val REPEAT_INTERVAL_HOURS = 1L
    }
}
