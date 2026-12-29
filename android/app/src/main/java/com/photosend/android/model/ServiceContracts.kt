package com.photosend.android.model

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
}

/**
 * Implemented by [com.photosend.android.PhotoSendApp] so Android components can resolve
 * [AppContainer] without coupling to concrete repository, network, or sync implementations.
 */
interface AppContainerProvider {
    val appContainer: AppContainer
}
