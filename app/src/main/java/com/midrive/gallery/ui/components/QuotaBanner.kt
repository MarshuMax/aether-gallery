package com.midrive.gallery.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudQuota
import com.midrive.gallery.domain.AccountUiState
import com.midrive.gallery.domain.SyncProgressSnapshot
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.util.formatBytes
import com.midrive.gallery.ui.util.formatRelativeTime
import com.midrive.gallery.ui.util.maskUserId
import com.midrive.gallery.ui.util.toCloudServiceName
import com.midrive.gallery.ui.util.toShortEngineLabel

@Composable
fun QuotaBanner(
    accountState: AccountUiState,
    syncProgress: SyncProgressSnapshot,
    showHyperOsWarning: Boolean,
    onLoginClick: () -> Unit,
    onRefreshQuotaClick: () -> Unit,
    onDismissHyperOsWarning: () -> Unit,
    modifier: Modifier = Modifier,
    mediaCounts: com.midrive.gallery.domain.MediaCounts = com.midrive.gallery.domain.MediaCounts(),
    cloudEngineMode: CloudEngineMode = CloudEngineMode.XIAOMI_GALLERY,
    onEngineClick: (() -> Unit)? = null,
) {
    val semantics = LocalGallerySemantics.current

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!accountState.isLoggedIn) {
            LoggedOutCloudCard(
                cloudEngineMode = cloudEngineMode,
                onEngineClick = onEngineClick,
                onLoginClick = onLoginClick,
            )
        } else {
            LoggedInQuotaCard(
                accountState = accountState,
                syncProgress = syncProgress,
                cloudEngineMode = cloudEngineMode,
                onEngineClick = onEngineClick,
                onLoginClick = onLoginClick,
                onRefreshQuotaClick = onRefreshQuotaClick,
            )
        }

        // Visual library distribution progress bars & vertical storage bar chart
        if (mediaCounts.allCount > 0 || accountState.quota != null) {
            LibraryAndStorageChartsCard(
                mediaCounts = mediaCounts,
                quota = accountState.quota,
            )
        }

        // E2EE warning banner
        val showE2ee = accountState.e2eeWarning || (accountState.quota?.e2eeEnabled == true)
        AnimatedVisibility(
            visible = showE2ee,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = semantics.dangerContainer,
                border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.35f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        tint = semantics.danger,
                        modifier = Modifier.padding(top = 2.dp).size(20.dp),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "检测到端到端加密（高级数据保护）已开启",
                            style = MaterialTheme.typography.titleSmall,
                            color = semantics.onDangerContainer,
                        )
                        Text(
                            text = "当前小米账号开启了高级数据保护，第三方云服务明文接口读取与上传可能受限。请检查小米云服务安全设置。",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantics.onDangerContainer.copy(alpha = 0.9f),
                        )
                    }
                }
            }
        }

        // Dismissible HyperOS stock gallery conflict guard banner
        AnimatedVisibility(
            visible = showHyperOsWarning,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = semantics.localOnlyContainer,
                border = BorderStroke(1.dp, semantics.localOnly.copy(alpha = 0.35f)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = semantics.localOnly,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (cloudEngineMode == CloudEngineMode.XIAOMI_GALLERY) {
                                "小米云相册模式：无需关闭系统相册云同步"
                            } else {
                                "HyperOS 防冲突提示：小米云盘独立管理说明"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = semantics.onLocalOnlyContainer,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        text = if (cloudEngineMode == CloudEngineMode.XIAOMI_GALLERY) {
                            "保持系统小米相册开启云同步即可：本应用「仅删本地」采用小米原生云释放（先核验云端原件，再隐藏归零释放本地原图/视频、不进回收站），系统相册自动回显官方 ☁️ 缩略图且「更多 → 下载原文件」随时无损还原。"
                        } else {
                            "当前处于小米云盘模式：照片独立备份在 /PhotoVault/ 目录，与系统相册完全隔离，不关系统相册云同步也不会互相干扰。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = semantics.onLocalOnlyContainer.copy(alpha = 0.92f),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = onDismissHyperOsWarning,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "我知道了",
                                color = semantics.onLocalOnlyContainer,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoggedOutCloudCard(
    cloudEngineMode: CloudEngineMode,
    onEngineClick: (() -> Unit)?,
    onLoginClick: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = semantics.cardSurface,
        border = BorderStroke(1.dp, semantics.subtleDivider),
        shadowElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudSync,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "连接${cloudEngineMode.toCloudServiceName()}",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "支持云相册/云盘双引擎与三选一安全删除",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = onLoginClick,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = HyperOsBlue),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Login,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("登录", style = MaterialTheme.typography.labelLarge)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "当前云端引擎",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CloudEngineBadgeChip(
                    engineMode = cloudEngineMode,
                    onClick = onEngineClick,
                )
            }
        }
    }
}

@Composable
private fun LoggedInQuotaCard(
    accountState: AccountUiState,
    syncProgress: SyncProgressSnapshot,
    cloudEngineMode: CloudEngineMode,
    onEngineClick: (() -> Unit)?,
    onLoginClick: () -> Unit,
    onRefreshQuotaClick: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    val quota = accountState.quota

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = semantics.cardSurface,
        border = BorderStroke(1.dp, semantics.subtleDivider),
        shadowElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Top header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(semantics.cloudOnlyContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Cloud,
                        contentDescription = null,
                        tint = semantics.cloudOnly,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "小米云空间",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        StatusBadgeChip(
                            text = when {
                                accountState.sessionExpired -> "会话已过期"
                                accountState.hasLongLivedPassToken -> "30天免登"
                                else -> "临时会话"
                            },
                            containerColor = when {
                                accountState.sessionExpired -> semantics.dangerContainer
                                accountState.hasLongLivedPassToken -> semantics.bothContainer
                                else -> semantics.localOnlyContainer
                            },
                            contentColor = when {
                                accountState.sessionExpired -> semantics.onDangerContainer
                                accountState.hasLongLivedPassToken -> semantics.onBothContainer
                                else -> semantics.onLocalOnlyContainer
                            },
                        )
                    }
                    val lastSyncText = syncProgress.lastSyncTimeMs?.let { "上次同步 ${formatRelativeTime(it)}" }
                        ?: "账号 ${maskUserId(accountState.userId)}"
                    Text(
                        text = lastSyncText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                CloudEngineBadgeChip(
                    engineMode = cloudEngineMode,
                    onClick = onEngineClick,
                )
                IconButton(
                    onClick = onRefreshQuotaClick,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新容量",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            // Quota bar
            if (quota != null) {
                QuotaUsageBar(quota = quota)
            } else {
                Text(
                    text = "正在获取小米云空间容量，点击右上角可手动刷新",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Expired session quick relogin strip
            if (accountState.sessionExpired) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = semantics.dangerContainer,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = semantics.danger,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "登录凭证已失效，请重新登录以恢复云端同步",
                                style = MaterialTheme.typography.bodySmall,
                                color = semantics.onDangerContainer,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onLoginClick,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("重新登录", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CloudEngineBadgeChip(
    engineMode: CloudEngineMode,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    val isGallery = engineMode == CloudEngineMode.XIAOMI_GALLERY
    val containerColor = if (isGallery) semantics.cloudOnlyContainer else semantics.bothContainer
    val contentColor = if (isGallery) semantics.onCloudOnlyContainer else semantics.onBothContainer
    val borderColor = if (isGallery) semantics.cloudOnly.copy(alpha = 0.35f) else semantics.both.copy(alpha = 0.35f)
    val icon = if (isGallery) Icons.Rounded.PhotoLibrary else Icons.Rounded.Folder

    Surface(
        modifier = modifier
            .clip(CircleShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = CircleShape,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = engineMode.toShortEngineLabel(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
                maxLines = 1,
                softWrap = false,
            )
            if (onClick != null) {
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = "切换云端引擎",
                    tint = contentColor,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
fun CloudEngineOptionCard(
    mode: CloudEngineMode,
    selected: Boolean,
    backupRootFolderName: String = "PhotoVault",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    val isGallery = mode == CloudEngineMode.XIAOMI_GALLERY
    val title = if (isGallery) "小米云相册模式（推荐）" else "小米云盘模式（纯网盘）"
    val subtitle = if (isGallery) {
        "直连 i.mi.com 云相册：上传后手机自带「小米相册」自动回显 20–30KB 低清缩略图，右下角可点「下载原图」；与官方相册共享云空间。"
    } else {
        "独立存储于小米云盘 /$backupRootFolderName/ 目录，与系统相册完全隔离，支持独立回收站与极速目录同步。"
    }
    val accent = if (isGallery) semantics.cloudOnly else semantics.both
    val containerColor = if (selected) {
        if (isGallery) semantics.cloudOnlyContainer.copy(alpha = 0.55f) else semantics.bothContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) accent else semantics.subtleDivider,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(
                selected = selected,
                onClick = onClick,
                modifier = Modifier.size(22.dp).padding(top = 2.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = if (isGallery) Icons.Rounded.PhotoLibrary else Icons.Rounded.Folder,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(17.dp),
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudEngineSwitcherSheet(
    currentMode: CloudEngineMode,
    backupRootFolderName: String = "PhotoVault",
    onSelectMode: (CloudEngineMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "切换云端引擎模式",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "双引擎随时无损切换，自动重新同步对应的云端照片索引",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            CloudEngineOptionCard(
                mode = CloudEngineMode.XIAOMI_GALLERY,
                selected = currentMode == CloudEngineMode.XIAOMI_GALLERY,
                backupRootFolderName = backupRootFolderName,
                onClick = {
                    onSelectMode(CloudEngineMode.XIAOMI_GALLERY)
                    onDismiss()
                },
            )

            CloudEngineOptionCard(
                mode = CloudEngineMode.XIAOMI_DRIVE,
                selected = currentMode == CloudEngineMode.XIAOMI_DRIVE,
                backupRootFolderName = backupRootFolderName,
                onClick = {
                    onSelectMode(CloudEngineMode.XIAOMI_DRIVE)
                    onDismiss()
                },
            )
        }
    }
}

@Composable
fun QuotaUsageBar(
    quota: CloudQuota,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    val total = quota.totalBytes.coerceAtLeast(1L).toFloat()
    val usedFraction = (quota.usedBytes.toFloat() / total).coerceIn(0f, 1f)
    val driveFraction = (quota.driveUsedBytes.toFloat() / total).coerceIn(0f, usedFraction)
    val galleryFraction = (quota.galleryUsedBytes.toFloat() / total).coerceIn(0f, (usedFraction - driveFraction).coerceAtLeast(0f))
    val otherFraction = (usedFraction - driveFraction - galleryFraction).coerceAtLeast(0f)
    val percent = (usedFraction * 100f).toInt().coerceIn(0, 100)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = formatBytes(quota.usedBytes),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = " / ${formatBytes(quota.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 1.dp),
                )
            }
            Text(
                text = "已用 $percent%",
                style = MaterialTheme.typography.labelMedium,
                color = if (percent >= 90) semantics.danger else MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }

        // Segmented rounded progress track
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Row(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
                if (driveFraction > 0.002f) {
                    Box(
                        modifier = Modifier
                            .weight(driveFraction)
                            .fillMaxHeight()
                            .background(HyperOsBlue),
                    )
                }
                if (galleryFraction > 0.002f) {
                    Box(
                        modifier = Modifier
                            .weight(galleryFraction)
                            .fillMaxHeight()
                            .background(semantics.both),
                    )
                }
                if (otherFraction > 0.002f) {
                    Box(
                        modifier = Modifier
                            .weight(otherFraction)
                            .fillMaxHeight()
                            .background(semantics.localOnly),
                    )
                }
                val remaining = (1f - driveFraction - galleryFraction - otherFraction).coerceAtLeast(0f)
                if (remaining > 0.001f) {
                    Spacer(modifier = Modifier.weight(remaining))
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LegendDotText(
                    color = HyperOsBlue,
                    text = "云盘 ${formatBytes(quota.driveUsedBytes)}",
                )
                LegendDotText(
                    color = semantics.both,
                    text = "云相册 ${formatBytes(quota.galleryUsedBytes)}",
                )
            }
            Text(
                text = "剩余 ${formatBytes(quota.availableBytes)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LegendDotText(color: Color, text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun StatusBadgeChip(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = containerColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
