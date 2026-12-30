package com.photosend.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.photosend.android.model.AppContainerProvider
import com.photosend.android.service.SyncForegroundService
import com.photosend.android.ui.MainViewModel
import com.photosend.android.ui.PermissionsHelper
import com.photosend.android.ui.PhotoSendNavHost
import com.photosend.android.ui.SyncStarter
import com.photosend.android.ui.theme.PhotoSendTheme

class MainActivity : ComponentActivity() {

    private lateinit var viewModel: MainViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val appContainer = (applicationContext as AppContainerProvider).appContainer
        val syncStarter = object : SyncStarter {
            override fun startSyncTarget(targetId: String) {
                SyncForegroundService.startSyncTarget(this@MainActivity, targetId)
            }

            override fun startSyncAll() {
                SyncForegroundService.startSyncAll(this@MainActivity)
            }
        }
        viewModel = ViewModelProvider(
            this,
            MainViewModel.Factory(appContainer, syncStarter),
        )[MainViewModel::class.java]

        setContent {
            PhotoSendTheme {
                Surface {
                    var permissionRefreshTick by remember { mutableIntStateOf(0) }
                    val missingPermissions = remember(permissionRefreshTick) {
                        PermissionsHelper.missingPermissions(this@MainActivity)
                    }
                    val hasCoreMediaPermissions = remember(permissionRefreshTick) {
                        PermissionsHelper.hasCoreMediaPermissions(this@MainActivity)
                    }
                    val hasCameraPermission = remember(permissionRefreshTick) {
                        PermissionsHelper.hasCameraPermission(this@MainActivity)
                    }

                    val lifecycleOwner = LocalLifecycleOwner.current
                    DisposableEffect(lifecycleOwner) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                permissionRefreshTick += 1
                                val granted = PermissionsHelper.hasCoreMediaPermissions(this@MainActivity)
                                viewModel.onForegroundResumed(hasCoreMediaPermissions = granted)
                            }
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)
                        onDispose {
                            lifecycleOwner.lifecycle.removeObserver(observer)
                        }
                    }

                    val permissionLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.RequestMultiplePermissions(),
                    ) {
                        permissionRefreshTick += 1
                    }

                    PhotoSendNavHost(
                        viewModel = viewModel,
                        missingPermissions = missingPermissions,
                        hasCoreMediaPermissions = hasCoreMediaPermissions,
                        hasCameraPermission = hasCameraPermission,
                        onRequestPermissions = {
                            val toRequest = PermissionsHelper.missingPermissions(this@MainActivity)
                            if (toRequest.isNotEmpty()) {
                                permissionLauncher.launch(toRequest.toTypedArray())
                            } else {
                                permissionRefreshTick += 1
                            }
                        },
                        onRequestOnboardingPermissions = {
                            val toRequest = PermissionsHelper.missingOnboardingPermissions(this@MainActivity)
                            if (toRequest.isNotEmpty()) {
                                permissionLauncher.launch(toRequest.toTypedArray())
                            } else {
                                permissionRefreshTick += 1
                            }
                        },
                    )
                }
            }
        }
    }
}
