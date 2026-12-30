package com.photosend.android

import android.app.Application
import android.content.Context
import android.os.Build
import com.photosend.android.data.DataStoreTargetRepository
import com.photosend.android.data.DataStoreUploadCheckpointStore
import com.photosend.android.data.FileLocalBaselineStore
import com.photosend.android.data.FileMediaProbeCache
import com.photosend.android.data.KeystoreTokenStore
import com.photosend.android.media.ExifMetadataReader
import com.photosend.android.media.MediaPairingEngine
import com.photosend.android.media.MediaStoreScanner
import com.photosend.android.media.MotionPhotoParser
import com.photosend.android.media.VideoMetadataReader
import com.photosend.android.model.AppContainer
import com.photosend.android.model.AppContainerProvider
import com.photosend.android.model.BackgroundSyncScheduler
import com.photosend.android.model.MediaScanner
import com.photosend.android.model.SyncCoordinator
import com.photosend.android.model.TargetRepository
import com.photosend.android.network.DefaultEndpointResolver
import com.photosend.android.network.HttpReceiverTransport
import com.photosend.android.service.WorkManagerBackgroundSyncScheduler
import com.photosend.android.sync.SyncEngine
import com.photosend.android.update.AppUpdateManager
import com.photosend.android.update.UpdateManagerFactory
import java.io.File

/**
 * Application entry point wiring the production [DefaultAppContainer].
 */
class PhotoSendApp : Application(), AppContainerProvider {
    override val appContainer: AppContainer by lazy {
        DefaultAppContainer(applicationContext)
    }
}

class DefaultAppContainer(
    appContext: Context,
) : AppContainer {
    private val tokenStore = KeystoreTokenStore(appContext)
    private val checkpointStore = DataStoreUploadCheckpointStore(appContext)
    private val transport = HttpReceiverTransport()
    private val endpointResolver = DefaultEndpointResolver(transport)
    private val motionPhotoParser = MotionPhotoParser()
    private val exifMetadataReader = ExifMetadataReader()
    private val videoMetadataReader = VideoMetadataReader()
    private val mediaProbeCache = FileMediaProbeCache(
        File(appContext.noBackupFilesDir, FileMediaProbeCache.DEFAULT_FILE_NAME),
    )
    private val localBaselineStore = FileLocalBaselineStore(
        File(appContext.noBackupFilesDir, FileLocalBaselineStore.DEFAULT_DIR_NAME),
    )
    private val mediaPairingEngine = MediaPairingEngine(
        motionPhotoProcessor = motionPhotoParser,
        probeCache = mediaProbeCache,
    )

    private val targetRepositoryImpl = DataStoreTargetRepository(appContext)
    override val targetRepository: TargetRepository = targetRepositoryImpl

    override val mediaScanner: MediaScanner = MediaStoreScanner(
        context = appContext,
        motionPhotoProcessor = motionPhotoParser,
        exifMetadataReader = exifMetadataReader,
        videoMetadataReader = videoMetadataReader,
        probeCache = mediaProbeCache,
        pairingEngine = mediaPairingEngine,
    )

    override val syncCoordinator: SyncCoordinator = SyncEngine(
        targetRepository = targetRepository,
        tokenStore = tokenStore,
        checkpointStore = checkpointStore,
        mediaScanner = mediaScanner,
        motionPhotoProcessor = motionPhotoParser,
        transport = transport,
        endpointResolver = endpointResolver,
        deviceNameProvider = { defaultDeviceName() },
        probeCache = mediaProbeCache,
        localBaselineStore = localBaselineStore,
        clientDeviceIdStore = targetRepositoryImpl,
    )

    override val backgroundSyncScheduler: BackgroundSyncScheduler =
        WorkManagerBackgroundSyncScheduler(appContext)

    override val appUpdateManager: AppUpdateManager =
        UpdateManagerFactory.create(appContext)

    private fun defaultDeviceName(): String {
        return listOfNotNull(
            Build.MANUFACTURER?.takeIf { it.isNotBlank() },
            Build.MODEL?.takeIf { it.isNotBlank() },
        ).joinToString(" ").ifBlank { "Android" }
    }
}
