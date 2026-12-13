package com.midrive.gallery.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PermMedia
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Videocam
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.data.sync.SyncNotificationManager
import com.midrive.gallery.data.sync.SyncProgressCalculator
import com.midrive.gallery.domain.AccountUiState
import com.midrive.gallery.domain.DeleteProgressPhase
import com.midrive.gallery.domain.DeleteProgressSnapshot
import com.midrive.gallery.domain.DisplayFilter
import com.midrive.gallery.domain.MediaCounts
import com.midrive.gallery.domain.SyncProgressSnapshot
import com.midrive.gallery.ui.LocalAppContainer
import com.midrive.gallery.ui.components.CloudEngineBadgeChip
import com.midrive.gallery.ui.components.CloudEngineSwitcherSheet
import com.midrive.gallery.ui.components.DeleteConfirmSheet
import com.midrive.gallery.ui.components.LiveTaskProgressCard
import com.midrive.gallery.ui.components.MediaTile
import com.midrive.gallery.ui.components.QuotaBanner
import com.midrive.gallery.ui.components.TimelineFastScroller
import com.midrive.gallery.ui.state.TimelineDateGroup
import com.midrive.gallery.ui.state.TimelineViewModel
import com.midrive.gallery.ui.state.singleViewModelFactory
import com.midrive.gallery.ui.theme.BothGreen
import com.midrive.gallery.ui.theme.CloudOnlyBlue
import com.midrive.gallery.ui.theme.DangerRed
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.theme.LocalOnlyAmber
import com.midrive.gallery.ui.util.formatBytes
import com.midrive.gallery.ui.util.formatCompactCount
import com.midrive.gallery.ui.util.toCloudServiceName
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged

private enum class MediaPermissionState {
    GRANTED_FULL,
    GRANTED_PARTIAL,
    DENIED,
}

private fun checkMediaPermissionState(context: Context): MediaPermissionState {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
        return MediaPermissionState.GRANTED_FULL
    }
    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
            val images = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_IMAGES,
            ) == PackageManager.PERMISSION_GRANTED
            val video = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_VIDEO,
            ) == PackageManager.PERMISSION_GRANTED
            val partial = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            ) == PackageManager.PERMISSION_GRANTED
            when {
                images && video -> MediaPermissionState.GRANTED_FULL
                partial || images || video -> MediaPermissionState.GRANTED_PARTIAL
                else -> MediaPermissionState.DENIED
            }
        }
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
            val images = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_IMAGES,
            ) == PackageManager.PERMISSION_GRANTED
            val video = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_VIDEO,
            ) == PackageManager.PERMISSION_GRANTED
            when {
                images && video -> MediaPermissionState.GRANTED_FULL
                images || video -> MediaPermissionState.GRANTED_PARTIAL
                else -> MediaPermissionState.DENIED
            }
        }
        else -> {
            val storage = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (storage) MediaPermissionState.GRANTED_FULL else MediaPermissionState.DENIED
        }
    }
}

private fun requiredMediaPermissions(): Array<String> {
    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS,
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS,
        )
        else -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimelineScreen(
    bucketName: String? = null,
    initialFilter: DisplayFilter = DisplayFilter.ALL,
    onNavigateBack: (() -> Unit)? = null,
    onOpenViewer: (unifiedId: String, filter: DisplayFilter, bucketName: String?) -> Unit,
    onOpenLogin: () -> Unit,
    onSelectionModeChanged: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val container = LocalAppContainer.current
    val context = LocalContext.current
    val viewModel: TimelineViewModel = viewModel(
        key = "timeline_${bucketName ?: "root"}_${initialFilter.name}",
        factory = singleViewModelFactory {
            TimelineViewModel(
                repository = container.repository,
                bucketFilter = bucketName,
                initialFilter = initialFilter,
            )
        },
    )

    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val selectionStats by viewModel.selectionStats.collectAsStateWithLifecycle()
    val isSelectionMode by viewModel.isSelectionMode.collectAsStateWithLifecycle()
    val mediaCounts by viewModel.mediaCounts.collectAsStateWithLifecycle()
    val timelineGroups by viewModel.timelineItems.collectAsStateWithLifecycle()
    val flatItems by viewModel.flatItems.collectAsStateWithLifecycle()
    val accountState by viewModel.accountState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val activeDeletePlan by viewModel.activeDeletePlan.collectAsStateWithLifecycle()
    val focusedReleaseMode by viewModel.focusedReleaseMode.collectAsStateWithLifecycle()
    val deleteBlockedMessage by viewModel.deleteBlockedMessage.collectAsStateWithLifecycle()
    val deleteProgress by viewModel.deleteProgress.collectAsStateWithLifecycle()
    val isDeleting by viewModel.isDeleting.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    var permissionState by remember { mutableStateOf(checkMediaPermissionState(context)) }
    var hasNotificationPermission by remember {
        mutableStateOf(SyncNotificationManager.hasNotificationPermission(context))
    }
    var pendingLocalBatchId by rememberSaveable { mutableStateOf<String?>(null) }
    var requestedNotifOnce by rememberSaveable { mutableStateOf(false) }
    var showEngineSwitchSheet by remember { mutableStateOf(false) }
    var showExpandedCloudCard by remember { mutableStateOf(false) }
    var showSmartReclaimSheet by remember { mutableStateOf(false) }

    LaunchedEffect(isSelectionMode) {
        onSelectionModeChanged?.invoke(isSelectionMode)
    }
    DisposableEffect(Unit) {
        onDispose { onSelectionModeChanged?.invoke(false) }
    }

    BackHandler(enabled = isSelectionMode) {
        viewModel.clearSelection()
    }

    LaunchedEffect(permissionState, accountState.isLoggedIn) {
        if (bucketName == null && (permissionState != MediaPermissionState.DENIED || accountState.isLoggedIn)) {
            viewModel.triggerInitialLocalScanIfNeeded(includeCloud = accountState.isLoggedIn)
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val updated = checkMediaPermissionState(context)
        val improved = permissionState != MediaPermissionState.GRANTED_FULL &&
            updated != MediaPermissionState.DENIED &&
            updated != permissionState
        permissionState = updated
        hasNotificationPermission = SyncNotificationManager.hasNotificationPermission(context)
        if (improved) {
            viewModel.refresh(includeCloud = accountState.isLoggedIn)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val updated = checkMediaPermissionState(context)
        permissionState = updated
        hasNotificationPermission = SyncNotificationManager.hasNotificationPermission(context)
        if (updated != MediaPermissionState.DENIED) {
            viewModel.refresh(includeCloud = accountState.isLoggedIn)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val nowGranted = granted || SyncNotificationManager.hasNotificationPermission(context)
        hasNotificationPermission = nowGranted
        if (!nowGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val activity = context as? Activity
            val permanentlyDenied = activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(
                    activity,
                    Manifest.permission.POST_NOTIFICATIONS,
                )
            if (permanentlyDenied) {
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
            }
        }
    }

    val localDeleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val batchId = pendingLocalBatchId
        pendingLocalBatchId = null
        if (batchId != null) {
            viewModel.onLocalDeleteApproval(
                batchId = batchId,
                approved = result.resultCode == Activity.RESULT_OK,
            )
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.pendingLocalIntentSender.collect { (batchId, intentSender) ->
            pendingLocalBatchId = batchId
            runCatching {
                localDeleteLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }.onFailure {
                pendingLocalBatchId = null
                viewModel.onLocalDeleteApproval(batchId = batchId, approved = false)
            }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.snackbarMessage.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val columnCount = settings.gridColumnCount.coerceIn(3, 5)
    val allSelected = flatItems.isNotEmpty() && selectedIds.size == flatItems.size
    val semantics = LocalGallerySemantics.current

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
            if (isSelectionMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = viewModel::clearSelection) {
                        Icon(Icons.Rounded.Close, contentDescription = "取消选择")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (selectionStats.totalBytes > 0L) {
                                "已选 ${selectionStats.count} 项 · ${formatBytes(selectionStats.totalBytes)}"
                            } else {
                                "已选 ${selectedIds.size} 项"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (selectionStats.bothCount > 0) {
                            Text(
                                text = "其中 ${selectionStats.bothCount} 项已同步云端，可安全释放本地",
                                style = MaterialTheme.typography.labelSmall,
                                color = BothGreen,
                                maxLines = 1,
                            )
                        }
                    }
                    TextButton(onClick = viewModel::selectAllVisible) {
                        Text(
                            text = if (allSelected) "全不选" else "全选",
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            } else {
                // HyperOS 4 Gallery Minimalist Top Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background)
                        .statusBarsPadding()
                        .padding(
                            start = if (onNavigateBack != null) 4.dp else 18.dp,
                            end = 8.dp,
                            top = 10.dp,
                            bottom = 6.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onNavigateBack != null) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "返回",
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = bucketName ?: "照片",
                                style = MaterialTheme.typography.headlineMedium,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (bucketName == null) {
                                CloudEngineBadgeChip(
                                    engineMode = settings.cloudEngineMode,
                                    onClick = { showEngineSwitchSheet = true },
                                )
                            }
                        }
                        if (bucketName != null) {
                            val releasableSuffix = if (mediaCounts.releasableLocalBytes > 0L) {
                                " · 可释放 ${formatBytes(mediaCounts.releasableLocalBytes)}"
                            } else {
                                ""
                            }
                            Text(
                                text = "共 ${mediaCounts.allCount} 项$releasableSuffix",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(onClick = viewModel::cycleGridColumns) {
                        Icon(
                            imageVector = Icons.Rounded.GridView,
                            contentDescription = "切换${columnCount}列视图",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    IconButton(onClick = { viewModel.refresh(includeCloud = true) }) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "刷新",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Sleek HyperOS 4 4-Segment Filter Capsule (全部 | 可释放 | 仅本地 | 仅云端)
                HyperOsFilterCapsule(
                    selected = filter,
                    counts = mediaCounts,
                    onSelect = viewModel::setFilter,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )

                val gridState = rememberLazyGridState()
                val leadingHeaderCount = 1 + if (permissionState != MediaPermissionState.GRANTED_FULL) 1 else 0
                val groupItemsByDay = remember(timelineGroups) {
                    timelineGroups.associate { it.dayBucket to it.items }
                }

                // Lazily resolve GPS location ONLY for date headers currently visible in viewport
                LaunchedEffect(gridState, groupItemsByDay) {
                    if (groupItemsByDay.isEmpty()) return@LaunchedEffect
                    // Eagerly resolve top 2 visible date groups on initial paint
                    timelineGroups.take(2).forEach { g ->
                        container.locationResolver.requestLocationForDay(g.dayBucket, g.items)
                    }
                    snapshotFlow {
                        gridState.layoutInfo.visibleItemsInfo
                            .mapNotNull { info ->
                                val keyStr = info.key as? String ?: return@mapNotNull null
                                if (keyStr.startsWith("date_")) {
                                    keyStr.removePrefix("date_").toIntOrNull()
                                } else {
                                    null
                                }
                            }
                            .distinct()
                    }
                        .distinctUntilChanged()
                        .collect { visibleDays ->
                            for (day in visibleDays) {
                                groupItemsByDay[day]?.let { dayItems ->
                                    container.locationResolver.requestLocationForDay(day, dayItems)
                                }
                            }
                        }
                }

                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = { viewModel.refresh(includeCloud = true) },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(columnCount),
                            contentPadding = PaddingValues(
                                start = 0.dp,
                                end = 0.dp,
                                top = 4.dp,
                                bottom = 116.dp,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            // Compact collapsible Cloud Strip + Smart Space Reclaim entry (isolated syncProgress scope!)
                            item(
                                key = "compact_cloud_strip",
                                span = { GridItemSpan(maxLineSpan) },
                            ) {
                                TimelineCloudHeaderSection(
                                    isRootTimeline = bucketName == null,
                                    accountState = accountState,
                                    syncProgressFlow = viewModel.syncProgress,
                                    deleteProgressFlow = viewModel.deleteProgress,
                                    mediaCounts = mediaCounts,
                                    cloudEngineMode = settings.cloudEngineMode,
                                    hyperOsConflictWarningDismissed = settings.hyperOsConflictWarningDismissed,
                                    expanded = showExpandedCloudCard,
                                    hasNotificationPermission = hasNotificationPermission,
                                    onRequestNotificationPermission = {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            val activity = context as? Activity
                                            val permanentlyDenied = requestedNotifOnce &&
                                                activity != null &&
                                                !ActivityCompat.shouldShowRequestPermissionRationale(
                                                    activity,
                                                    Manifest.permission.POST_NOTIFICATIONS,
                                                )
                                            if (permanentlyDenied) {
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
                                            } else {
                                                requestedNotifOnce = true
                                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                            }
                                        }
                                    },
                                    onStartPendingUploadClick = viewModel::startPendingBackupNow,
                                    onToggleExpand = { showExpandedCloudCard = !showExpandedCloudCard },
                                    onOpenSmartReclaim = { showSmartReclaimSheet = true },
                                    onEngineClick = { showEngineSwitchSheet = true },
                                    onLoginClick = onOpenLogin,
                                    onRefreshQuotaClick = viewModel::refreshQuota,
                                    onDismissHyperOsWarning = viewModel::dismissHyperOsWarning,
                                )
                            }

                            if (permissionState != MediaPermissionState.GRANTED_FULL) {
                                item(
                                    key = "permission_banner",
                                    span = { GridItemSpan(maxLineSpan) },
                                ) {
                                    MediaPermissionCard(
                                        permissionState = permissionState,
                                        onRequestPermission = {
                                            permissionLauncher.launch(requiredMediaPermissions())
                                        },
                                        onOpenAppSettings = {
                                            val intent = Intent(
                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.fromParts("package", context.packageName, null),
                                            )
                                            context.startActivity(intent)
                                        },
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                                    )
                                }
                            }

                            if (flatItems.isEmpty()) {
                                item(
                                    key = "empty_or_loading_state",
                                    span = { GridItemSpan(maxLineSpan) },
                                ) {
                                    TimelineEmptyOrScanningSlot(
                                        syncProgressFlow = viewModel.syncProgress,
                                        isRefreshing = isRefreshing,
                                        filter = filter,
                                        isLoggedIn = accountState.isLoggedIn,
                                        hasPermission = permissionState != MediaPermissionState.DENIED,
                                        cloudServiceName = settings.cloudEngineMode.toCloudServiceName(),
                                        onLoginClick = onOpenLogin,
                                        onRefreshClick = { viewModel.refresh(includeCloud = accountState.isLoggedIn) },
                                    )
                                }
                            } else {
                                timelineGroups.forEach { group ->
                                    item(
                                        key = "date_${group.dayBucket}",
                                        span = { GridItemSpan(maxLineSpan) },
                                        contentType = "date_header",
                                    ) {
                                        val groupAllSelected = group.items.isNotEmpty() &&
                                            group.items.all { it.unifiedId in selectedIds }
                                        TimelineDateHeaderRow(
                                            group = group,
                                            locationsByDayFlow = container.locationResolver.locationsByDay,
                                            isSelectionMode = isSelectionMode,
                                            groupAllSelected = groupAllSelected,
                                            onToggleSelectGroup = { viewModel.toggleSelectGroup(group) },
                                        )
                                    }

                                    items(
                                        items = group.items,
                                        key = { it.unifiedId },
                                        contentType = { "media_tile" },
                                    ) { item ->
                                        val selected = item.unifiedId in selectedIds
                                        MediaTile(
                                            item = item,
                                            isSelected = selected,
                                            isSelectionMode = isSelectionMode,
                                            onClick = {
                                                if (isSelectionMode) {
                                                    viewModel.toggleSelect(item.unifiedId)
                                                } else {
                                                    onOpenViewer(item.unifiedId, filter, bucketName)
                                                }
                                            },
                                            onLongClick = {
                                                viewModel.toggleSelect(item.unifiedId)
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        // HyperOS 4 Right-Edge Timeline Fast Scrubber (Date + Location + Position)
                        if (timelineGroups.isNotEmpty()) {
                            TimelineFastScroller(
                                gridState = gridState,
                                groups = timelineGroups,
                                columnCount = columnCount,
                                leadingHeaderCount = leadingHeaderCount,
                                locationsByDayFlow = container.locationResolver.locationsByDay,
                                onScrubDayChanged = { dayBucket, dayItems ->
                                    container.locationResolver.requestLocationForDay(dayBucket, dayItems)
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }

            // HyperOS 4 Floating Glass Multi-Select Action Capsule
            AnimatedVisibility(
                visible = isSelectionMode,
                enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 12.dp),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(32.dp),
                    color = semantics.glassSurface,
                    border = BorderStroke(0.75.dp, semantics.glassBorder),
                    shadowElevation = 10.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SelectionActionItem(
                            icon = Icons.Rounded.CloudUpload,
                            label = "备份云端",
                            tint = if (selectionStats.localOnlyCount > 0) HyperOsBlue else HyperOsBlue.copy(alpha = 0.45f),
                            onClick = viewModel::backupSelected,
                            modifier = Modifier.weight(1f),
                        )
                        SelectionActionItem(
                            icon = Icons.Rounded.CleaningServices,
                            label = if (selectionStats.bothCount > 0) "释放(${selectionStats.bothCount})" else "释放本地",
                            tint = if (selectionStats.bothCount > 0) BothGreen else BothGreen.copy(alpha = 0.42f),
                            onClick = viewModel::requestReleaseLocalOnlySelected,
                            modifier = Modifier.weight(1f),
                        )
                        SelectionActionItem(
                            icon = Icons.Rounded.DeleteOutline,
                            label = "删除",
                            tint = DangerRed,
                            onClick = viewModel::requestDeleteSelected,
                            modifier = Modifier.weight(1f),
                        )
                        SelectionActionItem(
                            icon = Icons.Rounded.SelectAll,
                            label = if (allSelected) "全不选" else "全选",
                            tint = semantics.glassOnSurface,
                            onClick = viewModel::selectAllVisible,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    val plan = activeDeletePlan
    if (plan != null) {
        DeleteConfirmSheet(
            directEnabled = settings.useDirectDeleteIfGranted,
            protectCloudOriginals = settings.protectCloudOriginals,
            plan = plan,
            isDeleting = isDeleting,
            blockedReason = deleteBlockedMessage,
            engineMode = settings.cloudEngineMode,
            deleteProgress = deleteProgress,
            focusedReleaseOnly = focusedReleaseMode,
            onCancelDeleting = viewModel::cancelActiveDelete,
            onDismiss = viewModel::dismissDeleteSheet,
            onConfirmDelete = { mode, directReleaseConfirmed ->
                viewModel.confirmDelete(mode, directReleaseConfirmed)
            },
        )
    }

    if (showSmartReclaimSheet) {
        SmartSpaceReclaimSheet(
            bucketName = bucketName,
            releasableCount = mediaCounts.bothCount,
            releasableBytes = mediaCounts.releasableLocalBytes,
            onDismiss = { showSmartReclaimSheet = false },
            onSelectVideosOnly = {
                showSmartReclaimSheet = false
                viewModel.requestSmartReclaim(videosOnly = true, bucketName = bucketName, limit = 200)
            },
            onSelectOlderThanDays = { days ->
                showSmartReclaimSheet = false
                viewModel.requestSmartReclaim(olderThanDays = days, bucketName = bucketName, limit = 500)
            },
            onSelectLargestBatch = {
                showSmartReclaimSheet = false
                viewModel.requestSmartReclaim(videosOnly = false, olderThanDays = null, bucketName = bucketName, limit = 200)
            },
        )
    }

    if (showEngineSwitchSheet) {
        CloudEngineSwitcherSheet(
            currentMode = settings.cloudEngineMode,
            backupRootFolderName = settings.backupRootFolderName,
            onSelectMode = viewModel::switchCloudEngine,
            onDismiss = { showEngineSwitchSheet = false },
        )
    }
}

/**
 * HyperOS 4 style date section header (`5月26日 | 北京市, 顺义区`).
 * Collects [locationsByDayFlow] inside its own recomposition scope so asynchronous EXIF/GPS
 * reverse geocoding never recomposes surrounding photo tiles.
 */
@Composable
private fun TimelineDateHeaderRow(
    group: TimelineDateGroup,
    locationsByDayFlow: StateFlow<Map<Int, String>>,
    isSelectionMode: Boolean,
    groupAllSelected: Boolean,
    onToggleSelectGroup: () -> Unit,
) {
    val locationsByDay by locationsByDayFlow.collectAsStateWithLifecycle()
    val dayLocation = locationsByDay[group.dayBucket]?.takeIf { it.isNotBlank() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 14.dp, top = 16.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = group.headerLabel,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
            )
            if (dayLocation != null) {
                Text(
                    text = " | ",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                    maxLines = 1,
                )
                Text(
                    text = dayLocation,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = "${group.items.size} 项",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                maxLines = 1,
            )
        }
        if (isSelectionMode) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (groupAllSelected) "取消本日" else "全选本日",
                style = MaterialTheme.typography.labelMedium,
                color = HyperOsBlue,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onToggleSelectGroup)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

/**
 * Isolated recomposition scope for `syncProgress` so 4 Hz hashing / backfill / upload ticks
 * NEVER recompose the 20,000-item photo grid!
 */
@Composable
private fun TimelineCloudHeaderSection(
    isRootTimeline: Boolean,
    accountState: AccountUiState,
    syncProgressFlow: StateFlow<SyncProgressSnapshot>,
    deleteProgressFlow: StateFlow<DeleteProgressSnapshot?>,
    mediaCounts: MediaCounts,
    cloudEngineMode: CloudEngineMode,
    hyperOsConflictWarningDismissed: Boolean,
    expanded: Boolean,
    hasNotificationPermission: Boolean,
    onRequestNotificationPermission: () -> Unit,
    onStartPendingUploadClick: () -> Unit,
    onToggleExpand: () -> Unit,
    onOpenSmartReclaim: () -> Unit,
    onEngineClick: () -> Unit,
    onLoginClick: () -> Unit,
    onRefreshQuotaClick: () -> Unit,
    onDismissHyperOsWarning: () -> Unit,
) {
    val syncProgress by syncProgressFlow.collectAsStateWithLifecycle()
    val deleteProgress by deleteProgressFlow.collectAsStateWithLifecycle()
    val semantics = LocalGallerySemantics.current
    val hasActiveTask = deleteProgress != null ||
        syncProgress.isScanningLocal ||
        syncProgress.isUploading ||
        syncProgress.isDownloading ||
        syncProgress.isSyncingCloudIndex ||
        syncProgress.isHashing ||
        syncProgress.isBackfillingCloud ||
        syncProgress.pendingUploadCount > 0 ||
        !syncProgress.lastError.isNullOrBlank()
    if (!isRootTimeline && !hasActiveTask && !(mediaCounts.releasableLocalBytes > 0L && mediaCounts.bothCount > 0)) {
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (isRootTimeline) {
            CompactCloudStatusStrip(
                accountState = accountState,
                syncProgress = syncProgress,
                deleteProgress = deleteProgress,
                cloudEngineMode = cloudEngineMode,
                expanded = expanded,
                onToggleExpand = onToggleExpand,
                onLoginClick = onLoginClick,
            )
        }

        // Always-visible live task progress bars pinned right under the top strip
        LiveTaskProgressCard(
            syncProgress = syncProgress,
            deleteProgress = deleteProgress,
            mediaCounts = mediaCounts,
            cloudEngineMode = cloudEngineMode,
            hasNotificationPermission = hasNotificationPermission,
            onRequestNotificationPermission = onRequestNotificationPermission,
            onStartPendingUploadClick = onStartPendingUploadClick,
        )

        if (isRootTimeline) {
            AnimatedVisibility(
                visible = expanded ||
                    accountState.sessionExpired ||
                    accountState.e2eeWarning,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                QuotaBanner(
                    accountState = accountState,
                    syncProgress = syncProgress,
                    showHyperOsWarning = !hyperOsConflictWarningDismissed && expanded,
                    mediaCounts = mediaCounts,
                    cloudEngineMode = cloudEngineMode,
                    onEngineClick = onEngineClick,
                    onLoginClick = onLoginClick,
                    onRefreshQuotaClick = onRefreshQuotaClick,
                    onDismissHyperOsWarning = onDismissHyperOsWarning,
                )
            }
        }

        // One-tap Smart Space Reclaim banner whenever BOTH items occupy local storage
        if (mediaCounts.releasableLocalBytes > 0L && mediaCounts.bothCount > 0) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(onClick = onOpenSmartReclaim),
                shape = RoundedCornerShape(14.dp),
                color = semantics.bothContainer.copy(alpha = 0.62f),
                border = BorderStroke(0.6.dp, semantics.both.copy(alpha = 0.30f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CleaningServices,
                        contentDescription = null,
                        tint = semantics.both,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "智能空间瘦身 · 可安全释放 ${formatBytes(mediaCounts.releasableLocalBytes)}（${mediaCounts.bothCount} 项）",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = semantics.onBothContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = semantics.both,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TimelineEmptyOrScanningSlot(
    syncProgressFlow: StateFlow<SyncProgressSnapshot>,
    isRefreshing: Boolean,
    filter: DisplayFilter,
    isLoggedIn: Boolean,
    hasPermission: Boolean,
    cloudServiceName: String,
    onLoginClick: () -> Unit,
    onRefreshClick: () -> Unit,
) {
    val syncProgress by syncProgressFlow.collectAsStateWithLifecycle()
    if (syncProgress.isScanningLocal || isRefreshing) {
        TimelineScanningState(
            message = if (syncProgress.isSyncingCloudIndex && !syncProgress.isScanningLocal) {
                "正在同步${cloudServiceName}索引..."
            } else {
                "正在扫描本地相册..."
            },
        )
    } else {
        TimelineEmptyState(
            filter = filter,
            isLoggedIn = isLoggedIn,
            hasPermission = hasPermission,
            cloudServiceName = cloudServiceName,
            onLoginClick = onLoginClick,
            onRefreshClick = onRefreshClick,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SmartSpaceReclaimSheet(
    bucketName: String?,
    releasableCount: Int,
    releasableBytes: Long,
    onDismiss: () -> Unit,
    onSelectVideosOnly: () -> Unit,
    onSelectOlderThanDays: (Int) -> Unit,
    onSelectLargestBatch: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scopeTitle = if (bucketName.isNullOrBlank()) "全相册" else "「$bucketName」"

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
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(semantics.bothContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CleaningServices,
                        contentDescription = null,
                        tint = semantics.both,
                        modifier = Modifier.size(21.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "智能空间瘦身",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "${scopeTitle}共有 $releasableCount 项已同步云端，累计可释放 ${formatBytes(releasableBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SmartReclaimOptionRow(
                icon = Icons.Rounded.Videocam,
                tint = HyperOsBlue,
                title = "大视频优先释放（按体积降序）",
                subtitle = "优先释放已同步的 4K/高清视频，单个即可腾出数百 MB 空间",
                onClick = onSelectVideosOnly,
            )
            SmartReclaimOptionRow(
                icon = Icons.Rounded.History,
                tint = BothGreen,
                title = "释放 30 天前已同步的照片与视频",
                subtitle = "保留近一个月原件在本地，更早回忆安全转为官方云端缩略图",
                onClick = { onSelectOlderThanDays(30) },
            )
            SmartReclaimOptionRow(
                icon = Icons.Rounded.CalendarMonth,
                tint = BothGreen,
                title = "释放 90 天前已同步的照片与视频",
                subtitle = "仅释放三个月前已核验上云的历史文件（最多每批 500 项）",
                onClick = { onSelectOlderThanDays(90) },
            )
            SmartReclaimOptionRow(
                icon = Icons.Rounded.CalendarMonth,
                tint = CloudOnlyBlue,
                title = "释放 1 年前已同步的历史照片与视频",
                subtitle = "稳妥清理一年前的云端已备份原件，零风险保留云端原片",
                onClick = { onSelectOlderThanDays(365) },
            )
            SmartReclaimOptionRow(
                icon = Icons.Rounded.Storage,
                tint = LocalOnlyAmber,
                title = "按体积最大释放（前 200 项）",
                subtitle = "不限时间，直接挑出手机上最占空间的 200 个已同步文件",
                onClick = onSelectLargestBatch,
            )
        }
    }
}

@Composable
private fun SmartReclaimOptionRow(
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.6.dp, semantics.subtleDivider),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(19.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun CompactCloudStatusStrip(
    accountState: AccountUiState,
    syncProgress: SyncProgressSnapshot,
    deleteProgress: DeleteProgressSnapshot?,
    cloudEngineMode: CloudEngineMode,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onLoginClick: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    val isBusy = deleteProgress != null ||
        syncProgress.isScanningLocal ||
        syncProgress.isSyncingCloudIndex ||
        syncProgress.isBackfillingCloud ||
        syncProgress.isHashing ||
        syncProgress.isUploading ||
        syncProgress.isDownloading

    val activeFraction = if (isBusy) {
        SyncProgressCalculator.activeTaskFraction(syncProgress, deleteProgress)
    } else {
        null
    }
    val quotaFraction = accountState.quota?.let { q ->
        if (q.totalBytes > 0L) (q.usedBytes.toFloat() / q.totalBytes.toFloat()).coerceIn(0f, 1f) else null
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable {
                if (!accountState.isLoggedIn) onLoginClick() else onToggleExpand()
            },
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.5.dp, semantics.subtleDivider),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 1.8.dp,
                        color = HyperOsBlue,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Cloud,
                        contentDescription = null,
                        tint = if (accountState.isLoggedIn) HyperOsBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }

                val summaryText = when {
                    !accountState.isLoggedIn -> "点击登录小米账号 · 开启 Aether 双引擎云相册"
                    deleteProgress != null -> {
                        val pct = activeFraction?.let { " ${(it * 100).toInt()}%" } ?: ""
                        val phaseLabel = when (deleteProgress.phase) {
                            DeleteProgressPhase.VERIFYING_CLOUD -> "正在校验云端副本"
                            DeleteProgressPhase.DELETING_CLOUD -> "正在清理云端副本"
                            DeleteProgressPhase.FINALIZING -> "正在完成清理"
                            DeleteProgressPhase.RELEASING_LOCAL -> "正在释放本地空间"
                        }
                        "$phaseLabel ${deleteProgress.completed}/${deleteProgress.total}$pct"
                    }
                    syncProgress.isUploading -> {
                        val pct = activeFraction?.let { " ${(it * 100).toInt()}%" } ?: ""
                        val total = syncProgress.uploadTotalInBatch.coerceAtLeast(1)
                        val current = (syncProgress.uploadCompletedInBatch + 1).coerceAtMost(total)
                        "正在上传 $current/$total$pct"
                    }
                    syncProgress.isDownloading -> {
                        val pct = activeFraction?.let { " ${(it * 100).toInt()}%" } ?: ""
                        "正在下载原图$pct · ${syncProgress.currentDownloadFileName ?: ""}"
                    }
                    syncProgress.isSyncingCloudIndex -> "Rust 内核正在增量同步${cloudEngineMode.toCloudServiceName()}…"
                    syncProgress.isHashing -> "Rust 硬件极速校验 ${syncProgress.hashedCount}/${syncProgress.totalLocalToHash}"
                    syncProgress.isBackfillingCloud -> "后台补全全量云相册索引（已同步 ${syncProgress.syncedCloudCount} 项）…"
                    accountState.quota != null -> {
                        val q = accountState.quota
                        "小米云已用 ${formatBytes(q.usedBytes)} / ${formatBytes(q.totalBytes)} · 剩余 ${formatBytes(q.availableBytes)}"
                    }
                    else -> "Aether · ${cloudEngineMode.toCloudServiceName()}已连接"
                }

                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (accountState.isLoggedIn) {
                    if (!expanded) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(HyperOsBlue.copy(alpha = 0.11f))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BarChart,
                                contentDescription = null,
                                tint = HyperOsBlue,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = "统计",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = HyperOsBlue,
                            )
                        }
                    }
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (expanded) "收起详情" else "展开统计图表",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Text(
                        text = "登录",
                        style = MaterialTheme.typography.labelMedium,
                        color = HyperOsBlue,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // Sleek bottom micro-progress bar so progress / storage usage is always visible at a glance
            if (isBusy) {
                if (activeFraction != null) {
                    LinearProgressIndicator(
                        progress = { activeFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp),
                        color = if (deleteProgress != null || syncProgress.isHashing) BothGreen else HyperOsBlue,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        strokeCap = StrokeCap.Round,
                        gapSize = 0.dp,
                        drawStopIndicator = {},
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp),
                        color = HyperOsBlue,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        strokeCap = StrokeCap.Round,
                        gapSize = 0.dp,
                    )
                }
            } else if (quotaFraction != null) {
                LinearProgressIndicator(
                    progress = { quotaFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp),
                    color = if (quotaFraction >= 0.9f) DangerRed else HyperOsBlue.copy(alpha = 0.72f),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                    strokeCap = StrokeCap.Round,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            }
        }
    }
}

@Composable
private fun HyperOsFilterCapsule(
    selected: DisplayFilter,
    counts: MediaCounts,
    onSelect: (DisplayFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            FilterSegmentItem(
                label = "全部",
                count = counts.allCount,
                dotColor = HyperOsBlue,
                selected = selected == DisplayFilter.ALL,
                onClick = { onSelect(DisplayFilter.ALL) },
                modifier = Modifier.weight(1f),
            )
            FilterSegmentItem(
                label = "可释放",
                count = counts.bothCount,
                dotColor = BothGreen,
                selected = selected == DisplayFilter.BOTH,
                onClick = { onSelect(DisplayFilter.BOTH) },
                modifier = Modifier.weight(1f),
            )
            FilterSegmentItem(
                label = "仅本地",
                count = counts.localOnlyCount,
                dotColor = LocalOnlyAmber,
                selected = selected == DisplayFilter.LOCAL_ONLY,
                onClick = { onSelect(DisplayFilter.LOCAL_ONLY) },
                modifier = Modifier.weight(1f),
            )
            FilterSegmentItem(
                label = "仅云端",
                count = counts.cloudOnlyCount,
                dotColor = CloudOnlyBlue,
                selected = selected == DisplayFilter.CLOUD_ONLY,
                onClick = { onSelect(DisplayFilter.CLOUD_ONLY) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun FilterSegmentItem(
    label: String,
    count: Int,
    dotColor: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = if (selected) semantics.cardSurface else Color.Transparent,
        shadowElevation = if (selected) 1.5.dp else 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(if (selected) dotColor else dotColor.copy(alpha = 0.45f)),
                )
                Spacer(modifier = Modifier.width(3.dp))
                Text(
                    text = label,
                    fontSize = 11.5.sp,
                    lineHeight = 14.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Text(
                text = formatCompactCount(count),
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                },
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun MediaPermissionCard(
    permissionState: MediaPermissionState,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    val isPartial = permissionState == MediaPermissionState.GRANTED_PARTIAL

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = if (isPartial) semantics.localOnlyContainer else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
        border = BorderStroke(
            width = 1.dp,
            color = if (isPartial) semantics.localOnly.copy(alpha = 0.4f) else HyperOsBlue.copy(alpha = 0.35f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.PermMedia,
                    contentDescription = null,
                    tint = if (isPartial) semantics.localOnly else HyperOsBlue,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isPartial) {
                            "当前仅授权了部分照片访问权限"
                        } else {
                            "需要授权读取手机照片与视频"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (isPartial) {
                            "Android 14+ 限制了部分相册可见性，请授予「始终全部允许」以完整展示和去重本地相册。"
                        } else {
                            "授权后将扫描本地相册并与小米云智能去重合并展示。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isPartial) {
                    TextButton(onClick = onOpenAppSettings) {
                        Text("去系统设置")
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Button(
                    onClick = onRequestPermission,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isPartial) semantics.localOnly else HyperOsBlue,
                    ),
                ) {
                    Text(
                        text = if (isPartial) "授权全部照片" else "立即授权",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionActionItem(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(21.dp),
        )
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TimelineScanningState(
    message: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 72.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(34.dp),
            strokeWidth = 2.8.dp,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "正在读取手机相册与媒体索引，请稍候",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TimelineEmptyState(
    filter: DisplayFilter,
    isLoggedIn: Boolean,
    hasPermission: Boolean,
    cloudServiceName: String,
    onLoginClick: () -> Unit,
    onRefreshClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.PhotoLibrary,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
        }
        val (title, subtitle) = when (filter) {
            DisplayFilter.ALL -> {
                if (!hasPermission && !isLoggedIn) {
                    "暂无可展示的照片" to "授权手机相册或登录小米账号，即可开始统一管理"
                } else {
                    "暂无照片或视频" to "下拉或点击下方按钮即可重新扫描本地相册与$cloudServiceName"
                }
            }
            DisplayFilter.BOTH -> {
                if (!isLoggedIn) {
                    "尚未登录小米账号" to "登录后即可识别同时存于手机和${cloudServiceName}的可释放文件"
                } else {
                    "没有「可释放」项目" to "所有已同步到${cloudServiceName}的照片都已完成空间释放，或正在匹配指纹中"
                }
            }
            DisplayFilter.LOCAL_ONLY -> {
                "没有「仅本地」项目" to "所有本地照片都已备份至$cloudServiceName，或尚未扫描到本地媒体"
            }
            DisplayFilter.CLOUD_ONLY -> {
                if (!isLoggedIn) {
                    "尚未登录小米账号" to "登录后即可查看仅保存在${cloudServiceName}的照片和视频"
                } else {
                    "没有「仅云端」项目" to "当您释放手机本地空间后，仅保留在云端的照片会显示在这里"
                }
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(4.dp))
        if ((filter == DisplayFilter.CLOUD_ONLY || filter == DisplayFilter.BOTH) && !isLoggedIn) {
            Button(
                onClick = onLoginClick,
                shape = CircleShape,
            ) {
                Text("登录小米账号")
            }
        } else {
            FilledTonalButton(
                onClick = onRefreshClick,
                shape = CircleShape,
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("重新扫描")
            }
        }
    }
}
