package com.photosend.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.photosend.android.BuildConfig
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.Target
import com.photosend.android.update.AppUpdateUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TargetSettingsScreen(
    target: Target,
    settingsState: TargetSettingsUiState,
    supportsInAppSelfUpdate: Boolean = false,
    updateState: AppUpdateUiState = AppUpdateUiState.Unsupported,
    onLoadFolders: (String, Boolean) -> Unit,
    onToggleFolder: (String, Boolean) -> Unit,
    onConfirmFolderPrompt: (FolderEnableChoice) -> Unit,
    onDismissFolderPrompt: () -> Unit,
    onStripMotionPhotoChange: (Boolean) -> Unit,
    onSkipRawDngChange: (Boolean) -> Unit,
    onBackgroundSyncChange: (Boolean) -> Unit,
    onCheckForUpdates: () -> Unit = {},
    onDownloadAndInstallUpdate: () -> Unit = {},
    onOpenInstallPermissionSettings: () -> Unit = {},
    onBack: () -> Unit,
) {
    LaunchedEffect(target.id) {
        onLoadFolders(target.id, false)
    }

    val onRefreshFolders = remember(target.id, onLoadFolders) {
        { onLoadFolders(target.id, true) }
    }
    val stableOnToggleFolder = remember(onToggleFolder) { onToggleFolder }

    val pendingPrompt = settingsState.pendingFolderPrompt?.takeIf { it.targetId == target.id }
    if (pendingPrompt != null) {
        FolderEnableDialog(
            folder = pendingPrompt.folder,
            isSubmitting = settingsState.isApplyingFolderChoice,
            errorMessage = settingsState.folderActionError,
            onConfirm = onConfirmFolderPrompt,
            onDismiss = onDismissFolderPrompt,
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("${target.name} 设置") },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.semantics { contentDescription = "返回" },
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "media_options", contentType = "section_card") {
                SectionCard(title = "媒体选项") {
                    SettingSwitchRow(
                        title = "动态照片仅传静图",
                        description = "关闭时原样上传 Motion Photo 供接收端合成实况照片；开启后上传前安全剥离内嵌视频，仍以原图指纹防复活去重。",
                        checked = target.stripMotionPhotoVideo,
                        onCheckedChange = onStripMotionPhotoChange,
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    SettingSwitchRow(
                        title = "跳过 .dng RAW 文件",
                        description = "默认开启，自动跳过体积较大的 DNG 原始格式文件。",
                        checked = target.skipRawDng,
                        onCheckedChange = onSkipRawDngChange,
                    )
                }
            }

            item(key = "background_sync", contentType = "section_card") {
                SectionCard(title = "后台同步") {
                    SettingSwitchRow(
                        title = "尝试后台同步",
                        description = "默认关闭。仅在 Wi-Fi 且充电时尽力同步，不做强保活。",
                        checked = target.backgroundSyncEnabled,
                        onCheckedChange = onBackgroundSyncChange,
                    )
                }
            }

            item(key = "folders_header", contentType = "folders_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "同步目录（默认仅 DCIM/Camera）",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (settingsState.isLoadingFolders) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        TextButton(
                            onClick = onRefreshFolders,
                            enabled = !settingsState.isApplyingFolderChoice,
                        ) {
                            Text("刷新")
                        }
                    }
                }
                if (settingsState.folderError != null) {
                    Text(
                        text = settingsState.folderError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (pendingPrompt == null && settingsState.folderActionError != null) {
                    Text(
                        text = settingsState.folderActionError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            items(
                items = settingsState.folderItems,
                key = { it.relativePath },
                contentType = { "folder_row" },
            ) { folder ->
                FolderSelectionRow(
                    item = folder,
                    enabled = !settingsState.isApplyingFolderChoice,
                    onCheckedChange = stableOnToggleFolder,
                )
            }

            item(key = "safety_note", contentType = "safety_note") {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "说明：仅通过私网或 Tailscale 明文 HTTP 与接收端通信，绝不删除手机上的任何原图或视频。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            item(key = "about_and_version", contentType = "section_card") {
                AboutAndVersionCard(
                    supportsInAppSelfUpdate = supportsInAppSelfUpdate,
                    updateState = updateState,
                    onCheckForUpdates = onCheckForUpdates,
                    onDownloadAndInstallUpdate = onDownloadAndInstallUpdate,
                    onOpenInstallPermissionSettings = onOpenInstallPermissionSettings,
                )
            }
        }
    }
}

@Composable
private fun AboutAndVersionCard(
    supportsInAppSelfUpdate: Boolean,
    updateState: AppUpdateUiState,
    onCheckForUpdates: () -> Unit,
    onDownloadAndInstallUpdate: () -> Unit,
    onOpenInstallPermissionSettings: () -> Unit,
) {
    SectionCard(title = "关于与版本") {
        val channelLabel = if (supportsInAppSelfUpdate) "直装版" else "Google Play 版"
        Text(
            text = "PhotoSend v${BuildConfig.VERSION_NAME}（$channelLabel）",
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
        )

        if (!supportsInAppSelfUpdate) {
            return@SectionCard
        }

        val isBusy = updateState is AppUpdateUiState.Checking ||
            updateState is AppUpdateUiState.Downloading ||
            updateState is AppUpdateUiState.Verifying

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onCheckForUpdates,
                enabled = !isBusy,
            ) {
                Text(if (updateState is AppUpdateUiState.Checking) "检查中…" else "检查更新")
            }
            if (updateState is AppUpdateUiState.Checking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            }
        }

        when (updateState) {
            AppUpdateUiState.Checking -> {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "正在检查更新…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            is AppUpdateUiState.UpToDate -> {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "当前已是最新版本（v${updateState.currentVersion}）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            is AppUpdateUiState.Available -> {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "发现新版本 v${updateState.info.version}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
                val notes = updateState.info.releaseNotes.trim()
                if (notes.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = onDownloadAndInstallUpdate) {
                    Text("下载并安装")
                }
            }

            is AppUpdateUiState.Downloading -> {
                Spacer(modifier = Modifier.height(8.dp))
                if (updateState.totalBytes > 0L) {
                    val fraction = (updateState.downloadedBytes.toFloat() / updateState.totalBytes.toFloat())
                        .coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    val percent = (fraction * 100f).toInt().coerceIn(0, 100)
                    Text(
                        text = "正在下载 v${updateState.info.version} · ${formatUpdateBytes(updateState.downloadedBytes)} / ${formatUpdateBytes(updateState.totalBytes)} ($percent%)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "正在下载 v${updateState.info.version} · 已下载 ${formatUpdateBytes(updateState.downloadedBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            is AppUpdateUiState.Verifying -> {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "正在校验安装包完整性…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            is AppUpdateUiState.PermissionRequired -> {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "请先在系统设置中开启「允许来自此来源的应用」，返回后可继续安装。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(onClick = onOpenInstallPermissionSettings) {
                        Text("前往授权")
                    }
                    OutlinedButton(onClick = onDownloadAndInstallUpdate) {
                        Text("继续安装")
                    }
                }
            }

            is AppUpdateUiState.ReadyToInstall -> {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "安装包已校验通过，可继续启动系统安装器。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = onDownloadAndInstallUpdate) {
                    Text("继续安装")
                }
            }

            is AppUpdateUiState.Error -> {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = updateState.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                if (updateState.availableUpdate != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(onClick = onDownloadAndInstallUpdate) {
                        Text("重试")
                    }
                }
            }

            AppUpdateUiState.Unsupported,
            AppUpdateUiState.Idle,
            -> Unit
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = title },
        )
    }
}

@Composable
private fun FolderEnableDialog(
    folder: MediaFolderInfo,
    isSubmitting: Boolean,
    errorMessage: String?,
    onConfirm: (FolderEnableChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedChoice by rememberSaveable(folder.relativePath) {
        mutableStateOf(FolderEnableChoice.NEW_ONLY)
    }

    Dialog(
        onDismissRequest = {
            if (!isSubmitting) {
                onDismiss()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = !isSubmitting,
            dismissOnClickOutside = !isSubmitting,
        ),
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "新增同步目录方式选择弹窗" },
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "添加目录「${folder.displayName}」",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "目录 ${folder.relativePath} 当前有 ${folder.itemCount} 项。请选择如何处理其中现有文件。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                DayOneOptionCard(
                    title = "仅同步以后新增（推荐）",
                    description = "秒级建立该目录现有 ${folder.itemCount} 项的本机快照（零读盘、零上传），之后仅同步新增内容。",
                    selected = selectedChoice == FolderEnableChoice.NEW_ONLY,
                    enabled = !isSubmitting,
                    onClick = { selectedChoice = FolderEnableChoice.NEW_ONLY },
                )

                DayOneOptionCard(
                    title = "同步现有 ${folder.itemCount} 项",
                    description = "不改动既有基线，直接勾选该目录并在下次同步时上传其中现有内容。",
                    selected = selectedChoice == FolderEnableChoice.INCLUDE_EXISTING,
                    enabled = !isSubmitting,
                    onClick = { selectedChoice = FolderEnableChoice.INCLUDE_EXISTING },
                )

                if (isSubmitting) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = "正在处理，请稍候…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (errorMessage != null) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !isSubmitting,
                    ) {
                        Text("取消")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = { onConfirm(selectedChoice) },
                        enabled = !isSubmitting,
                        modifier = Modifier.semantics { contentDescription = "确认添加目录方式" },
                    ) {
                        Text(if (isSubmitting) "正在处理…" else "确认")
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderSelectionRow(
    item: FolderOptionItem,
    enabled: Boolean,
    onCheckedChange: (String, Boolean) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(item.relativePath, !item.selected) },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = item.selected,
                enabled = enabled,
                onCheckedChange = { checked -> onCheckedChange(item.relativePath, checked) },
                modifier = Modifier.semantics {
                    contentDescription = "目录 ${item.relativePath}"
                },
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (item.isDefault) "${item.displayName}（默认）" else item.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = item.relativePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (item.itemCount > 0) {
                Text(
                    text = "${item.itemCount} 项",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
