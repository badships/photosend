package com.photosend.android.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.photosend.android.model.DEFAULT_SELECTED_FOLDERS
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.SyncProgress
import com.photosend.android.model.Target

private val StringSetSaver = listSaver<Set<String>, String>(
    save = { it.toList() },
    restore = { it.toSet() },
)

/**
 * Step 3 full-screen mandatory Day-1 setup screen.
 * Combines folder selection and Day-1 sync mode into one atomic submission and blocks back press.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DayOneSetupScreen(
    target: Target,
    state: DayOneUiState,
    liveProgress: SyncProgress?,
    hasCoreMediaPermissions: Boolean,
    onRequestPermissions: () -> Unit,
    onLoadFolders: (String, Boolean) -> Unit,
    onClearError: () -> Unit,
    onConfirm: (DayOneChoice, Set<String>) -> Unit,
) {
    BackHandler(enabled = true) {
        // Mandatory Day-1 setup cannot be dismissed via back press.
    }

    var selectedFolders by rememberSaveable(target.id, stateSaver = StringSetSaver) {
        mutableStateOf(DEFAULT_SELECTED_FOLDERS)
    }
    var selectedChoice by rememberSaveable(target.id) {
        mutableStateOf(DayOneChoice.NEW_ONLY)
    }
    var previousHasPermission by remember(target.id) { mutableStateOf(hasCoreMediaPermissions) }

    LaunchedEffect(target.id) {
        onClearError()
        onLoadFolders(target.id, false)
    }

    LaunchedEffect(target.id, hasCoreMediaPermissions) {
        val justGranted = !previousHasPermission && hasCoreMediaPermissions
        previousHasPermission = hasCoreMediaPermissions
        if (justGranted) {
            onLoadFolders(target.id, true)
        }
    }

    val onToggleFolder = remember(target.id) {
        { path: String, checked: Boolean ->
            val updated = selectedFolders.toMutableSet()
            if (checked) {
                updated.add(path)
            } else {
                updated.remove(path)
            }
            selectedFolders = updated
        }
    }

    val onSelectNewOnly = remember(target.id) { { selectedChoice = DayOneChoice.NEW_ONLY } }
    val onSelectAllExisting = remember(target.id) { { selectedChoice = DayOneChoice.ALL_EXISTING } }
    val onRefreshFolders = remember(target.id, onLoadFolders) { { onLoadFolders(target.id, true) } }

    val selectionEmpty = selectedFolders.isEmpty()
    val controlsEnabled = !state.isSubmitting

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("首次同步配置") },
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 3.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (selectionEmpty) {
                        Text(
                            text = MainViewModel.EMPTY_FOLDER_SELECTION_ERROR,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    if (state.isSubmitting) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (liveProgress != null && liveProgress.totalCount > 0) {
                                LinearProgressIndicator(
                                    progress = { liveProgress.fraction },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(
                                    text = "${syncPhaseLabel(liveProgress.phase)} · 第 ${liveProgress.currentIndex}/${liveProgress.totalCount} 项",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                Text(
                                    text = liveProgress?.let { syncPhaseLabel(it.phase) } ?: "正在处理，请稍候…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    if (state.errorMessage != null) {
                        Text(
                            text = state.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    Button(
                        onClick = { onConfirm(selectedChoice, selectedFolders) },
                        enabled = controlsEnabled && !selectionEmpty,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "开始同步" },
                    ) {
                        Text(if (state.isSubmitting) "正在初始化…" else "开始同步")
                    }
                }
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .semantics { contentDescription = "首次同步配置页" },
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "intro", contentType = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "第 3/3 步 · 选择相册与首日方式",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "已配对「${target.name}」。请一次性勾选需要同步的相册目录，并选择如何处理现有照片（绝不会删除手机原图）。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (!hasCoreMediaPermissions) {
                item(key = "permission_card", contentType = "banner") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Outlined.WarningAmber,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "需要只读相册权限以加载全部目录",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                            Text(
                                text = "授权后将自动刷新真实相册列表，PhotoSend 仅读取照片和视频，绝不修改或删除原图。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Button(
                                onClick = onRequestPermissions,
                                enabled = controlsEnabled,
                            ) {
                                Text("授予只读权限")
                            }
                        }
                    }
                }
            }

            item(key = "folders_header", contentType = "section_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "1. 选择同步相册",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (state.isLoadingFolders) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        TextButton(
                            onClick = onRefreshFolders,
                            enabled = controlsEnabled,
                        ) {
                            Text("刷新")
                        }
                    }
                }
                if (state.folderError != null) {
                    Text(
                        text = state.folderError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            items(
                items = state.folderItems,
                key = { it.relativePath },
                contentType = { "folder_row" },
            ) { folder ->
                DayOneFolderRow(
                    item = folder,
                    checked = folder.relativePath in selectedFolders,
                    enabled = controlsEnabled,
                    onToggle = onToggleFolder,
                )
            }

            item(key = "mode_header", contentType = "section_header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text(
                        text = "2. 首日同步方式",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            item(key = "mode_new_only", contentType = "mode_option") {
                DayOneOptionCard(
                    title = "从现在起仅同步新照片（推荐，1 秒完成）",
                    description = "秒级建立所选目录本机快照（零联网、零读盘、零上传），之后仅同步新拍摄内容。",
                    selected = selectedChoice == DayOneChoice.NEW_ONLY,
                    enabled = controlsEnabled,
                    onClick = onSelectNewOnly,
                )
            }

            item(key = "mode_all_existing", contentType = "mode_option") {
                DayOneOptionCard(
                    title = "同步所选相册全部已有照片",
                    description = "立即将上述勾选目录中现有的全部照片和视频同步至接收端。",
                    selected = selectedChoice == DayOneChoice.ALL_EXISTING,
                    enabled = controlsEnabled,
                    onClick = onSelectAllExisting,
                )
            }

            item(key = "bottom_spacer", contentType = "spacer") {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun DayOneFolderRow(
    item: FolderOptionItem,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (String, Boolean) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onToggle(item.relativePath, !checked) },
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
                checked = checked,
                enabled = enabled,
                onCheckedChange = { isChecked -> onToggle(item.relativePath, isChecked) },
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
