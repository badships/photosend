package com.photosend.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.SyncProgress
import com.photosend.android.model.Target

/**
 * Mandatory non-dismissible Day-1 choice shown immediately after pairing a new receiver.
 */
@Composable
fun DayOneDialog(
    target: Target,
    state: DayOneUiState,
    liveProgress: SyncProgress?,
    onConfirm: (DayOneChoice) -> Unit,
) {
    var selectedChoice by rememberSaveable(target.id) {
        mutableStateOf(DayOneChoice.NEW_ONLY)
    }

    Dialog(
        onDismissRequest = { /* Mandatory choice cannot be dismissed. */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "首次同步方式必选弹窗" },
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "首次同步方式（必选）",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "已配对「${target.name}」。请选择如何处理手机上现有的照片和视频（绝不会删除手机原图）。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                DayOneOptionCard(
                    title = "仅同步新照片（推荐）",
                    description = "秒级建立本机目录快照（无需联网与读盘、零媒体上传），之后仅同步新拍摄内容。",
                    selected = selectedChoice == DayOneChoice.NEW_ONLY,
                    enabled = !state.isSubmitting,
                    onClick = { selectedChoice = DayOneChoice.NEW_ONLY },
                )

                DayOneOptionCard(
                    title = "同步全部已有照片",
                    description = "立即将默认目录（DCIM/Camera）中现有的全部照片和视频同步至接收端。",
                    selected = selectedChoice == DayOneChoice.ALL_EXISTING,
                    enabled = !state.isSubmitting,
                    onClick = { selectedChoice = DayOneChoice.ALL_EXISTING },
                )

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

                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = { onConfirm(selectedChoice) },
                    enabled = !state.isSubmitting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "确认首次同步方式" },
                ) {
                    Text(if (state.isSubmitting) "正在初始化…" else "确认并继续")
                }
            }
        }
    }
}

@Composable
internal fun DayOneOptionCard(
    title: String,
    description: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val border = if (selected) {
        BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        border = border,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
