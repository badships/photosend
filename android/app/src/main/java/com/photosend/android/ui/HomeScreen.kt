package com.photosend.android.ui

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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.photosend.android.model.SyncPhase
import com.photosend.android.model.SyncProgress
import com.photosend.android.model.Target
import com.photosend.android.update.AppUpdateUiState
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    targets: List<Target>,
    progressByTarget: Map<String, SyncProgress>,
    missingPermissions: List<String>,
    hasCoreMediaPermissions: Boolean,
    supportsInAppSelfUpdate: Boolean = false,
    updateState: AppUpdateUiState = AppUpdateUiState.Unsupported,
    onRequestPermissions: () -> Unit,
    onAddTarget: () -> Unit,
    onSyncTarget: (String) -> Unit,
    onSyncAllEligible: () -> Unit,
    onOpenSettings: (String) -> Unit,
    onDeleteTarget: (String) -> Unit,
    onDownloadAndInstallUpdate: () -> Unit = {},
    onDismissUpdate: () -> Unit = {},
    onOpenInstallPermissionSettings: () -> Unit = {},
) {
    var pendingDeleteTarget by remember { mutableStateOf<Target?>(null) }

    val hasEligibleTarget = targets.any { it.dayOneModeCompleted }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("PhotoSend") },
                actions = {
                    if (hasEligibleTarget && hasCoreMediaPermissions) {
                        TextButton(
                            onClick = onSyncAllEligible,
                            modifier = Modifier.semantics {
                                contentDescription = "同步全部已配置接收端"
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Sync,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("全部同步")
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAddTarget,
                icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                text = { Text("添加接收端") },
                modifier = Modifier.semantics {
                    contentDescription = "添加接收端"
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 12.dp,
                bottom = 96.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isVisibleHomeUpdateState(supportsInAppSelfUpdate, updateState)) {
                item(key = "app_update_banner", contentType = "app_update_banner") {
                    AppUpdateCard(
                        updateState = updateState,
                        onDownloadAndInstall = onDownloadAndInstallUpdate,
                        onDismiss = onDismissUpdate,
                        onOpenPermissionSettings = onOpenInstallPermissionSettings,
                    )
                }
            }

            if (missingPermissions.isNotEmpty()) {
                item(key = "permissions_banner") {
                    PermissionsCard(
                        missingPermissions = missingPermissions,
                        onRequestPermissions = onRequestPermissions,
                    )
                }
            }

            if (targets.isEmpty()) {
                item(key = "empty_state") {
                    EmptyTargetsCard(onAddTarget = onAddTarget)
                }
            } else {
                items(items = targets, key = { it.id }) { target ->
                    TargetCard(
                        target = target,
                        progress = progressByTarget[target.id],
                        hasCoreMediaPermissions = hasCoreMediaPermissions,
                        onRequestPermissions = onRequestPermissions,
                        onSyncClick = { onSyncTarget(target.id) },
                        onSettingsClick = { onOpenSettings(target.id) },
                        onDeleteClick = { pendingDeleteTarget = target },
                    )
                }
            }
        }
    }

    val targetToDelete = pendingDeleteTarget
    if (targetToDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteTarget = null },
            title = { Text("删除接收端？") },
            text = {
                Text(
                    "确定要移除「${targetToDelete.name}」吗？\n\n" +
                        "仅清除本机的配对信息、访问令牌和断点记录，绝不会删除手机上的任何原图或视频。",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteTarget(targetToDelete.id)
                        pendingDeleteTarget = null
                    },
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteTarget = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun AppUpdateCard(
    updateState: AppUpdateUiState,
    onDownloadAndInstall: () -> Unit,
    onDismiss: () -> Unit,
    onOpenPermissionSettings: () -> Unit,
) {
    val info = when (updateState) {
        is AppUpdateUiState.Available -> updateState.info
        is AppUpdateUiState.Downloading -> updateState.info
        is AppUpdateUiState.Verifying -> updateState.info
        is AppUpdateUiState.PermissionRequired -> updateState.info
        is AppUpdateUiState.ReadyToInstall -> updateState.info
        is AppUpdateUiState.Error -> updateState.availableUpdate
        else -> null
    } ?: return

    val title = when (updateState) {
        is AppUpdateUiState.Available -> "发现新版本 v${info.version}"
        is AppUpdateUiState.Downloading -> "正在下载 v${info.version}"
        is AppUpdateUiState.Verifying -> "正在校验 v${info.version}"
        is AppUpdateUiState.PermissionRequired -> "需要允许安装应用（v${info.version}）"
        is AppUpdateUiState.ReadyToInstall -> "准备安装 v${info.version}"
        is AppUpdateUiState.Error -> "更新失败（v${info.version}）"
        else -> return
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "应用更新提示" },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }

            when (updateState) {
                is AppUpdateUiState.Available -> {
                    val notes = info.releaseNotes.trim()
                    if (notes.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = notes,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onDownloadAndInstall) {
                            Text("下载并安装")
                        }
                        TextButton(onClick = onDismiss) {
                            Text(
                                text = "忽略此版本",
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                }

                is AppUpdateUiState.Downloading -> {
                    Spacer(modifier = Modifier.height(10.dp))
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
                            text = "${formatUpdateBytes(updateState.downloadedBytes)} / ${formatUpdateBytes(updateState.totalBytes)} ($percent%)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "已下载 ${formatUpdateBytes(updateState.downloadedBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }

                is AppUpdateUiState.Verifying -> {
                    Spacer(modifier = Modifier.height(10.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "正在校验安装包完整性…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }

                is AppUpdateUiState.PermissionRequired -> {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "请先在系统设置中开启「允许来自此来源的应用」，返回后可继续安装。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onOpenPermissionSettings) {
                            Text("前往授权")
                        }
                        OutlinedButton(onClick = onDownloadAndInstall) {
                            Text("继续安装")
                        }
                    }
                }

                is AppUpdateUiState.ReadyToInstall -> {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "安装包已校验通过，可继续启动系统安装器。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(onClick = onDownloadAndInstall) {
                        Text("继续安装")
                    }
                }

                is AppUpdateUiState.Error -> {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = updateState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onDownloadAndInstall) {
                            Text("重试")
                        }
                        TextButton(onClick = onDismiss) {
                            Text(
                                text = "忽略此版本",
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                }

                else -> Unit
            }
        }
    }
}

internal fun isVisibleHomeUpdateState(
    supportsInAppSelfUpdate: Boolean,
    state: AppUpdateUiState,
): Boolean {
    if (!supportsInAppSelfUpdate) return false
    return when (state) {
        is AppUpdateUiState.Available,
        is AppUpdateUiState.Downloading,
        is AppUpdateUiState.Verifying,
        is AppUpdateUiState.PermissionRequired,
        is AppUpdateUiState.ReadyToInstall,
        -> true

        is AppUpdateUiState.Error -> state.availableUpdate != null
        AppUpdateUiState.Unsupported,
        AppUpdateUiState.Idle,
        AppUpdateUiState.Checking,
        is AppUpdateUiState.UpToDate,
        -> false
    }
}

internal fun formatUpdateBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", safe / (1024.0 * 1024.0))
        safe >= 1024L -> String.format(Locale.ROOT, "%.1f KB", safe / 1024.0)
        else -> "$safe B"
    }
}

@Composable
private fun PermissionsCard(
    missingPermissions: List<String>,
    onRequestPermissions: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "需要授予只读权限",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "PhotoSend 仅读取相册与原始位置信息，绝不修改或删除手机原图。待授权：" +
                    missingPermissions.joinToString("、") { PermissionsHelper.permissionLabel(it) },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onRequestPermissions,
                modifier = Modifier.semantics {
                    contentDescription = "授予所需权限"
                },
            ) {
                Text("授予权限")
            }
        }
    }
}

@Composable
private fun EmptyTargetsCard(onAddTarget: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "尚未配对接收端",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "通过扫描接收端二维码或粘贴配对 JSON 连接同一局域网 / Tailscale 下的电脑。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(
                onClick = onAddTarget,
                modifier = Modifier.semantics {
                    contentDescription = "添加第一个接收端"
                },
            ) {
                Text("添加接收端")
            }
        }
    }
}

@Composable
private fun TargetCard(
    target: Target,
    progress: SyncProgress?,
    hasCoreMediaPermissions: Boolean,
    onRequestPermissions: () -> Unit,
    onSyncClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    val isSyncing = progress != null && progress.phase in setOf(
        SyncPhase.PROBING,
        SyncPhase.SCANNING,
        SyncPhase.BASELINING,
        SyncPhase.CHECKING,
        SyncPhase.UPLOADING,
    )

    val statusText = when {
        !target.dayOneModeCompleted -> "待首日选择"
        isSyncing -> syncPhaseLabel(progress!!.phase)
        progress?.phase == SyncPhase.FAILED -> "同步失败"
        progress?.phase == SyncPhase.COMPLETED -> "已完成"
        target.lastError != null -> "上次失败"
        target.lastSyncAt != null -> "已同步"
        else -> "就绪"
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "接收端 ${target.name}" },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = target.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                AssistChip(
                    onClick = {},
                    enabled = false,
                    label = { Text(statusText) },
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "LAN: ${target.lanHost}:${target.port}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!target.tailscaleHost.isNullOrBlank()) {
                Text(
                    text = "Tailscale: ${target.tailscaleHost}:${target.port}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            if (target.lastSyncAt != null) {
                Text(
                    text = "最近同步：${formatSyncTimestamp(target.lastSyncAt)}（${target.lastSyncedCount} 项）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "尚未完成同步",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val errorText = when {
                progress?.phase == SyncPhase.FAILED && !progress.message.isNullOrBlank() -> progress.message
                !target.lastError.isNullOrBlank() -> target.lastError
                else -> null
            }
            if (errorText != null && !isSyncing) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (isSyncing) {
                Spacer(modifier = Modifier.height(10.dp))
                val showDeterminate = progress.totalCount > 0 && progress.phase in setOf(
                    SyncPhase.BASELINING,
                    SyncPhase.CHECKING,
                    SyncPhase.UPLOADING,
                )
                if (showDeterminate) {
                    LinearProgressIndicator(
                        progress = { progress.fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Spacer(modifier = Modifier.height(4.dp))
                val detail = buildString {
                    append(syncPhaseLabel(progress.phase))
                    if (progress.totalCount > 0) {
                        val percent = (progress.fraction * 100f).toInt().coerceIn(0, 100)
                        append(" · 第 ${progress.currentIndex}/${progress.totalCount} 项 ($percent%)")
                    }
                    if (!progress.currentFilename.isNullOrBlank()) {
                        append(" · ${progress.currentFilename}")
                    }
                }
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = {
                        if (hasCoreMediaPermissions) {
                            onSyncClick()
                        } else {
                            onRequestPermissions()
                        }
                    },
                    enabled = target.dayOneModeCompleted && !isSyncing,
                    modifier = Modifier.semantics {
                        contentDescription = "立即同步 ${target.name}"
                    },
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (isSyncing) "同步中…" else "立即同步")
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onSettingsClick,
                        modifier = Modifier.semantics {
                            contentDescription = "目标设置：${target.name}"
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "设置",
                        )
                    }
                    IconButton(
                        onClick = onDeleteClick,
                        modifier = Modifier.semantics {
                            contentDescription = "删除目标：${target.name}"
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = "删除",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

internal fun syncPhaseLabel(phase: SyncPhase): String = when (phase) {
    SyncPhase.IDLE -> "就绪"
    SyncPhase.PROBING -> "探测连接"
    SyncPhase.SCANNING -> "扫描相册"
    SyncPhase.BASELINING -> "登记基线"
    SyncPhase.CHECKING -> "指纹查重"
    SyncPhase.UPLOADING -> "上传中"
    SyncPhase.COMPLETED -> "已完成"
    SyncPhase.FAILED -> "同步失败"
}

private val SYNC_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

internal fun formatSyncTimestamp(
    raw: String,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return try {
        OffsetDateTime.parse(trimmed)
            .atZoneSameInstant(zoneId)
            .format(SYNC_TIME_FORMATTER)
    } catch (e: DateTimeParseException) {
        trimmed
    }
}
