package com.midrive.gallery.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudQuota
import com.midrive.gallery.data.sync.SyncProgressCalculator
import com.midrive.gallery.domain.AlbumSummary
import com.midrive.gallery.domain.DeleteProgressPhase
import com.midrive.gallery.domain.DeleteProgressSnapshot
import com.midrive.gallery.domain.MediaCounts
import com.midrive.gallery.domain.SyncProgressSnapshot
import com.midrive.gallery.ui.theme.BothGreen
import com.midrive.gallery.ui.theme.CloudOnlyBlue
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.theme.LocalOnlyAmber
import com.midrive.gallery.ui.util.formatBytes
import com.midrive.gallery.ui.util.formatCompactCount
import com.midrive.gallery.ui.util.toCloudServiceName
import java.util.Locale

/**
 * Always-visible HyperOS-style live task progress card rendered directly on the Timeline.
 *
 * Replaces ambiguous spinners with:
 * - Determinate rounded progress bars + bold percentage pills for upload (batch + per-file),
 *   download, local space release, SHA-1 hashing, and cloud index backfill.
 * - Clean static pending-upload card with a 1-tap「立即上传」button when idle with pending items.
 * - Optional 1-tap「开启通知栏进度」chip on Android 13+ when notification permission isn't granted yet.
 */
@Composable
fun LiveTaskProgressCard(
    syncProgress: SyncProgressSnapshot,
    deleteProgress: DeleteProgressSnapshot?,
    mediaCounts: MediaCounts,
    cloudEngineMode: CloudEngineMode,
    hasNotificationPermission: Boolean,
    onRequestNotificationPermission: () -> Unit,
    onStartPendingUploadClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    val cloudName = cloudEngineMode.toCloudServiceName()

    val isActiveTask = deleteProgress != null ||
        syncProgress.isUploading ||
        syncProgress.isDownloading ||
        syncProgress.isHashing ||
        syncProgress.isSyncingCloudIndex ||
        syncProgress.isBackfillingCloud ||
        syncProgress.isScanningLocal

    val isIdlePendingUpload = !isActiveTask && syncProgress.pendingUploadCount > 0
    val isErrorOnly = !isActiveTask && !isIdlePendingUpload && !syncProgress.lastError.isNullOrBlank()

    if (!isActiveTask && !isIdlePendingUpload && !isErrorOnly) return

    val accentColor = when {
        isErrorOnly -> semantics.danger
        deleteProgress != null -> semantics.both
        syncProgress.isUploading -> HyperOsBlue
        syncProgress.isDownloading -> CloudOnlyBlue
        syncProgress.isHashing -> semantics.both
        syncProgress.isSyncingCloudIndex || syncProgress.isBackfillingCloud -> HyperOsBlue
        syncProgress.isScanningLocal -> HyperOsBlue
        isIdlePendingUpload -> LocalOnlyAmber
        else -> HyperOsBlue
    }

    val containerColor = when {
        isErrorOnly -> semantics.dangerContainer
        isIdlePendingUpload -> semantics.localOnlyContainer.copy(alpha = 0.55f)
        else -> semantics.cardSurface
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(
            width = 0.8.dp,
            color = accentColor.copy(alpha = if (isErrorOnly) 0.35f else 0.25f),
        ),
        shadowElevation = if (isActiveTask) 1.5.dp else 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when {
                deleteProgress != null -> {
                    val fraction = if (deleteProgress.total > 0) {
                        (deleteProgress.completed.toFloat() / deleteProgress.total.toFloat()).coerceIn(0f, 1f)
                    } else {
                        null
                    }
                    val phaseTitle = when (deleteProgress.phase) {
                        DeleteProgressPhase.VERIFYING_CLOUD -> "正在核验云端原件"
                        DeleteProgressPhase.RELEASING_LOCAL -> "正在安全释放本地空间"
                        DeleteProgressPhase.DELETING_CLOUD -> "正在删除云端副本"
                        DeleteProgressPhase.FINALIZING -> "正在刷新相册索引"
                    }
                    TaskProgressHeaderRow(
                        icon = Icons.Rounded.CleaningServices,
                        accent = semantics.both,
                        title = phaseTitle,
                        badgeText = fraction?.let { "${(it * 100).toInt()}%" } ?: "处理中",
                        showNotifyHint = !hasNotificationPermission,
                        onRequestNotificationPermission = onRequestNotificationPermission,
                    )
                    DeterminateOrIndeterminateBar(fraction = fraction, color = semantics.both)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = deleteProgress.currentFileName?.takeIf { it.isNotBlank() }
                                ?: "已完成 ${deleteProgress.completed} / ${deleteProgress.total} 项",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        val rightText = buildString {
                            if (deleteProgress.total > 0) {
                                append("${deleteProgress.completed}/${deleteProgress.total} 项")
                            }
                            if (deleteProgress.freedBytes > 0L) {
                                if (isNotEmpty()) append(" · ")
                                append("已腾出 ${formatBytes(deleteProgress.freedBytes)}")
                            }
                        }
                        if (rightText.isNotEmpty()) {
                            Text(
                                text = rightText,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = semantics.both,
                            )
                        }
                    }
                }

                syncProgress.isUploading -> {
                    val overall = SyncProgressCalculator.overallUploadFraction(
                        completedInBatch = syncProgress.uploadCompletedInBatch,
                        totalInBatch = syncProgress.uploadTotalInBatch,
                        currentFileFraction = syncProgress.currentUploadProgress,
                    )
                    val overallPct = (overall * 100f).toInt().coerceIn(0, 100)
                    val filePct = (syncProgress.currentUploadProgress * 100f).toInt().coerceIn(0, 100)
                    val totalBatch = syncProgress.uploadTotalInBatch.coerceAtLeast(1)
                    val currentIdx = (syncProgress.uploadCompletedInBatch + 1).coerceAtMost(totalBatch)

                    TaskProgressHeaderRow(
                        icon = Icons.Rounded.CloudUpload,
                        accent = HyperOsBlue,
                        title = if (syncProgress.uploadTotalInBatch > 1) {
                            "正在上传至$cloudName · 第 $currentIdx / $totalBatch 项"
                        } else {
                            "正在上传至$cloudName"
                        },
                        badgeText = "$overallPct%",
                        showNotifyHint = !hasNotificationPermission,
                        onRequestNotificationPermission = onRequestNotificationPermission,
                    )

                    // Bar 1: Overall batch progress
                    DeterminateOrIndeterminateBar(fraction = overall, color = HyperOsBlue, heightDp = 7)

                    // Bar 2: Per-file detail & sub-bar
                    val fileName = syncProgress.currentUploadFileName?.takeIf { it.isNotBlank() } ?: "准备上传…"
                    val hasLiveFileBytes = syncProgress.currentUploadBytes > 0L || syncProgress.currentUploadProgress > 0f
                    val bytesInfo = when {
                        hasLiveFileBytes && syncProgress.currentUploadTotalBytes > 0L ->
                            "${formatBytes(syncProgress.currentUploadBytes)} / ${formatBytes(syncProgress.currentUploadTotalBytes)} ($filePct%)"
                        syncProgress.currentUploadTotalBytes > 0L ->
                            "上传中 · ${formatBytes(syncProgress.currentUploadTotalBytes)}"
                        else -> "上传中…"
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "当前文件：$fileName",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = bytesInfo,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = HyperOsBlue,
                            )
                        }
                        if (syncProgress.uploadTotalInBatch > 1) {
                            DeterminateOrIndeterminateBar(
                                fraction = if (hasLiveFileBytes) {
                                    syncProgress.currentUploadProgress.coerceIn(0f, 1f)
                                } else {
                                    null
                                },
                                color = CloudOnlyBlue,
                                heightDp = 5,
                            )
                        }
                    }
                }

                syncProgress.isDownloading -> {
                    val hasDeterminate = syncProgress.currentDownloadTotalBytes > 0L || syncProgress.currentDownloadProgress > 0f
                    val frac = if (hasDeterminate) syncProgress.currentDownloadProgress.coerceIn(0f, 1f) else null
                    val pct = frac?.let { "${(it * 100f).toInt()}%" } ?: "下载中"
                    TaskProgressHeaderRow(
                        icon = Icons.Rounded.CloudDownload,
                        accent = CloudOnlyBlue,
                        title = "正在下载云端原图",
                        badgeText = pct,
                        showNotifyHint = !hasNotificationPermission,
                        onRequestNotificationPermission = onRequestNotificationPermission,
                    )
                    DeterminateOrIndeterminateBar(fraction = frac, color = CloudOnlyBlue, heightDp = 7)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = syncProgress.currentDownloadFileName ?: "原件下载中…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (syncProgress.currentDownloadTotalBytes > 0L) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${formatBytes(syncProgress.currentDownloadBytes)} / ${formatBytes(syncProgress.currentDownloadTotalBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = CloudOnlyBlue,
                            )
                        }
                    }
                }

                syncProgress.isHashing -> {
                    val frac = if (syncProgress.totalLocalToHash > 0) {
                        (syncProgress.hashedCount.toFloat() / syncProgress.totalLocalToHash.toFloat()).coerceIn(0f, 1f)
                    } else {
                        null
                    }
                    val pct = frac?.let { "${(it * 100f).toInt()}%" } ?: "校验中"
                    TaskProgressHeaderRow(
                        icon = Icons.Rounded.Fingerprint,
                        accent = semantics.both,
                        title = "Rust 硬件计算 SHA-1 去重指纹",
                        badgeText = pct,
                        showNotifyHint = !hasNotificationPermission,
                        onRequestNotificationPermission = onRequestNotificationPermission,
                    )
                    DeterminateOrIndeterminateBar(fraction = frac, color = semantics.both, heightDp = 7)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "精准比对本地与云端原件指纹，避免重复备份",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "${syncProgress.hashedCount} / ${syncProgress.totalLocalToHash} 项",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = semantics.both,
                        )
                    }
                }

                syncProgress.isSyncingCloudIndex || syncProgress.isBackfillingCloud -> {
                    val est = syncProgress.cloudBackfillTotalEstimate
                    val determinate = est > 0 && est >= syncProgress.syncedCloudCount
                    val frac = if (determinate) {
                        (syncProgress.syncedCloudCount.toFloat() / est.toFloat()).coerceIn(0f, 1f)
                    } else {
                        null
                    }
                    val badge = frac?.let { "${(it * 100f).toInt()}%" }
                        ?: if (syncProgress.syncedCloudCount > 0) "${formatCompactCount(syncProgress.syncedCloudCount)}项" else "同步中"
                    TaskProgressHeaderRow(
                        icon = Icons.Rounded.CloudSync,
                        accent = HyperOsBlue,
                        title = if (syncProgress.isBackfillingCloud) {
                            "正在后台补全全量${cloudName}索引"
                        } else {
                            "Rust 内核正在增量同步${cloudName}"
                        },
                        badgeText = badge,
                        showNotifyHint = !hasNotificationPermission,
                        onRequestNotificationPermission = onRequestNotificationPermission,
                    )
                    DeterminateOrIndeterminateBar(fraction = frac, color = HyperOsBlue, heightDp = 7)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (determinate) {
                                "已索引 ${syncProgress.syncedCloudCount} / $est 项云端媒体"
                            } else if (syncProgress.syncedCloudCount > 0) {
                                "已索引 ${syncProgress.syncedCloudCount} 项，持续拉取中…"
                            } else {
                                "正在与小米云服务器建立加密索引连接…"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                syncProgress.isScanningLocal -> {
                    TaskProgressHeaderRow(
                        icon = Icons.Rounded.PhotoLibrary,
                        accent = HyperOsBlue,
                        title = "正在扫描手机本地相册",
                        badgeText = if (syncProgress.scannedLocalCount > 0) {
                            "${formatCompactCount(syncProgress.scannedLocalCount)}项"
                        } else {
                            "扫描中"
                        },
                        showNotifyHint = false,
                        onRequestNotificationPermission = onRequestNotificationPermission,
                    )
                    DeterminateOrIndeterminateBar(fraction = null, color = HyperOsBlue, heightDp = 6)
                }

                isIdlePendingUpload -> {
                    val coverageFrac = SyncProgressCalculator.cloudBackupCoverageFraction(mediaCounts)
                    val coveragePct = String.format(Locale.US, "%.1f%%", coverageFrac * 100f)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(LocalOnlyAmber.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudUpload,
                                contentDescription = null,
                                tint = LocalOnlyAmber,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "待备份至$cloudName：${syncProgress.pendingUploadCount} 项",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = semantics.onLocalOnlyContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = "队列待命（未开始上传） · 全库已上云 $coveragePct",
                                style = MaterialTheme.typography.labelSmall,
                                color = semantics.onLocalOnlyContainer.copy(alpha = 0.85f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Button(
                            onClick = onStartPendingUploadClick,
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = HyperOsBlue,
                                contentColor = Color.White,
                            ),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text(
                                text = "立即上传",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    // Visual backup completion progress bar + optional notification permission hint
                    if (mediaCounts.allCount > 0) {
                        DeterminateOrIndeterminateBar(
                            fraction = coverageFrac,
                            color = semantics.both,
                            trackColor = LocalOnlyAmber.copy(alpha = 0.28f),
                            heightDp = 6,
                        )
                    }
                    if (!hasNotificationPermission) {
                        NotificationPermissionMiniBar(onClick = onRequestNotificationPermission)
                    }
                }

                isErrorOnly -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = semantics.danger,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = syncProgress.lastError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantics.onDangerContainer,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskProgressHeaderRow(
    icon: ImageVector,
    accent: Color,
    title: String,
    badgeText: String,
    showNotifyHint: Boolean,
    onRequestNotificationPermission: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (showNotifyHint) {
            Surface(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onRequestNotificationPermission),
                shape = CircleShape,
                color = LocalOnlyAmber.copy(alpha = 0.16f),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NotificationsActive,
                        contentDescription = null,
                        tint = LocalOnlyAmber,
                        modifier = Modifier.size(11.dp),
                    )
                    Text(
                        text = "通知栏",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = LocalOnlyAmber,
                    )
                }
            }
        }
        Surface(
            shape = CircleShape,
            color = accent.copy(alpha = 0.14f),
        ) {
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = accent,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun NotificationPermissionMiniBar(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.NotificationsActive,
            contentDescription = null,
            tint = HyperOsBlue,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = "开启通知权限后，可在系统通知栏实时查看上传 / 释放进度条",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "开启",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = HyperOsBlue,
        )
    }
}

@Composable
private fun DeterminateOrIndeterminateBar(
    fraction: Float?,
    color: Color,
    trackColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    heightDp: Int = 7,
) {
    if (fraction != null) {
        val animated by animateFloatAsState(
            targetValue = fraction.coerceIn(0f, 1f),
            animationSpec = tween(durationMillis = 220),
            label = "progress_bar",
        )
        LinearProgressIndicator(
            progress = { animated },
            modifier = Modifier
                .fillMaxWidth()
                .height(heightDp.dp)
                .clip(CircleShape),
            color = color,
            trackColor = trackColor,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
    } else {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .height(heightDp.dp)
                .clip(CircleShape),
            color = color,
            trackColor = trackColor,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
        )
    }
}

/**
 * Rich visual charts card displayed inside the expanded Cloud & Storage Dashboard:
 * 1. Library composition horizontal bar chart (Cloud Only / Releasable Both / Local Only) + protection rate.
 * 2. Vertical column bar chart comparing Xiaomi Gallery, Drive, Other Cloud, and Releasable Local space.
 */
@Composable
fun LibraryAndStorageChartsCard(
    mediaCounts: MediaCounts,
    quota: CloudQuota?,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    val totalItems = mediaCounts.allCount.coerceAtLeast(1)
    val coverageFrac = SyncProgressCalculator.cloudBackupCoverageFraction(mediaCounts)
    val coveragePct = String.format(Locale.US, "%.1f%%", coverageFrac * 100f)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = semantics.cardSurface,
        border = BorderStroke(1.dp, semantics.subtleDivider),
        shadowElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Section 1: Library status horizontal bar chart
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BarChart,
                            contentDescription = null,
                            tint = HyperOsBlue,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "照片库状态分布",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    StatusBadgeChip(
                        text = "云端保护率 $coveragePct",
                        containerColor = semantics.bothContainer,
                        contentColor = semantics.onBothContainer,
                    )
                }

                // Multi-segment stacked distribution bar
                val cloudFrac = (mediaCounts.cloudOnlyCount.toFloat() / totalItems).coerceIn(0f, 1f)
                val bothFrac = (mediaCounts.bothCount.toFloat() / totalItems).coerceIn(0f, 1f)
                val localFrac = (mediaCounts.localOnlyCount.toFloat() / totalItems).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Row(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
                        if (cloudFrac > 0.002f) {
                            Box(
                                modifier = Modifier
                                    .weight(cloudFrac)
                                    .fillMaxHeight()
                                    .background(CloudOnlyBlue),
                            )
                        }
                        if (bothFrac > 0.002f) {
                            Box(
                                modifier = Modifier
                                    .weight(bothFrac)
                                    .fillMaxHeight()
                                    .background(BothGreen),
                            )
                        }
                        if (localFrac > 0.002f) {
                            Box(
                                modifier = Modifier
                                    .weight(localFrac)
                                    .fillMaxHeight()
                                    .background(LocalOnlyAmber),
                            )
                        }
                        val rem = (1f - cloudFrac - bothFrac - localFrac).coerceAtLeast(0f)
                        if (rem > 0.001f) {
                            Spacer(modifier = Modifier.weight(rem))
                        }
                    }
                }

                // 3 clear horizontal comparison bars
                HorizontalDistributionBarRow(
                    label = "仅云端（已省空间）",
                    valueLabel = "${formatCompactCount(mediaCounts.cloudOnlyCount)} 项 · ${formatPercent(cloudFrac)}",
                    fraction = cloudFrac,
                    color = CloudOnlyBlue,
                )
                HorizontalDistributionBarRow(
                    label = "可释放（本地+云端）",
                    valueLabel = buildString {
                        append("${formatCompactCount(mediaCounts.bothCount)} 项 · ${formatPercent(bothFrac)}")
                        if (mediaCounts.releasableLocalBytes > 0L) {
                            append(" · ${formatBytes(mediaCounts.releasableLocalBytes)}")
                        }
                    },
                    fraction = bothFrac,
                    color = BothGreen,
                )
                HorizontalDistributionBarRow(
                    label = "仅本地（待备份）",
                    valueLabel = "${formatCompactCount(mediaCounts.localOnlyCount)} 项 · ${formatPercent(localFrac)}",
                    fraction = localFrac,
                    color = LocalOnlyAmber,
                )
            }

            // Section 2: Vertical column bar chart comparing cloud storage & local releasable space
            if (quota != null || mediaCounts.releasableLocalBytes > 0L) {
                val galleryBytes = quota?.galleryUsedBytes?.coerceAtLeast(0L) ?: 0L
                val driveBytes = quota?.driveUsedBytes?.coerceAtLeast(0L) ?: 0L
                val otherBytes = quota?.let {
                    (it.usedBytes - it.galleryUsedBytes - it.driveUsedBytes).coerceAtLeast(0L)
                } ?: 0L
                val releasableBytes = mediaCounts.releasableLocalBytes.coerceAtLeast(0L)

                val columns = listOf(
                    StorageBarDatum("云相册", galleryBytes, BothGreen),
                    StorageBarDatum("云盘", driveBytes, HyperOsBlue),
                    StorageBarDatum("其他云项", otherBytes, LocalOnlyAmber),
                    StorageBarDatum("本地可释放", releasableBytes, CloudOnlyBlue),
                )
                val maxBytes = columns.maxOf { it.bytes }.coerceAtLeast(1L)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "云空间与可释放空间柱状图",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // Bars + top value labels: strictly bottom-aligned on a shared pixel baseline
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(104.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            columns.forEach { datum ->
                                val rawRatio = (datum.bytes.toFloat() / maxBytes.toFloat()).coerceIn(0f, 1f)
                                val animatedRatio by animateFloatAsState(
                                    targetValue = rawRatio,
                                    animationSpec = tween(durationMillis = 360),
                                    label = "col_${datum.label}",
                                )
                                val barHeightDp = if (datum.bytes <= 0L) {
                                    4.dp
                                } else {
                                    (8f + animatedRatio * 70f).dp
                                }

                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Bottom,
                                ) {
                                    Text(
                                        text = formatBytes(datum.bytes),
                                        fontSize = 10.sp,
                                        lineHeight = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = datum.color,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center,
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(0.56f)
                                            .height(barHeightDp)
                                            .clip(
                                                RoundedCornerShape(
                                                    topStart = 8.dp,
                                                    topEnd = 8.dp,
                                                    bottomStart = 0.dp,
                                                    bottomEnd = 0.dp,
                                                ),
                                            )
                                            .background(datum.color),
                                    )
                                }
                            }
                        }

                        // Crisp shared horizontal baseline axis directly under all 4 bars
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(semantics.subtleDivider),
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        // Separate X-axis category label Row so every label sits on the exact same line
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            columns.forEach { datum ->
                                Text(
                                    text = datum.label,
                                    fontSize = 10.5.sp,
                                    lineHeight = 14.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class StorageBarDatum(
    val label: String,
    val bytes: Long,
    val color: Color,
)

@Composable
private fun HorizontalDistributionBarRow(
    label: String,
    valueLabel: String,
    fraction: Float,
    color: Color,
) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 320),
        label = "dist_$label",
    )
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(color),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            val fillWidth = if (fraction <= 0f) 0f else animated.coerceAtLeast(0.02f)
            if (fillWidth > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fillWidth)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(color),
                )
            }
        }
    }
}

/**
 * Top-albums releasable space bar chart rendered at the top of `AlbumsScreen`.
 */
@Composable
fun AlbumReclaimBarChartCard(
    albums: List<AlbumSummary>,
    totalReleasableBytes: Long,
    onSelectAlbum: (bucketName: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val topAlbums = albums
        .filter { it.releasableLocalBytes > 0L }
        .sortedByDescending { it.releasableLocalBytes }
        .take(5)
    if (topAlbums.isEmpty()) return

    val semantics = LocalGallerySemantics.current
    val maxAlbumBytes = topAlbums.first().releasableLocalBytes.coerceAtLeast(1L)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = semantics.cardSurface,
        border = BorderStroke(0.8.dp, semantics.both.copy(alpha = 0.28f)),
        shadowElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(semantics.bothContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BarChart,
                            contentDescription = null,
                            tint = semantics.both,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Column {
                        Text(
                            text = "各相册可释放空间排行",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "总计可腾出 ${formatBytes(totalReleasableBytes)} · 点击任意柱条进入瘦身",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                topAlbums.forEachIndexed { index, album ->
                    val frac = (album.releasableLocalBytes.toFloat() / maxAlbumBytes.toFloat()).coerceIn(0.04f, 1f)
                    val barColor = when (index) {
                        0 -> BothGreen
                        1 -> HyperOsBlue
                        2 -> CloudOnlyBlue
                        else -> LocalOnlyAmber
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelectAlbum(album.bucketName) }
                            .padding(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${index + 1}. ${album.bucketName} (${album.bothCount} 项)",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = formatBytes(album.releasableLocalBytes),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = barColor,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(frac)
                                    .fillMaxHeight()
                                    .clip(CircleShape)
                                    .background(barColor),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatPercent(fraction: Float): String =
    String.format(Locale.US, "%.1f%%", (fraction.coerceIn(0f, 1f) * 100f))
