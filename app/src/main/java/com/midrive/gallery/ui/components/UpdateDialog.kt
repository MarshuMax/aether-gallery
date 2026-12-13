package com.midrive.gallery.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.midrive.gallery.data.update.AppUpdateManager
import com.midrive.gallery.domain.AppUpdateInfo
import com.midrive.gallery.domain.AppUpdateManagerApi
import com.midrive.gallery.domain.AppUpdateUiState
import com.midrive.gallery.domain.ManualCheckFeedback
import com.midrive.gallery.domain.UpdatePhase
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.util.ApkInstaller
import com.midrive.gallery.ui.util.formatBytes
import java.io.File

/**
 * Top-level update host mounted once inside the app's navigation root.
 * Triggers silent launch update checking, bridges install requests to Android's package
 * installer (including unknown-app-source permission flow), and renders [UpdateDialog].
 */
@Composable
fun UpdateHost(updateManager: AppUpdateManagerApi) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by updateManager.uiState.collectAsStateWithLifecycle()

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        updateManager.onInstallPermissionResult(ApkInstaller.canRequestPackageInstalls(context))
    }

    fun launchOrRequestInstall(
        info: AppUpdateInfo,
        apkFile: File,
        sha256Verified: Boolean,
    ) {
        if (!ApkInstaller.canRequestPackageInstalls(context)) {
            updateManager.onInstallPermissionRequired(info, apkFile, sha256Verified)
            return
        }
        ApkInstaller.launchInstallApk(context, apkFile).onFailure { err ->
            updateManager.reportInstallError(
                err.message?.takeIf { it.isNotBlank() } ?: "拉起系统安装器失败，请尝试在浏览器下载安装",
            )
        }
    }

    LaunchedEffect(Unit) {
        updateManager.checkForUpdateOnLaunch()
    }

    // Automatically resume installation if user granted unknown-app-source permission manually
    // via system Settings and returned through Recents/Home instead of the activity result callback.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (updateManager.uiState.value.phase is UpdatePhase.AwaitingInstallPermission &&
            ApkInstaller.canRequestPackageInstalls(context)
        ) {
            updateManager.onInstallPermissionResult(true)
        }
    }

    // Collect buffered install requests ONLY while RESUMED so background downloads are never
    // silently dropped by Android 10-16 Background Activity Launch restrictions.
    LaunchedEffect(updateManager, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            updateManager.installRequests.collect { apkFile ->
                val currentState = updateManager.uiState.value
                val info = currentState.availableUpdateInfo
                val sha256Verified = (currentState.phase as? UpdatePhase.ReadyToInstall)?.sha256Verified ?: false
                if (!ApkInstaller.canRequestPackageInstalls(context)) {
                    if (info != null) {
                        updateManager.onInstallPermissionRequired(info, apkFile, sha256Verified)
                    } else {
                        updateManager.reportInstallError("需要授予「安装未知应用」权限才能拉起系统安装器")
                    }
                } else {
                    ApkInstaller.launchInstallApk(context, apkFile).onFailure { err ->
                        updateManager.reportInstallError(
                            err.message?.takeIf { it.isNotBlank() } ?: "拉起系统安装器失败，请尝试在浏览器下载安装",
                        )
                    }
                }
            }
        }
    }

    if (uiState.showDialog && uiState.phase != UpdatePhase.Idle) {
        UpdateDialog(
            uiState = uiState,
            onDismiss = updateManager::dismissDialog,
            onStartDownload = updateManager::startDownload,
            onCancelDownload = updateManager::cancelDownload,
            onInstallNow = { info, apkFile, sha256Verified ->
                launchOrRequestInstall(info, apkFile, sha256Verified)
            },
            onRequestInstallPermission = {
                if (ApkInstaller.canRequestPackageInstalls(context)) {
                    updateManager.onInstallPermissionResult(true)
                } else {
                    runCatching {
                        unknownSourcesLauncher.launch(
                            ApkInstaller.createManageUnknownAppSourcesIntent(context),
                        )
                    }.onFailure {
                        updateManager.reportInstallError("无法打开系统安装权限设置，请手动在系统设置中允许安装未知应用")
                    }
                }
            },
            onOpenBrowser = { url ->
                ApkInstaller.openUrlInBrowser(context, url).onFailure {
                    updateManager.reportInstallError("无法打开系统浏览器，请手动访问 GitHub Releases 下载")
                }
            },
            onRecheck = updateManager::checkForUpdateManually,
        )
    }
}

/**
 * HyperOS 4 Material 3 update dialog supporting release inspection, streaming download progress,
 * SHA-256 verification feedback, unknown-app-source permission prompt, and browser fallback.
 */
@Composable
fun UpdateDialog(
    uiState: AppUpdateUiState,
    onDismiss: () -> Unit,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstallNow: (info: AppUpdateInfo, apkFile: File, sha256Verified: Boolean) -> Unit,
    onRequestInstallPermission: () -> Unit,
    onOpenBrowser: (url: String) -> Unit,
    onRecheck: () -> Unit = {},
) {
    val semantics = LocalGallerySemantics.current
    val phase = uiState.phase
    if (phase == UpdatePhase.Idle) return

    val info = uiState.availableUpdateInfo
    val isRechecking = uiState.manualFeedback is ManualCheckFeedback.Checking
    val dismissOnOutside = phase !is UpdatePhase.Verifying && phase !is UpdatePhase.PreparingDownload
    val dismissOnBack = phase !is UpdatePhase.Verifying

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = dismissOnBack,
            dismissOnClickOutside = dismissOnOutside,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = semantics.cardSurface,
            border = BorderStroke(1.dp, semantics.subtleDivider),
            tonalElevation = 4.dp,
            shadowElevation = 12.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Header
                UpdateDialogHeader(
                    currentVersionName = uiState.currentVersionName,
                    phase = phase,
                    info = info,
                )

                // APK asset strip (filename + size)
                val apkAsset = info?.apkAsset
                if (apkAsset != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, semantics.subtleDivider),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Android,
                                contentDescription = null,
                                tint = semantics.both,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = apkAsset.name,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (apkAsset.sizeBytes > 0L) {
                                Text(
                                    text = formatBytes(apkAsset.sizeBytes),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                // Scrollable clean changelog box
                if (info != null &&
                    info.changelog.isNotBlank() &&
                    phase !is UpdatePhase.AwaitingInstallPermission &&
                    phase !is UpdatePhase.Error
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, semantics.subtleDivider),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp, max = 160.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "更新内容",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = info.changelog,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                // Phase-specific status & action controls
                when (phase) {
                    is UpdatePhase.Available -> {
                        val canDirectDownload = phase.info.apkAsset != null && !phase.info.apkAsset.isUnsigned
                        if (!canDirectDownload) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = semantics.localOnlyContainer,
                                border = BorderStroke(1.dp, semantics.localOnly.copy(alpha = 0.35f)),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = semantics.localOnly,
                                        modifier = Modifier.size(17.dp).padding(top = 1.dp),
                                    )
                                    Text(
                                        text = if (phase.info.apkAsset?.isUnsigned == true) {
                                            "该版本仅提供未签名 APK，Android 系统无法直接覆盖安装，请前往浏览器查看发布说明。"
                                        } else {
                                            "该版本暂未附带可直接安装的 APK，请前往 GitHub Releases 浏览器页面查看。"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = semantics.onLocalOnlyContainer,
                                    )
                                }
                            }

                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = onDismiss,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text("稍后再说")
                                    }
                                    Button(
                                        onClick = { onOpenBrowser(phase.info.htmlUrl) },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1.25f),
                                    ) {
                                        Text("在浏览器下载", fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                TextButton(
                                    onClick = onRecheck,
                                    enabled = !isRechecking,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    if (isRechecking) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(15.dp),
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = if (isRechecking) "正在重新检查…" else "重新检查",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        } else {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = onDismiss,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text("稍后再说")
                                    }
                                    Button(
                                        onClick = onStartDownload,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1.25f),
                                    ) {
                                        Text("立即更新", fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                TextButton(
                                    onClick = { onOpenBrowser(phase.info.htmlUrl) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.OpenInBrowser,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "浏览器下载",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    is UpdatePhase.PreparingDownload -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(CircleShape),
                            )
                            Text(
                                text = "正在获取校验信息并准备下载…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = onCancelDownload,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("取消下载")
                            }
                            FilledTonalButton(
                                onClick = onDismiss,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("后台继续")
                            }
                        }
                    }

                    is UpdatePhase.Downloading -> {
                        val progress = phase.progress
                        val fraction = progress.fraction
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (fraction != null) {
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(CircleShape),
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(CircleShape),
                                )
                            }
                            val progressLabel = if (fraction != null) {
                                val percent = (fraction * 100f).toInt().coerceIn(0, 100)
                                "${formatBytes(progress.downloadedBytes)} / ${formatBytes(progress.totalBytes)} · $percent%"
                            } else {
                                "已下载 ${formatBytes(progress.downloadedBytes)}"
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "正在下载更新包",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = progressLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = onCancelDownload,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("取消下载")
                            }
                            FilledTonalButton(
                                onClick = onDismiss,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("后台继续")
                            }
                        }
                    }

                    is UpdatePhase.Verifying -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(CircleShape),
                                color = semantics.both,
                            )
                            Text(
                                text = "正在校验安装包 SHA-256…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    is UpdatePhase.ReadyToInstall -> {
                        if (phase.sha256Verified) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = semantics.bothContainer,
                                border = BorderStroke(1.dp, semantics.both.copy(alpha = 0.35f)),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.VerifiedUser,
                                        contentDescription = null,
                                        tint = semantics.both,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Text(
                                        text = "SHA-256 完整性校验已通过，可安全安装",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = semantics.onBothContainer,
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = "安装包已下载完成（该发布未附带 SHA-256 校验文件）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = onDismiss,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("稍后")
                            }
                            Button(
                                onClick = {
                                    onInstallNow(phase.info, phase.apkFile, phase.sha256Verified)
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = semantics.both,
                                    contentColor = Color.White,
                                ),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1.25f),
                            ) {
                                Text("立即安装", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    is UpdatePhase.AwaitingInstallPermission -> {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (phase.permissionDenied) {
                                semantics.localOnlyContainer
                            } else {
                                semantics.cloudOnlyContainer
                            },
                            border = BorderStroke(
                                1.dp,
                                if (phase.permissionDenied) {
                                    semantics.localOnly.copy(alpha = 0.4f)
                                } else {
                                    semantics.cloudOnly.copy(alpha = 0.35f)
                                },
                            ),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "需要授予 Aether「安装未知应用」权限才能拉起系统安装器",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = if (phase.permissionDenied) {
                                        semantics.onLocalOnlyContainer
                                    } else {
                                        semantics.onCloudOnlyContainer
                                    },
                                )
                                if (phase.permissionDenied) {
                                    Text(
                                        text = "检测到权限尚未开启，请在系统设置中开启后返回应用即可继续安装。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = semantics.onLocalOnlyContainer.copy(alpha = 0.9f),
                                    )
                                }
                            }
                        }
                        Button(
                            onClick = onRequestInstallPermission,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("前往开启权限", fontWeight = FontWeight.SemiBold)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = { onOpenBrowser(phase.info.htmlUrl) },
                            ) {
                                Text("浏览器下载")
                            }
                            TextButton(onClick = onDismiss) {
                                Text("稍后")
                            }
                        }
                    }

                    is UpdatePhase.Error -> {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = semantics.dangerContainer,
                            border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.4f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = semantics.danger,
                                    modifier = Modifier.size(18.dp).padding(top = 1.dp),
                                )
                                Text(
                                    text = phase.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantics.onDangerContainer,
                                )
                            }
                        }

                        val browserUrl = phase.info?.htmlUrl ?: AppUpdateManager.RELEASES_PAGE_URL
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (phase.canRetryDownload) {
                                Button(
                                    onClick = onStartDownload,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("重试下载", fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(
                                    onClick = { onOpenBrowser(browserUrl) },
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("在浏览器下载")
                                }
                            } else {
                                Button(
                                    onClick = { onOpenBrowser(browserUrl) },
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("在浏览器下载", fontWeight = FontWeight.SemiBold)
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = onRecheck,
                                    enabled = !isRechecking,
                                ) {
                                    if (isRechecking) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp),
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(if (isRechecking) "正在重新检查…" else "重新检查")
                                }
                                TextButton(onClick = onDismiss) {
                                    Text("关闭")
                                }
                            }
                        }
                    }

                    UpdatePhase.Idle -> Unit
                }
            }
        }
    }
}

@Composable
private fun UpdateDialogHeader(
    currentVersionName: String,
    phase: UpdatePhase,
    info: AppUpdateInfo?,
) {
    val semantics = LocalGallerySemantics.current

    val (icon, iconBg, iconTint, headline) = when (phase) {
        is UpdatePhase.ReadyToInstall -> HeaderVisuals(
            icon = Icons.Rounded.VerifiedUser,
            bg = semantics.bothContainer,
            tint = semantics.both,
            title = "安装包已就绪",
        )

        is UpdatePhase.AwaitingInstallPermission -> HeaderVisuals(
            icon = Icons.Rounded.Security,
            bg = semantics.localOnlyContainer,
            tint = semantics.localOnly,
            title = "需要安装未知应用权限",
        )

        is UpdatePhase.Error -> HeaderVisuals(
            icon = Icons.Rounded.ErrorOutline,
            bg = semantics.dangerContainer,
            tint = semantics.danger,
            title = "更新遇到问题",
        )

        is UpdatePhase.Downloading -> HeaderVisuals(
            icon = Icons.Rounded.SystemUpdate,
            bg = semantics.cloudOnlyContainer,
            tint = semantics.cloudOnly,
            title = "正在下载新版本",
        )

        is UpdatePhase.Verifying -> HeaderVisuals(
            icon = Icons.Rounded.VerifiedUser,
            bg = semantics.cloudOnlyContainer,
            tint = semantics.cloudOnly,
            title = "正在校验安装包",
        )

        is UpdatePhase.PreparingDownload -> HeaderVisuals(
            icon = Icons.Rounded.SystemUpdate,
            bg = semantics.cloudOnlyContainer,
            tint = semantics.cloudOnly,
            title = "准备下载更新",
        )

        is UpdatePhase.Available, UpdatePhase.Idle -> HeaderVisuals(
            icon = Icons.Rounded.SystemUpdate,
            bg = semantics.cloudOnlyContainer,
            tint = semantics.cloudOnly,
            title = "发现新版本",
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = headline,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (info != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = semantics.cloudOnlyContainer,
                ) {
                    Text(
                        text = "${formatVersionLabel(currentVersionName)} → ${formatVersionLabel(info.versionName)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = semantics.onCloudOnlyContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

private data class HeaderVisuals(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val bg: Color,
    val tint: Color,
    val title: String,
)

/**
 * Reusable settings/about row displaying current update status, new version badge,
 * live download percentage, and check-for-update trigger.
 */
@Composable
fun UpdateCheckRow(
    updateState: AppUpdateUiState,
    onCheckOrOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    val phase = updateState.phase
    val feedback = updateState.manualFeedback
    val isChecking = feedback is ManualCheckFeedback.Checking
    val availableInfo = updateState.availableUpdateInfo

    val badgeText: String?
    val badgeBg: Color
    val badgeFg: Color
    when {
        availableInfo != null -> {
            badgeText = "新版本 ${availableInfo.tagName.ifBlank { formatVersionLabel(availableInfo.versionName) }}"
            badgeBg = semantics.cloudOnlyContainer
            badgeFg = semantics.onCloudOnlyContainer
        }

        feedback is ManualCheckFeedback.UpdateFound -> {
            badgeText = "新版本 ${feedback.tagName}"
            badgeBg = semantics.cloudOnlyContainer
            badgeFg = semantics.onCloudOnlyContainer
        }

        feedback is ManualCheckFeedback.UpToDate -> {
            badgeText = "已是最新"
            badgeBg = semantics.bothContainer
            badgeFg = semantics.onBothContainer
        }

        else -> {
            badgeText = null
            badgeBg = Color.Transparent
            badgeFg = Color.Transparent
        }
    }

    val subtitle: String
    val subtitleColor: Color
    when {
        phase is UpdatePhase.PreparingDownload -> {
            subtitle = "正在准备下载 ${phase.info.tagName}…"
            subtitleColor = MaterialTheme.colorScheme.primary
        }

        phase is UpdatePhase.Downloading -> {
            val pct = phase.progress.fraction?.let { (it * 100f).toInt().coerceIn(0, 100) }
            subtitle = if (pct != null) {
                "正在下载 ${phase.info.tagName} · $pct%（点击查看进度）"
            } else {
                "正在下载 ${phase.info.tagName}（已下载 ${formatBytes(phase.progress.downloadedBytes)}）"
            }
            subtitleColor = MaterialTheme.colorScheme.primary
        }

        phase is UpdatePhase.Verifying -> {
            subtitle = "正在校验 ${phase.info.tagName} 安装包 SHA-256…"
            subtitleColor = MaterialTheme.colorScheme.primary
        }

        phase is UpdatePhase.ReadyToInstall -> {
            subtitle = "${phase.info.tagName} 安装包已就绪 · 点击立即安装"
            subtitleColor = semantics.both
        }

        phase is UpdatePhase.AwaitingInstallPermission -> {
            subtitle = "${phase.info.tagName} 等待授予安装未知应用权限 · 点击继续"
            subtitleColor = semantics.localOnly
        }

        isChecking -> {
            subtitle = "正在检查 GitHub Releases 最新版本…"
            subtitleColor = MaterialTheme.colorScheme.onSurfaceVariant
        }

        phase is UpdatePhase.Available -> {
            subtitle = "发现新版本 ${phase.info.tagName} · 点击查看更新内容并下载"
            subtitleColor = MaterialTheme.colorScheme.primary
        }

        phase is UpdatePhase.Error -> {
            subtitle = phase.message
            subtitleColor = semantics.danger
        }

        feedback is ManualCheckFeedback.UpdateFound -> {
            subtitle = "发现新版本 ${feedback.tagName} · 点击查看更新"
            subtitleColor = MaterialTheme.colorScheme.primary
        }

        feedback is ManualCheckFeedback.UpToDate -> {
            subtitle = "当前已是最新版本 ${formatVersionLabel(feedback.currentVersion)}"
            subtitleColor = MaterialTheme.colorScheme.onSurfaceVariant
        }

        feedback is ManualCheckFeedback.Failed -> {
            subtitle = feedback.message
            subtitleColor = semantics.danger
        }

        else -> {
            subtitle = "当前版本 ${formatVersionLabel(updateState.currentVersionName)} · 点击检查 GitHub Releases"
            subtitleColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = !isChecking, onClick = onCheckOrOpen)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.SystemUpdate,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "检查更新",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (badgeText != null) {
                    StatusBadgeChip(
                        text = badgeText,
                        containerColor = badgeBg,
                        contentColor = badgeFg,
                    )
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = subtitleColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isChecking) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatVersionLabel(raw: String): String {
    val clean = raw.trim().removePrefix("v").removePrefix("V")
    return if (clean.isEmpty()) raw else "v$clean"
}
