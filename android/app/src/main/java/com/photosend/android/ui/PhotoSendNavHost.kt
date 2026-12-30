package com.photosend.android.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.Target
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

object PhotoSendRoutes {
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val PAIRING = "pairing"
    const val SETTINGS_PATTERN = "settings/{targetId}"

    fun settings(targetId: String): String = "settings/${Uri.encode(targetId)}"
}

/**
 * Pure start-route resolver used to prevent cold-start Onboarding flashes.
 * Returns null while DataStore has not finished its initial emission.
 */
internal fun resolveInitialStartRoute(
    targetsLoaded: Boolean,
    targets: List<Target>,
): String? {
    if (!targetsLoaded) return null
    return if (targets.isEmpty()) PhotoSendRoutes.ONBOARDING else PhotoSendRoutes.HOME
}

@Composable
fun PhotoSendNavHost(
    viewModel: MainViewModel,
    missingPermissions: List<String>,
    hasCoreMediaPermissions: Boolean,
    hasCameraPermission: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestOnboardingPermissions: () -> Unit,
) {
    val targetsLoaded by viewModel.targetsLoaded.collectAsState()
    var lockedStartRoute by rememberSaveable { mutableStateOf<String?>(null) }

    if (lockedStartRoute == null && targetsLoaded) {
        lockedStartRoute = resolveInitialStartRoute(
            targetsLoaded = true,
            targets = viewModel.targets.value,
        )
    }

    val startDestination = lockedStartRoute
    if (startDestination == null) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize())
        }
        return
    }

    val navController = rememberNavController()
    val pendingDayOneTarget by viewModel.pendingDayOneTarget.collectAsState()
    val hasEligibleTarget by remember(viewModel) {
        viewModel.targets
            .map { list -> list.any { it.dayOneModeCompleted } }
            .distinctUntilChanged()
    }.collectAsState(initial = viewModel.targets.value.any { it.dayOneModeCompleted })

    LaunchedEffect(hasCoreMediaPermissions, hasEligibleTarget) {
        if (hasCoreMediaPermissions && hasEligibleTarget) {
            viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        }
    }

    NavHost(
        navController = navController,
        startDestination = startDestination,
    ) {
        composable(PhotoSendRoutes.ONBOARDING) {
            OnboardingScreen(
                missingPermissions = missingPermissions,
                hasCameraPermission = hasCameraPermission,
                onRequestOnboardingPermissions = onRequestOnboardingPermissions,
                onNextToPairing = {
                    viewModel.clearPairingError()
                    navController.navigate(PhotoSendRoutes.PAIRING)
                },
            )
        }

        composable(PhotoSendRoutes.HOME) {
            HomeRoute(
                viewModel = viewModel,
                missingPermissions = missingPermissions,
                hasCoreMediaPermissions = hasCoreMediaPermissions,
                onRequestPermissions = onRequestPermissions,
                onAddTarget = {
                    viewModel.clearPairingError()
                    navController.navigate(PhotoSendRoutes.PAIRING)
                },
                onOpenSettings = { targetId ->
                    navController.navigate(PhotoSendRoutes.settings(targetId))
                },
            )
        }

        composable(PhotoSendRoutes.PAIRING) {
            PairingRoute(
                viewModel = viewModel,
                onPaired = {
                    val poppedToHome = navController.popBackStack(PhotoSendRoutes.HOME, inclusive = false)
                    if (!poppedToHome) {
                        navController.navigate(PhotoSendRoutes.HOME) {
                            popUpTo(PhotoSendRoutes.ONBOARDING) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = PhotoSendRoutes.SETTINGS_PATTERN,
            arguments = listOf(navArgument("targetId") { type = NavType.StringType }),
        ) { backStackEntry ->
            val rawTargetId = backStackEntry.arguments?.getString("targetId")
            val targetId = rawTargetId?.let(Uri::decode)
            if (targetId == null) {
                LaunchedEffect(Unit) {
                    navController.popBackStack()
                }
            } else {
                TargetSettingsRoute(
                    viewModel = viewModel,
                    targetId = targetId,
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }

    // Mounted full-screen above the NavHost so an incomplete Day-1 setup can never be skipped.
    val mandatoryTarget = pendingDayOneTarget
    if (mandatoryTarget != null) {
        DayOneSetupRoute(
            viewModel = viewModel,
            target = mandatoryTarget,
            hasCoreMediaPermissions = hasCoreMediaPermissions,
            onRequestPermissions = onRequestPermissions,
        )
    }
}

@Composable
private fun HomeRoute(
    viewModel: MainViewModel,
    missingPermissions: List<String>,
    hasCoreMediaPermissions: Boolean,
    onRequestPermissions: () -> Unit,
    onAddTarget: () -> Unit,
    onOpenSettings: (String) -> Unit,
) {
    val targets by viewModel.targets.collectAsState()
    val progressByTarget by viewModel.progressByTarget.collectAsState()
    val updateState by viewModel.updateState.collectAsState()

    val onDownloadAndInstallUpdate = remember(viewModel) {
        { viewModel.downloadAndInstallUpdate() }
    }
    val onDismissUpdate = remember(viewModel) {
        { viewModel.dismissAvailableUpdate() }
    }
    val onOpenInstallPermissionSettings = remember(viewModel) {
        { viewModel.openInstallPermissionSettings() }
    }

    HomeScreen(
        targets = targets,
        progressByTarget = progressByTarget,
        missingPermissions = missingPermissions,
        hasCoreMediaPermissions = hasCoreMediaPermissions,
        supportsInAppSelfUpdate = viewModel.supportsInAppSelfUpdate,
        updateState = updateState,
        onRequestPermissions = onRequestPermissions,
        onAddTarget = onAddTarget,
        onSyncTarget = { targetId -> viewModel.syncTarget(targetId) },
        onSyncAllEligible = { viewModel.syncAllEligible() },
        onOpenSettings = onOpenSettings,
        onDeleteTarget = { targetId -> viewModel.deleteTarget(targetId) },
        onDownloadAndInstallUpdate = onDownloadAndInstallUpdate,
        onDismissUpdate = onDismissUpdate,
        onOpenInstallPermissionSettings = onOpenInstallPermissionSettings,
    )
}

@Composable
private fun PairingRoute(
    viewModel: MainViewModel,
    onPaired: () -> Unit,
    onBack: () -> Unit,
) {
    val pairingState by viewModel.pairingState.collectAsState()

    PairingScreen(
        state = pairingState,
        onSubmitJson = { rawJson -> viewModel.pairWithJson(rawJson) },
        onClearError = { viewModel.clearPairingError() },
        onPaired = onPaired,
        onConsumePairedTarget = { viewModel.consumePairedTargetId() },
        onBack = onBack,
    )
}

@Composable
private fun TargetSettingsRoute(
    viewModel: MainViewModel,
    targetId: String,
    onBack: () -> Unit,
) {
    val target by remember(viewModel, targetId) {
        viewModel.targetFlow(targetId)
    }.collectAsState(initial = viewModel.targets.value.firstOrNull { it.id == targetId })
    val settingsState by viewModel.settingsState.collectAsState()
    val updateState by viewModel.updateState.collectAsState()

    val currentTarget = target
    if (currentTarget == null) {
        LaunchedEffect(targetId) {
            onBack()
        }
        return
    }

    val onLoadFolders = remember(viewModel) {
        { id: String, forceRefresh: Boolean ->
            viewModel.loadFoldersForTarget(id, forceRefresh)
        }
    }
    val onToggleFolder = remember(viewModel, targetId) {
        { path: String, checked: Boolean ->
            viewModel.toggleFolder(targetId, path, checked)
        }
    }
    val onConfirmFolderPrompt = remember(viewModel) {
        { choice: FolderEnableChoice ->
            viewModel.confirmPendingFolderPrompt(choice)
        }
    }
    val onDismissFolderPrompt = remember(viewModel) {
        { viewModel.dismissPendingFolderPrompt() }
    }
    val onStripMotionPhotoChange = remember(viewModel, targetId) {
        { enabled: Boolean ->
            viewModel.setStripMotionPhotoVideo(targetId, enabled)
        }
    }
    val onSkipRawDngChange = remember(viewModel, targetId) {
        { enabled: Boolean ->
            viewModel.setSkipRawDng(targetId, enabled)
        }
    }
    val onBackgroundSyncChange = remember(viewModel, targetId) {
        { enabled: Boolean ->
            viewModel.setBackgroundSyncEnabled(targetId, enabled)
        }
    }
    val onCheckForUpdates = remember(viewModel) {
        { viewModel.checkForUpdatesManually() }
    }
    val onDownloadAndInstallUpdate = remember(viewModel) {
        { viewModel.downloadAndInstallUpdate() }
    }
    val onOpenInstallPermissionSettings = remember(viewModel) {
        { viewModel.openInstallPermissionSettings() }
    }

    TargetSettingsScreen(
        target = currentTarget,
        settingsState = settingsState,
        supportsInAppSelfUpdate = viewModel.supportsInAppSelfUpdate,
        updateState = updateState,
        onLoadFolders = onLoadFolders,
        onToggleFolder = onToggleFolder,
        onConfirmFolderPrompt = onConfirmFolderPrompt,
        onDismissFolderPrompt = onDismissFolderPrompt,
        onStripMotionPhotoChange = onStripMotionPhotoChange,
        onSkipRawDngChange = onSkipRawDngChange,
        onBackgroundSyncChange = onBackgroundSyncChange,
        onCheckForUpdates = onCheckForUpdates,
        onDownloadAndInstallUpdate = onDownloadAndInstallUpdate,
        onOpenInstallPermissionSettings = onOpenInstallPermissionSettings,
        onBack = onBack,
    )
}

@Composable
private fun DayOneSetupRoute(
    viewModel: MainViewModel,
    target: Target,
    hasCoreMediaPermissions: Boolean,
    onRequestPermissions: () -> Unit,
) {
    val dayOneState by viewModel.dayOneState.collectAsState()
    val liveProgress by remember(viewModel, target.id) {
        viewModel.progressByTarget
            .map { it[target.id] }
            .distinctUntilChanged()
    }.collectAsState(initial = viewModel.progressByTarget.value[target.id])

    val onLoadFolders = remember(viewModel) {
        { id: String, forceRefresh: Boolean ->
            viewModel.loadFoldersForDayOne(id, forceRefresh)
        }
    }
    val onClearError = remember(viewModel) {
        { viewModel.clearDayOneError() }
    }
    val onConfirm = remember(viewModel, target.id) {
        { choice: DayOneChoice, selectedFolders: Set<String> ->
            viewModel.applyDayOneChoice(target.id, choice, selectedFolders)
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        DayOneSetupScreen(
            target = target,
            state = dayOneState,
            liveProgress = liveProgress,
            hasCoreMediaPermissions = hasCoreMediaPermissions,
            onRequestPermissions = onRequestPermissions,
            onLoadFolders = onLoadFolders,
            onClearError = onClearError,
            onConfirm = onConfirm,
        )
    }
}
