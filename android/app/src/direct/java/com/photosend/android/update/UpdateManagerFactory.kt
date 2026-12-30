package com.photosend.android.update

import android.content.Context
import com.photosend.android.BuildConfig
import java.io.File

object UpdateManagerFactory {
    fun create(context: Context): AppUpdateManager {
        val appContext = context.applicationContext
        return DirectAppUpdateManager(
            currentVersion = BuildConfig.VERSION_NAME,
            transport = OkHttpUpdateTransport(appVersion = BuildConfig.VERSION_NAME),
            preferencesStore = DataStoreUpdatePreferencesStore(appContext),
            installer = AndroidUpdateInstaller(appContext),
            updatesDir = File(appContext.cacheDir, "updates"),
        )
    }
}
