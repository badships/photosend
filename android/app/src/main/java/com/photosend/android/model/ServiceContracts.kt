package com.photosend.android.model

import com.photosend.android.update.AppUpdateManager
import com.photosend.android.update.NoOpAppUpdateManager

/**
 * Schedules or cancels optional best-effort background sync work based on target settings.
 */
interface BackgroundSyncScheduler {
    fun syncSchedule(targets: List<Target>)
}

/**
 * Decoupled dependency container shared by Compose UI, foreground service, and background worker.
 */
interface AppContainer {
    val targetRepository: TargetRepository
    val syncCoordinator: SyncCoordinator
    val mediaScanner: MediaScanner
    val backgroundSyncScheduler: BackgroundSyncScheduler
    val appUpdateManager: AppUpdateManager get() = NoOpAppUpdateManager
}

/**
 * Implemented by [com.photosend.android.PhotoSendApp] so Android components can resolve
 * [AppContainer] without coupling to concrete repository, network, or sync implementations.
 */
interface AppContainerProvider {
    val appContainer: AppContainer
}
