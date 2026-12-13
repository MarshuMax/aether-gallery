package com.midrive.gallery.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhotoAlbum
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.domain.UploadExclusionEntry
import com.midrive.gallery.ui.LocalAppContainer
import com.midrive.gallery.ui.components.CloudEngineOptionCard
import com.midrive.gallery.ui.components.QuotaUsageBar
import com.midrive.gallery.ui.components.StatusBadgeChip
import com.midrive.gallery.ui.components.UpdateCheckRow
import com.midrive.gallery.ui.state.SettingsViewModel
import com.midrive.gallery.ui.state.singleViewModelFactory
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.util.formatDateTime
import com.midrive.gallery.ui.util.maskUserId
import com.midrive.gallery.ui.util.toCloudServiceName

private fun checkAllFilesAccessGranted(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        true
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onOpenLogin: () -> Unit,
    onNavigateToAlbums: () -> Unit,
    onOpenAbout: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val container = LocalAppContainer.current
    val context = LocalContext.current
    val viewModel: SettingsViewModel = viewModel(
        factory = singleViewModelFactory { SettingsViewModel(container.repository) },
    )

    val accountState by viewModel.accountState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val syncProgress by viewModel.syncProgress.collectAsStateWithLifecycle()
    val exclusionList by viewModel.exclusionList.collectAsStateWithLifecycle()
    val pendingOpCount by viewModel.pendingOperationCount.collectAsStateWithLifecycle()
    val isRefreshingQuota by viewModel.isRefreshingQuota.collectAsStateWithLifecycle()
    val updateState by container.updateManager.uiState.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    var hasAllFilesAccess by remember { mutableStateOf(checkAllFilesAccessGranted()) }
    var hasNotifyPermission by remember {
        mutableStateOf(com.midrive.gallery.data.sync.SyncNotificationManager.hasNotificationPermission(context))
    }
    var showEditFolderDialog by remember { mutableStateOf(false) }
    var showLogoutDialog by remember { mutableStateOf(false) }
    var exclusionExpanded by remember { mutableStateOf(false) }
    var showFullExclusionSheet by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasAllFilesAccess = checkAllFilesAccessGranted()
        hasNotifyPermission = com.midrive.gallery.data.sync.SyncNotificationManager.hasNotificationPermission(context)
    }

    LaunchedEffect(viewModel) {
        viewModel.snackbarMessage.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val semantics = LocalGallerySemantics.current
    val cloudServiceName = settings.cloudEngineMode.toCloudServiceName()

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .navigationBarsPadding()
                    .padding(bottom = 86.dp),
            )
        },
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background)
                    .statusBarsPadding()
                    .padding(start = 18.dp, end = 14.dp, top = 10.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "设置",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
        },
    ) { innerPadding ->
        LazyColumn(
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 116.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            // 0. Dual-Engine Mode Switcher
            item(key = "section_cloud_engine") {
                SettingsSectionCard(title = "云端引擎模式（双引擎）") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CloudEngineOptionCard(
                            mode = CloudEngineMode.XIAOMI_GALLERY,
                            selected = settings.cloudEngineMode == CloudEngineMode.XIAOMI_GALLERY,
                            backupRootFolderName = settings.backupRootFolderName,
                            onClick = { viewModel.switchCloudEngine(CloudEngineMode.XIAOMI_GALLERY) },
                        )
                        CloudEngineOptionCard(
                            mode = CloudEngineMode.XIAOMI_DRIVE,
                            selected = settings.cloudEngineMode == CloudEngineMode.XIAOMI_DRIVE,
                            backupRootFolderName = settings.backupRootFolderName,
                            onClick = { viewModel.switchCloudEngine(CloudEngineMode.XIAOMI_DRIVE) },
                        )
                    }
                }
            }

            // 1. Account & Quota Card
            item(key = "section_account") {
                SettingsSectionCard(title = "小米账号与云空间") {
                    if (!accountState.isLoggedIn) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text("尚未登录小米账号", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "登录后自动连接${cloudServiceName}，开启双向去重与增量备份",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Button(
                                onClick = onOpenLogin,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = HyperOsBlue),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("登录")
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(semantics.cloudOnlyContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Cloud,
                                        contentDescription = null,
                                        tint = semantics.cloudOnly,
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = "小米 ID ${maskUserId(accountState.userId)}",
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        StatusBadgeChip(
                                            text = when {
                                                accountState.sessionExpired -> "已过期"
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
                                    Text(
                                        text = if (pendingOpCount > 0) "待执行云端同步/删除任务：$pendingOpCount 项" else "${cloudServiceName}连接正常",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (pendingOpCount > 0) semantics.danger else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            if (pendingOpCount > 0) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = semantics.dangerContainer.copy(alpha = 0.65f),
                                    border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = "有 $pendingOpCount 项旧删除记录，后台不会自动重试",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = semantics.onDangerContainer,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            onClick = viewModel::clearPendingCloudDeletes,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        ) {
                                            Text("取消全部", color = semantics.danger, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }

                            accountState.quota?.let { quota ->
                                QuotaUsageBar(quota = quota)
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = viewModel::refreshQuota,
                                    enabled = !isRefreshingQuota,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    if (isRefreshingQuota) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("刷新容量")
                                    }
                                }
                                OutlinedButton(
                                    onClick = { showLogoutDialog = true },
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.5f)),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Logout,
                                        contentDescription = null,
                                        tint = semantics.danger,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("退出登录", color = semantics.danger)
                                }
                            }
                        }
                    }
                }
            }

            // 2. Backup Settings
            item(key = "section_backup") {
                SettingsSectionCard(title = "云端自动备份") {
                    SettingsSwitchRow(
                        icon = Icons.Rounded.Backup,
                        title = "后台自动备份",
                        subtitle = "上传后回读$cloudServiceName 中的原件，额外下载流量约等于上传文件大小",
                        checked = settings.autoBackupEnabled,
                        onCheckedChange = viewModel::setAutoBackup,
                    )
                    HorizontalDivider(color = semantics.subtleDivider, modifier = Modifier.padding(horizontal = 16.dp))

                    SettingsSwitchRow(
                        icon = Icons.Rounded.Wifi,
                        title = "仅在 Wi-Fi 下上传",
                        subtitle = "避免消耗手机移动数据流量",
                        checked = settings.wifiOnlyBackup,
                        onCheckedChange = viewModel::setWifiOnlyBackup,
                    )
                    HorizontalDivider(color = semantics.subtleDivider, modifier = Modifier.padding(horizontal = 16.dp))

                    SettingsClickRow(
                        icon = Icons.Rounded.Folder,
                        title = "云盘备份根目录",
                        subtitle = if (settings.cloudEngineMode == CloudEngineMode.XIAOMI_DRIVE) {
                            "/${settings.backupRootFolderName}（小米云盘模式生效，与原云相册隔离）"
                        } else {
                            "/${settings.backupRootFolderName}（仅在切换为「小米云盘模式」时使用）"
                        },
                        onClick = { showEditFolderDialog = true },
                    )
                    HorizontalDivider(color = semantics.subtleDivider, modifier = Modifier.padding(horizontal = 16.dp))

                    SettingsClickRow(
                        icon = Icons.Rounded.PhotoAlbum,
                        title = "选择自动备份相册",
                        subtitle = if (settings.selectedBackupBuckets.isEmpty()) {
                            "尚未选择任何相册，点击前往「相册」勾选"
                        } else {
                            "已选 ${settings.selectedBackupBuckets.size} 个：${settings.selectedBackupBuckets.joinToString("、")}"
                        },
                        onClick = onNavigateToAlbums,
                    )
                    HorizontalDivider(color = semantics.subtleDivider, modifier = Modifier.padding(horizontal = 16.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = viewModel::triggerIncrementalBackupNow,
                            enabled = accountState.isLoggedIn && !syncProgress.isUploading,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = HyperOsBlue),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.CloudSync, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (syncProgress.isUploading) "正在备份…" else "立即增量备份")
                        }
                        OutlinedButton(
                            onClick = viewModel::triggerFullRefresh,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("扫描索引")
                        }
                    }
                }
            }

            // 3. Upload Exclusion List
            item(key = "section_exclusion") {
                SettingsSectionCard(title = "防自动上传列表") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { exclusionExpanded = !exclusionExpanded }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Block,
                            contentDescription = null,
                            tint = semantics.cloudOnly,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("已屏蔽重复上传的文件", style = MaterialTheme.typography.titleSmall)
                                StatusBadgeChip(
                                    text = "${exclusionList.size} 项",
                                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = "选择「仅删云端（保留本地）」的文件会自动加入此处，防止被再次传回云端",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = if (exclusionExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    AnimatedVisibility(visible = exclusionExpanded) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            HorizontalDivider(color = semantics.subtleDivider)
                            if (exclusionList.isEmpty()) {
                                Text(
                                    text = "当前列表为空。当您执行「仅删云端」时，对应的本地文件 SHA-1 指纹会自动记录于此。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            } else {
                                exclusionList.take(5).forEachIndexed { idx, entry ->
                                    ExclusionEntryRow(
                                        entry = entry,
                                        onAllowReupload = { viewModel.removeFromExclusionList(entry) },
                                    )
                                    if (idx < exclusionList.take(5).lastIndex) {
                                        HorizontalDivider(
                                            color = semantics.subtleDivider,
                                            modifier = Modifier.padding(horizontal = 16.dp),
                                        )
                                    }
                                }
                                if (exclusionList.size > 5) {
                                    TextButton(
                                        onClick = { showFullExclusionSheet = true },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                    ) {
                                        Text("查看全部 ${exclusionList.size} 项")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Advanced Storage & Direct Local Delete
            item(key = "section_storage") {
                SettingsSectionCard(title = "高级存储与删除体验") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Security,
                                contentDescription = null,
                                tint = if (hasAllFilesAccess) semantics.both else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text("所有文件访问权限（可选）", style = MaterialTheme.typography.titleSmall)
                                    StatusBadgeChip(
                                        text = if (hasAllFilesAccess) "已授权" else "未授权",
                                        containerColor = if (hasAllFilesAccess) {
                                            semantics.bothContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainer
                                        },
                                        contentColor = if (hasAllFilesAccess) {
                                            semantics.onBothContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                                Text(
                                    text = "小米云相册直接释放需授权并开启下方开关。小米云盘可使用系统回收站。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            OutlinedButton(
                                onClick = {
                                    val opened = runCatching {
                                        val intent = Intent(
                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            Uri.parse("package:${context.packageName}"),
                                        )
                                        context.startActivity(intent)
                                    }.isSuccess
                                    if (!opened) {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                                            )
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(if (hasAllFilesAccess) "管理所有文件访问权限" else "前往系统授予所有文件访问权限")
                            }
                        }
                    }

                    HorizontalDivider(color = semantics.subtleDivider, modifier = Modifier.padding(horizontal = 16.dp))

                    SettingsSwitchRow(
                        icon = Icons.Rounded.Shield,
                        title = "保护云端原件",
                        subtitle = if (settings.protectCloudOriginals) {
                            "阻止云端删除、彻底删除和可能联动的系统回收站操作。仅允许直接释放已核验的本地副本。"
                        } else {
                            "已临时解锁删除，进程重启、退出账号或切换引擎后恢复保护。上传始终核验原件。"
                        },
                        checked = settings.protectCloudOriginals,
                        enabled = true,
                        onCheckedChange = viewModel::setCloudProtection,
                    )

                    HorizontalDivider(color = semantics.subtleDivider, modifier = Modifier.padding(horizontal = 16.dp))

                    SettingsSwitchRow(
                        icon = Icons.Rounded.Shield,
                        title = "允许直接释放本地原件",
                        subtitle = if (hasAllFilesAccess) {
                            "逐项回读并验证云端原件，确认后释放本地副本，不进系统回收站。建议使用 Wi-Fi。"
                        } else {
                            "需先在上方授予「所有文件访问权限」后生效"
                        },
                        checked = settings.useDirectDeleteIfGranted && hasAllFilesAccess,
                        enabled = hasAllFilesAccess,
                        onCheckedChange = viewModel::setUseDirectDeleteIfGranted,
                    )

                    HorizontalDivider(color = semantics.subtleDivider, modifier = Modifier.padding(horizontal = 16.dp))

                    SettingsClickRow(
                        icon = Icons.Rounded.NotificationsActive,
                        title = if (hasNotifyPermission) "通知栏实时进度（已开启）" else "开启通知栏实时进度（未授权）",
                        subtitle = if (hasNotifyPermission) {
                            "上传、下载、批量释放本地空间与索引同步进度会在系统通知栏实时显示进度条"
                        } else {
                            "点击前往系统应用通知设置，开启后即可在下拉通知栏查看实时进度条与完成提醒"
                        },
                        onClick = {
                            val opened = runCatching {
                                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                }
                                context.startActivity(intent)
                            }.isSuccess
                            if (!opened) {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", context.packageName, null),
                                        ),
                                    )
                                }
                            }
                        },
                    )

                    HorizontalDivider(color = semantics.subtleDivider, modifier = Modifier.padding(horizontal = 16.dp))

                    SettingsClickRow(
                        icon = Icons.Rounded.CleaningServices,
                        title = "清理缩略图磁盘缓存",
                        subtitle = "清除仅云端照片的本地预览缓存（上限 512 MB 自动淘汰，不影响原图与相册）",
                        onClick = viewModel::clearThumbnailCache,
                    )
                }
            }

            // 5. HyperOS Conflict Prevention Guide
            item(key = "section_hyperos_guide") {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = semantics.localOnlyContainer.copy(alpha = 0.7f),
                    border = BorderStroke(1.dp, semantics.localOnly.copy(alpha = 0.35f)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = semantics.localOnly,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = "HyperOS 原生云相册安全说明",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = semantics.onLocalOnlyContainer,
                            )
                        }
                        Text(
                            text = if (settings.cloudEngineMode == CloudEngineMode.XIAOMI_GALLERY) {
                                "1. 小米云相册模式直连 i.mi.com 云相册：浏览云端照片仅加载轻量缩略图，点「下载原图」才拉取原件。\n" +
                                    "2. 直接释放不进系统回收站。上传后和释放前都会完整回读云端文件，建议连接 Wi-Fi。系统相册回显取决于设备和同步状态。\n" +
                                    "3. 执行「仅删云端」时，本地保留副本位于 Pictures 或 Movies 下的「云翼本地保留」。其他应用仍可能同步该目录。"
                            } else {
                                "1. 本应用将您的照片独立备份至小米云盘「/${settings.backupRootFolderName}」目录，与原生云相册完全隔离，共用同一个小米云存储空间。\n" +
                                    "2. 如仅使用云盘模式备份，建议关闭系统相册自动同步以避免同一张照片在云相册与云盘各存一份。\n" +
                                    "3. 上传后和释放本地前会回读云盘原件。要删除云端文件，需临时关闭原件保护。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = semantics.onLocalOnlyContainer.copy(alpha = 0.92f),
                        )
                    }
                }
            }

            item(key = "section_updates") {
                SettingsSectionCard(title = "应用更新") {
                    SettingsSwitchRow(
                        icon = Icons.Rounded.Update,
                        title = "启动时自动检查更新",
                        subtitle = "每次打开应用时静默检查 GitHub Releases，发现新版本时弹窗提醒",
                        checked = settings.autoCheckUpdateEnabled,
                        onCheckedChange = viewModel::setAutoCheckUpdateEnabled,
                    )
                    HorizontalDivider(
                        color = semantics.subtleDivider,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    UpdateCheckRow(
                        updateState = updateState,
                        onCheckOrOpen = {
                            if (updateState.hasAvailableUpdate) {
                                container.updateManager.openDialogIfAvailable()
                            } else {
                                container.updateManager.checkForUpdateManually()
                            }
                        },
                    )
                }
            }

            item(key = "section_about") {
                SettingsSectionCard(title = "关于") {
                    SettingsClickRow(
                        icon = Icons.Rounded.Info,
                        title = "关于 Aether",
                        subtitle = "项目简介、HyperOS 4 相册拆解文章、开源仓库与反馈",
                        trailingText = "v${com.midrive.gallery.BuildConfig.VERSION_NAME}",
                        onClick = onOpenAbout,
                    )
                }
            }

            item(key = "app_footer") {
                val rustActive = com.midrive.gallery.rust.AetherNative.isAvailable
                val rustVersion = com.midrive.gallery.rust.AetherNative.engineVersionOrFallback()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Aether · HyperOS 4 双引擎云相册",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "v${com.midrive.gallery.BuildConfig.VERSION_NAME} · ${if (rustActive) "Rust 原生内核已激活" else "JVM 兼容模式"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (rustActive) semantics.both else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    )
                    Text(
                        text = rustVersion,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                    )
                }
            }
        }
    }

    // Edit backup root folder dialog
    if (showEditFolderDialog) {
        var folderDraft by remember(settings.backupRootFolderName) {
            mutableStateOf(settings.backupRootFolderName)
        }
        AlertDialog(
            onDismissRequest = { showEditFolderDialog = false },
            title = { Text("修改云盘备份根目录") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "照片将按年份/月份与相册名归类存放在小米云盘该目录下：",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = folderDraft,
                        onValueChange = { folderDraft = it },
                        label = { Text("目录名称") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.setBackupRootFolderName(folderDraft)
                        showEditFolderDialog = false
                    },
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEditFolderDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    // Logout confirmation dialog
    if (showLogoutDialog) {
        AlertDialog(
            onDismissRequest = { showLogoutDialog = false },
            title = { Text("确认退出小米账号？") },
            text = { Text("退出后将清除本机保存的${cloudServiceName}登录凭证，手机本地照片不会受到任何影响。") },
            confirmButton = {
                Button(
                    onClick = {
                        showLogoutDialog = false
                        viewModel.logout()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = semantics.danger,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("退出登录")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    // Full exclusion list bottom sheet
    if (showFullExclusionSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showFullExclusionSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            ) {
                Text(
                    text = "防自动上传列表（共 ${exclusionList.size} 项）",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                HorizontalDivider()
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(420.dp),
                ) {
                    items(
                        items = exclusionList,
                        key = { it.sha1 },
                    ) { entry ->
                        ExclusionEntryRow(
                            entry = entry,
                            onAllowReupload = { viewModel.removeFromExclusionList(entry) },
                        )
                        HorizontalDivider(
                            color = semantics.subtleDivider,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = semantics.cardSurface,
            border = BorderStroke(1.dp, semantics.subtleDivider),
            shadowElevation = 1.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun SettingsClickRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    trailingText: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!trailingText.isNullOrBlank()) {
            Text(
                text = trailingText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ExclusionEntryRow(
    entry: UploadExclusionEntry,
    onAllowReupload: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = entry.displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${entry.reason} · ${formatDateTime(entry.createdAtMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(
            onClick = onAllowReupload,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text("允许重新上传", style = MaterialTheme.typography.labelMedium)
        }
    }
}
