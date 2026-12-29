package com.photosend.android.ui

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument

object PhotoSendRoutes {
    const val HOME = "home"
    const val PAIRING = "pairing"
    const val SETTINGS_PATTERN = "settings/{targetId}"

    fun settings(targetId: String): String = "settings/${Uri.encode(targetId)}"
}

@Composable
fun PhotoSendNavHost(
    viewModel: MainViewModel,
    missingPermissions: List<String>,
    hasCoreMediaPermissions: Boolean,
    onRequestPermissions: () -> Unit,
) {
    val navController = rememberNavController()
    val targets by viewModel.targets.collectAsState()
    val progressByTarget by viewModel.progressByTarget.collectAsState()
    val pendingDayOneTarget by viewModel.pendingDayOneTarget.collectAsState()
    val pairingState by viewModel.pairingState.collectAsState()
    val dayOneState by viewModel.dayOneState.collectAsState()
    val settingsState by viewModel.settingsState.collectAsState()

    val hasEligibleTarget = targets.any { it.dayOneModeCompleted }
    LaunchedEffect(hasCoreMediaPermissions, hasEligibleTarget) {
        if (hasCoreMediaPermissions && hasEligibleTarget) {
            viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        }
    }

    NavHost(
        navController = navController,
        startDestination = PhotoSendRoutes.HOME,
    ) {
        composable(PhotoSendRoutes.HOME) {
            HomeScreen(
                targets = targets,
                progressByTarget = progressByTarget,
                missingPermissions = missingPermissions,
                hasCoreMediaPermissions = hasCoreMediaPermissions,
                onRequestPermissions = onRequestPermissions,
                onAddTarget = {
                    viewModel.clearPairingError()
                    navController.navigate(PhotoSendRoutes.PAIRING)
                },
                onSyncTarget = { targetId -> viewModel.syncTarget(targetId) },
                onSyncAllEligible = { viewModel.syncAllEligible() },
                onOpenSettings = { targetId ->
                    navController.navigate(PhotoSendRoutes.settings(targetId))
                },
                onDeleteTarget = { targetId -> viewModel.deleteTarget(targetId) },
            )
        }

        composable(PhotoSendRoutes.PAIRING) {
            PairingScreen(
                state = pairingState,
                onSubmitJson = { rawJson -> viewModel.pairWithJson(rawJson) },
                onClearError = { viewModel.clearPairingError() },
                onPaired = {
                    navController.popBackStack(PhotoSendRoutes.HOME, inclusive = false)
                },
                onConsumePairedTarget = { viewModel.consumePairedTargetId() },
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            route = PhotoSendRoutes.SETTINGS_PATTERN,
            arguments = listOf(navArgument("targetId") { type = NavType.StringType }),
        ) { backStackEntry ->
            val rawTargetId = backStackEntry.arguments?.getString("targetId")
            val targetId = rawTargetId?.let(Uri::decode)
            val target = targets.firstOrNull { it.id == targetId }

            if (target == null) {
                LaunchedEffect(targetId) {
                    navController.popBackStack()
                }
            } else {
                TargetSettingsScreen(
                    target = target,
                    settingsState = settingsState,
                    onLoadFolders = { id -> viewModel.loadFoldersForTarget(id) },
                    onToggleFolder = { path, checked ->
                        viewModel.toggleFolder(target.id, path, checked)
                    },
                    onConfirmFolderPrompt = { choice ->
                        viewModel.confirmPendingFolderPrompt(choice)
                    },
                    onDismissFolderPrompt = {
                        viewModel.dismissPendingFolderPrompt()
                    },
                    onStripMotionPhotoChange = { enabled ->
                        viewModel.setStripMotionPhotoVideo(target.id, enabled)
                    },
                    onSkipRawDngChange = { enabled ->
                        viewModel.setSkipRawDng(target.id, enabled)
                    },
                    onBackgroundSyncChange = { enabled ->
                        viewModel.setBackgroundSyncEnabled(target.id, enabled)
                    },
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }

    // Mounted above the NavHost so an incomplete Day-1 choice can never be skipped.
    val mandatoryTarget = pendingDayOneTarget
    if (mandatoryTarget != null) {
        DayOneDialog(
            target = mandatoryTarget,
            state = dayOneState,
            liveProgress = progressByTarget[mandatoryTarget.id],
            onConfirm = { choice -> viewModel.applyDayOneChoice(mandatoryTarget.id, choice) },
        )
    }
}
