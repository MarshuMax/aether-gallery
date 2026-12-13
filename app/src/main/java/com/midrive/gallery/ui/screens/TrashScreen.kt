package com.midrive.gallery.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestoreFromTrash
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudRecordType
import com.midrive.core.micloud.model.CloudTrashItem
import com.midrive.gallery.ui.LocalAppContainer
import com.midrive.gallery.ui.state.TrashViewModel
import com.midrive.gallery.ui.state.singleViewModelFactory
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.util.formatBytes
import com.midrive.gallery.ui.util.formatDateTime

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(
    onOpenLogin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = LocalAppContainer.current
    val viewModel: TrashViewModel = viewModel(
        factory = singleViewModelFactory { TrashViewModel(container.repository) },
    )

    val accountState by viewModel.accountState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var itemToPurge by remember { mutableStateOf<CloudTrashItem?>(null) }
    val isGalleryMode = settings.cloudEngineMode == CloudEngineMode.XIAOMI_GALLERY

    LaunchedEffect(accountState.isLoggedIn, settings.cloudEngineMode) {
        if (accountState.isLoggedIn) {
            viewModel.loadInitial()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.snackbarMessage.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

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
                    .padding(start = 18.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isGalleryMode) "云端回收站" else "云盘回收站",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                if (accountState.isLoggedIn && !isGalleryMode) {
                    IconButton(onClick = viewModel::loadInitial) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "刷新回收站",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        val semantics = LocalGallerySemantics.current

        if (!accountState.isLoggedIn) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    Text("请先登录小米账号", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = if (isGalleryMode) {
                            "登录后可管理小米云端数据，切换至「小米云盘模式」时可在此恢复或清空云盘回收站。"
                        } else {
                            "登录后可查看、一键恢复或彻底清空小米云盘回收站中的照片与视频。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onOpenLogin,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = HyperOsBlue),
                    ) {
                        Text("登录小米账号")
                    }
                }
            }
            return@Scaffold
        }

        PullToRefreshBox(
            isRefreshing = uiState.isLoading,
            onRefresh = viewModel::loadInitial,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            LazyColumn(
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 116.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                // Quota-free info banner
                item(key = "trash_info") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = semantics.cloudOnlyContainer,
                        border = BorderStroke(1.dp, semantics.cloudOnly.copy(alpha = 0.3f)),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = semantics.cloudOnly,
                                modifier = Modifier.size(18.dp).padding(top = 1.dp),
                            )
                            Text(
                                text = if (isGalleryMode) {
                                    "当前处于「小米云相册模式」：执行「仅删本地 · 小米原生云释放」不会产生任何回收站条目；如需管理小米云相册自身的回收站，请前往系统「小米相册 → 回收站」或 i.mi.com 网页版。"
                                } else {
                                    "小米云盘回收站中的文件不占用您的云盘存储空间。恢复后将回到原目录；选择「彻底删除」后将无法找回。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = semantics.onCloudOnlyContainer,
                            )
                        }
                    }
                }

                // Error banner
                if (!uiState.errorMessage.isNullOrBlank()) {
                    item(key = "trash_error") {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = semantics.dangerContainer,
                            border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.35f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = semantics.danger,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = uiState.errorMessage.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = semantics.onDangerContainer,
                                    )
                                }
                                TextButton(onClick = viewModel::loadInitial) {
                                    Text("重试")
                                }
                            }
                        }
                    }
                }

                // Empty state
                if (!uiState.isLoading && uiState.items.isEmpty() && uiState.errorMessage.isNullOrBlank()) {
                    item(key = "trash_empty") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 64.dp, horizontal = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(60.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                            Text(
                                text = if (isGalleryMode) "云相册回收站由系统相册托管" else "云盘回收站空空如也",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = if (isGalleryMode) {
                                    "小米云相册网页端暂未向第三方开放回收站列表接口；若切换到「小米云盘模式」，云盘删除的文件可在此一键恢复。"
                                } else {
                                    "从小米云盘删除的文件会暂存在这里，随时可一键恢复"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(
                        items = uiState.items,
                        key = { it.id },
                    ) { item ->
                        TrashItemCard(
                            item = item,
                            isOperating = uiState.operatingItemId == item.id,
                            actionsEnabled = uiState.operatingItemId == null,
                            onRestore = { viewModel.restoreItem(item) },
                            onPurgeClick = if (settings.protectCloudOriginals) null else ({ itemToPurge = item }),
                        )
                    }

                    // Pagination load more footer
                    if (uiState.nextCursor != null) {
                        item(key = "load_more") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (uiState.isLoadingMore) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                } else {
                                    OutlinedButton(
                                        onClick = viewModel::loadMore,
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Text("加载更多")
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }

    // Permanent purge confirmation dialog
    val pendingPurge = itemToPurge
    if (pendingPurge != null && !settings.protectCloudOriginals) {
        val semantics = LocalGallerySemantics.current
        AlertDialog(
            onDismissRequest = { itemToPurge = null },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.DeleteForever,
                    contentDescription = null,
                    tint = semantics.danger,
                )
            },
            title = { Text("确认彻底删除？") },
            text = {
                Text(
                    "将从小米云盘永久清除「${pendingPurge.name}」（${formatBytes(pendingPurge.sizeBytes)}），此操作不可恢复。",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        itemToPurge = null
                        viewModel.purgeItem(pendingPurge)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = semantics.danger,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("彻底删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { itemToPurge = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun TrashItemCard(
    item: CloudTrashItem,
    isOperating: Boolean,
    actionsEnabled: Boolean,
    onRestore: () -> Unit,
    onPurgeClick: (() -> Unit)?,
) {
    val semantics = LocalGallerySemantics.current
    val (icon, iconTint, iconBg) = when (item.type) {
        CloudRecordType.PIC -> Triple(Icons.Rounded.Image, semantics.cloudOnly, semantics.cloudOnlyContainer)
        CloudRecordType.VIDEO -> Triple(Icons.Rounded.Videocam, semantics.both, semantics.bothContainer)
        CloudRecordType.FOLDER -> Triple(Icons.Rounded.Folder, semantics.localOnly, semantics.localOnlyContainer)
        else -> Triple(Icons.AutoMirrored.Rounded.InsertDriveFile, MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceVariant)
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = semantics.cardSurface,
        border = BorderStroke(1.dp, semantics.subtleDivider),
        shadowElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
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
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${formatBytes(item.sizeBytes)} · ${formatDateTime(item.modifyTimeMs)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isOperating) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = { onPurgeClick?.invoke() },
                    enabled = actionsEnabled && onPurgeClick != null,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.5f)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteForever,
                        contentDescription = null,
                        tint = semantics.danger,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(if (onPurgeClick == null) "原件受保护" else "彻底删除", style = MaterialTheme.typography.labelMedium)
                }
                Spacer(modifier = Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = onRestore,
                    enabled = actionsEnabled,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestoreFromTrash,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("恢复", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
