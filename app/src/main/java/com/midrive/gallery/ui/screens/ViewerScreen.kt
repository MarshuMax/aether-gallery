package com.midrive.gallery.ui.screens

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.midrive.gallery.domain.DisplayFilter
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.UnifiedMediaItem
import com.midrive.gallery.rust.AetherNative
import com.midrive.gallery.ui.LocalAppContainer
import com.midrive.gallery.ui.components.DeleteConfirmSheet
import com.midrive.gallery.ui.components.StorageStatusPill
import com.midrive.gallery.ui.state.ViewerViewModel
import com.midrive.gallery.ui.state.singleViewModelFactory
import com.midrive.gallery.ui.theme.BothGreen
import com.midrive.gallery.ui.theme.CloudOnlyBlue
import com.midrive.gallery.ui.theme.DangerRed
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.util.formatBytes
import com.midrive.gallery.ui.util.formatDuration
import com.midrive.gallery.ui.util.toChineseLabel
import com.midrive.gallery.ui.util.toCloudServiceName
import com.midrive.gallery.ui.util.toCloudThumbModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val HYPER_DATE_FMT = DateTimeFormatter.ofPattern("yyyy年M月d日", Locale.CHINA)
private val HYPER_TIME_FMT = DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA)
private val HYPER_DETAIL_WEEK_FMT = DateTimeFormatter.ofPattern("EEEE  HH:mm", Locale.CHINA)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerScreen(
    initialUnifiedId: String,
    initialFilter: DisplayFilter,
    bucketName: String?,
    onNavigateBack: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val container = LocalAppContainer.current
    val viewModel: ViewerViewModel = viewModel(
        key = "viewer_${initialUnifiedId}_${initialFilter.name}_${bucketName ?: "all"}",
        factory = singleViewModelFactory {
            ViewerViewModel(
                repository = container.repository,
                initialUnifiedId = initialUnifiedId,
                filter = initialFilter,
                bucketName = bucketName,
            )
        },
    )

    val items by viewModel.items.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val activeDeletePlan by viewModel.activeDeletePlan.collectAsStateWithLifecycle()
    val focusedReleaseMode by viewModel.focusedReleaseMode.collectAsStateWithLifecycle()
    val deleteBlockedMessage by viewModel.deleteBlockedMessage.collectAsStateWithLifecycle()
    val deleteProgress by viewModel.deleteProgress.collectAsStateWithLifecycle()
    val isActionBusy by viewModel.isActionBusy.collectAsStateWithLifecycle()
    val downloadingItemId by viewModel.downloadingItemId.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    var showChrome by remember { mutableStateOf(true) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var showMorePopup by remember { mutableStateOf(false) }
    var pendingLocalBatchId by rememberSaveable { mutableStateOf<String?>(null) }
    var hadItemsPreviously by remember { mutableStateOf(false) }
    var activePageIndex by remember(initialUnifiedId) { mutableIntStateOf(-1) }

    // Dynamic white status/nav bar icons over black OLED viewer + true immersive bar toggle
    DisposableEffect(view) {
        val window = (context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val prevLightStatus = controller?.isAppearanceLightStatusBars ?: true
        val prevLightNav = controller?.isAppearanceLightNavigationBars ?: true
        if (controller != null) {
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        onDispose {
            if (controller != null) {
                controller.show(WindowInsetsCompat.Type.systemBars())
                controller.isAppearanceLightStatusBars = prevLightStatus
                controller.isAppearanceLightNavigationBars = prevLightNav
            }
        }
    }

    LaunchedEffect(showChrome, view) {
        val window = (context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (controller != null) {
            if (showChrome) {
                controller.show(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    LaunchedEffect(items.isEmpty()) {
        if (items.isNotEmpty()) {
            hadItemsPreviously = true
        } else if (hadItemsPreviously) {
            onNavigateBack()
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

    val resolvedCurrentIndex = if (activePageIndex >= 0 && items.isNotEmpty()) {
        activePageIndex.coerceIn(0, items.lastIndex)
    } else if (items.isNotEmpty()) {
        items.indexOfFirst { it.unifiedId == initialUnifiedId }.coerceAtLeast(0)
    } else {
        0
    }
    val currentItem = items.getOrNull(resolvedCurrentIndex)
    val isCurrentDownloading = currentItem != null && downloadingItemId == currentItem.unifiedId
    val isAnyDownloading = downloadingItemId != null
    val cloudServiceName = settings.cloudEngineMode.toCloudServiceName()

    fun launchShareChooser(readyItem: UnifiedMediaItem) {
        val localUriStr = readyItem.localContentUri?.takeIf { it.isNotBlank() } ?: return
        runCatching {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = readyItem.mimeType.ifBlank {
                    if (readyItem.mediaKind == MediaKind.VIDEO) "video/*" else "image/*"
                }
                putExtra(Intent.EXTRA_STREAM, Uri.parse(localUriStr))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "分享到"))
        }
    }

    fun shareItem(item: UnifiedMediaItem) {
        val needsOriginalDownload = item.displayState == DisplayState.CLOUD_ONLY ||
            item.isSlimThumbnail ||
            item.localContentUri.isNullOrBlank()
        if (needsOriginalDownload) {
            viewModel.downloadOriginalForShare(item) { refreshed ->
                launchShareChooser(refreshed)
            }
        } else {
            launchShareChooser(item)
        }
    }

    Scaffold(
        containerColor = Color.Black,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .navigationBarsPadding()
                    .padding(bottom = 86.dp),
            )
        },
    ) { _ ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            if (items.isEmpty()) {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center),
                )
                IconButton(
                    onClick = onNavigateBack,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回",
                        tint = Color.White,
                    )
                }
            } else {
                // Mount HorizontalPager ONLY once items are non-empty so initialPage resolves
                // directly on frame 1 with ZERO page-0 flash!
                ViewerMediaPager(
                    items = items,
                    initialUnifiedId = initialUnifiedId,
                    cloudServiceName = cloudServiceName,
                    showChrome = showChrome,
                    onPageChanged = { pageIdx ->
                        activePageIndex = pageIdx
                        showMorePopup = false
                        // Restore chrome when swiping onto a video so PlayerView never traps the user without Back/controls.
                        if (items.getOrNull(pageIdx)?.mediaKind == MediaKind.VIDEO) {
                            showChrome = true
                        }
                    },
                    onToggleChrome = {
                        showMorePopup = false
                        showChrome = !showChrome
                    },
                )
            }

            // HyperOS 4 Top Translucent Header (Date + Time | Album + Status Pill)
            AnimatedVisibility(
                visible = showChrome && currentItem != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                currentItem?.let { item ->
                    val zoned = remember(item.takenTimeMs) {
                        Instant.ofEpochMilli(item.takenTimeMs.coerceAtLeast(0L))
                            .atZone(ZoneId.systemDefault())
                    }
                    val dateTitle = remember(zoned) { HYPER_DATE_FMT.format(zoned) }
                    val timeSub = remember(zoned, item.bucketName) {
                        val hm = HYPER_TIME_FMT.format(zoned)
                        val album = item.bucketName.ifBlank { "相册" }
                        "$hm | $album"
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color.Black.copy(alpha = 0.72f),
                                        Color.Black.copy(alpha = 0.28f),
                                        Color.Transparent,
                                    )
                                )
                            )
                            .statusBarsPadding()
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "返回",
                                tint = Color.White,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            Text(
                                text = dateTitle,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = timeSub,
                                fontSize = 12.sp,
                                color = Color.White.copy(alpha = 0.78f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        StorageStatusPill(
                            displayState = item.displayState,
                            darkSurface = true,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                }
            }

            // Scrim to dismiss HyperOS floating "更多" menu on outside tap
            if (showMorePopup) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { showMorePopup = false },
                        ),
                )
            }

            // HyperOS 4 Floating Dark Frosted Glass "更多" Popup Card
            AnimatedVisibility(
                visible = showMorePopup && showChrome && currentItem != null,
                enter = fadeIn() + scaleIn(
                    initialScale = 0.92f,
                    transformOrigin = TransformOrigin(0.92f, 1f),
                ),
                exit = fadeOut() + scaleOut(
                    targetScale = 0.92f,
                    transformOrigin = TransformOrigin(0.92f, 1f),
                ),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 18.dp, bottom = 84.dp),
            ) {
                currentItem?.let { item ->
                    HyperOsMorePopupMenu(
                        item = item,
                        isDownloading = isCurrentDownloading,
                        canAct = !isActionBusy && !isAnyDownloading,
                        onShowDetails = {
                            showMorePopup = false
                            showInfoSheet = true
                        },
                        onDownloadOriginal = {
                            showMorePopup = false
                            viewModel.downloadOriginal(item)
                        },
                        onUploadToCloud = {
                            showMorePopup = false
                            viewModel.uploadToCloud(item)
                        },
                        onReleaseLocalOnly = {
                            showMorePopup = false
                            viewModel.requestReleaseLocalOnly(item)
                        },
                        onOpenThreeWayDelete = {
                            showMorePopup = false
                            viewModel.requestDelete(item)
                        },
                    )
                }
            }

            // HyperOS 4 Floating Frosted Glass Capsule Bottom Action Bar
            AnimatedVisibility(
                visible = showChrome && currentItem != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 12.dp),
            ) {
                currentItem?.let { item ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(32.dp),
                        color = Color(0xD91A1D24),
                        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
                        shadowElevation = 12.dp,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HyperOsCapsuleAction(
                                icon = Icons.Outlined.Share,
                                label = "发送",
                                tint = Color.White,
                                enabled = !isActionBusy && !isAnyDownloading,
                                onClick = {
                                    showMorePopup = false
                                    shareItem(item)
                                },
                                modifier = Modifier.weight(1f),
                            )

                            when (item.displayState) {
                                DisplayState.CLOUD_ONLY -> {
                                    HyperOsCapsuleAction(
                                        icon = Icons.Rounded.Download,
                                        label = if (isCurrentDownloading) "下载中" else "下载原图",
                                        tint = Color(0xFF60A5FA),
                                        isLoading = isCurrentDownloading,
                                        enabled = !isActionBusy && !isAnyDownloading,
                                        onClick = {
                                            showMorePopup = false
                                            viewModel.downloadOriginal(item)
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                DisplayState.LOCAL_ONLY -> {
                                    if (!item.isSlimThumbnail) {
                                        HyperOsCapsuleAction(
                                            icon = Icons.Rounded.CloudUpload,
                                            label = "上传云端",
                                            tint = Color(0xFF60A5FA),
                                            enabled = !isActionBusy && !isAnyDownloading,
                                            onClick = {
                                                showMorePopup = false
                                                viewModel.uploadToCloud(item)
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                                DisplayState.BOTH -> {
                                    HyperOsCapsuleAction(
                                        icon = Icons.Rounded.CleaningServices,
                                        label = "释放本地",
                                        tint = BothGreen,
                                        enabled = !isActionBusy && !isAnyDownloading,
                                        onClick = {
                                            showMorePopup = false
                                            viewModel.requestReleaseLocalOnly(item)
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }

                            HyperOsCapsuleAction(
                                icon = Icons.Outlined.Info,
                                label = "详情",
                                tint = Color.White,
                                enabled = true,
                                onClick = {
                                    showMorePopup = false
                                    showInfoSheet = true
                                },
                                modifier = Modifier.weight(1f),
                            )

                            HyperOsCapsuleAction(
                                icon = Icons.Outlined.DeleteOutline,
                                label = "删除",
                                tint = Color.White,
                                enabled = !isActionBusy && !isAnyDownloading,
                                onClick = {
                                    showMorePopup = false
                                    viewModel.requestDelete(item)
                                },
                                modifier = Modifier.weight(1f),
                            )

                            HyperOsCapsuleAction(
                                icon = Icons.Outlined.MoreHoriz,
                                label = "更多",
                                tint = if (showMorePopup) HyperOsBlue else Color.White,
                                enabled = true,
                                onClick = { showMorePopup = !showMorePopup },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            if (isActionBusy && activeDeletePlan == null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(22.dp),
                ) {
                    CircularProgressIndicator(color = Color.White, modifier = Modifier.size(30.dp))
                }
            }
        }
    }

    if (showInfoSheet && currentItem != null) {
        HyperOsDetailsSheet(
            item = currentItem,
            cloudServiceName = cloudServiceName,
            onDismiss = { showInfoSheet = false },
        )
    }

    val plan = activeDeletePlan
    if (plan != null) {
        DeleteConfirmSheet(
            directEnabled = settings.useDirectDeleteIfGranted,
            protectCloudOriginals = settings.protectCloudOriginals,
            plan = plan,
            isDeleting = isActionBusy,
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
}

@Composable
private fun ViewerMediaPager(
    items: List<UnifiedMediaItem>,
    initialUnifiedId: String,
    cloudServiceName: String,
    showChrome: Boolean,
    onPageChanged: (Int) -> Unit,
    onToggleChrome: () -> Unit,
) {
    val initialPage = remember(initialUnifiedId) {
        items.indexOfFirst { it.unifiedId == initialUnifiedId }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(
        initialPage = initialPage,
        pageCount = { items.size },
    )

    LaunchedEffect(pagerState.currentPage) {
        onPageChanged(pagerState.currentPage)
    }

    HorizontalPager(
        state = pagerState,
        key = { index -> items.getOrNull(index)?.unifiedId ?: index },
        modifier = Modifier.fillMaxSize(),
    ) { pageIndex ->
        val item = items.getOrNull(pageIndex) ?: return@HorizontalPager
        val isCurrent = pagerState.currentPage == pageIndex
        if (item.mediaKind == MediaKind.VIDEO) {
            CloudVideoPlayerPage(
                item = item,
                isCurrentPage = isCurrent,
                showChrome = showChrome,
                cloudServiceName = cloudServiceName,
                onToggleChrome = onToggleChrome,
            )
        } else {
            ZoomablePhotoPage(
                item = item,
                isCurrentPage = isCurrent,
                onToggleChrome = onToggleChrome,
            )
        }
    }
}

@Composable
private fun HyperOsCapsuleAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isLoading: Boolean = false,
) {
    Column(
        modifier = modifier
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 5.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = tint,
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (enabled) tint else tint.copy(alpha = 0.4f),
                modifier = Modifier.size(21.dp),
            )
        }
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            color = if (enabled) Color.White.copy(alpha = 0.92f) else Color.White.copy(alpha = 0.4f),
            maxLines = 1,
        )
    }
}

@Composable
private fun HyperOsMorePopupMenu(
    item: UnifiedMediaItem,
    isDownloading: Boolean,
    canAct: Boolean,
    onShowDetails: () -> Unit,
    onDownloadOriginal: () -> Unit,
    onUploadToCloud: () -> Unit,
    onReleaseLocalOnly: () -> Unit,
    onOpenThreeWayDelete: () -> Unit,
) {
    val sizeSuffix = if (item.sizeBytes > 0L) " (${formatBytes(item.sizeBytes)})" else ""
    val dividerColor = Color.White.copy(alpha = 0.12f)

    // Always dark frosted glass on OLED viewer to match the bottom capsule in both light & dark themes!
    Surface(
        modifier = Modifier.widthIn(min = 216.dp, max = 264.dp),
        shape = RoundedCornerShape(22.dp),
        color = Color(0xEB1C1F26),
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
        shadowElevation = 14.dp,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp),
        ) {
            HyperOsPopupRow(
                icon = Icons.Rounded.Info,
                label = "详情",
                tint = Color.White,
                enabled = true,
                onClick = onShowDetails,
            )

            if (item.displayState == DisplayState.CLOUD_ONLY) {
                HorizontalDivider(
                    color = dividerColor,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
                HyperOsPopupRow(
                    icon = Icons.Rounded.Download,
                    label = if (isDownloading) "正在下载原文件…" else "下载原文件$sizeSuffix",
                    tint = Color(0xFF60A5FA),
                    enabled = canAct,
                    onClick = onDownloadOriginal,
                )
            }

            if (item.displayState == DisplayState.LOCAL_ONLY && !item.isSlimThumbnail) {
                HorizontalDivider(
                    color = dividerColor,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
                HyperOsPopupRow(
                    icon = Icons.Rounded.CloudUpload,
                    label = "备份到小米云",
                    tint = Color(0xFF60A5FA),
                    enabled = canAct,
                    onClick = onUploadToCloud,
                )
            }

            if (item.displayState == DisplayState.BOTH) {
                HorizontalDivider(
                    color = dividerColor,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
                HyperOsPopupRow(
                    icon = Icons.Rounded.CleaningServices,
                    label = "仅删本地 · 保留云端",
                    tint = Color(0xFF6EE7B7),
                    enabled = canAct,
                    onClick = onReleaseLocalOnly,
                )
            }

            HorizontalDivider(
                color = dividerColor,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
            HyperOsPopupRow(
                icon = Icons.Outlined.DeleteOutline,
                label = "三选一安全删除…",
                tint = Color(0xFFF87171),
                enabled = canAct,
                onClick = onOpenThreeWayDelete,
            )
        }
    }
}

@Composable
private fun HyperOsPopupRow(
    icon: ImageVector,
    label: String,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) tint else tint.copy(alpha = 0.4f),
            modifier = Modifier.size(19.dp),
        )
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = if (enabled) tint else tint.copy(alpha = 0.4f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ZoomablePhotoPage(
    item: UnifiedMediaItem,
    isCurrentPage: Boolean,
    onToggleChrome: () -> Unit,
) {
    val context = LocalContext.current
    val container = LocalAppContainer.current

    var scale by remember(item.unifiedId) { mutableFloatStateOf(1f) }
    var offset by remember(item.unifiedId) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage && scale != 1f) {
            scale = 1f
            offset = Offset.Zero
        }
    }

    val model = remember(
        item.unifiedId,
        item.displayState,
        item.localContentUri,
        item.primaryCloudId,
        item.cloudThumbFileId,
        item.cloudThumbUrl,
        item.sha1,
    ) {
        item.toCloudThumbModel(preferFullResolution = item.displayState != DisplayState.CLOUD_ONLY)
    }

    val imageRequest = remember(model) {
        ImageRequest.Builder(context)
            .data(model)
            .crossfade(true)
            .build()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .pointerInput(item.unifiedId) {
                detectTapGestures(
                    onTap = { onToggleChrome() },
                    onDoubleTap = {
                        if (scale > 1.1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    },
                )
            }
            .pointerInput(item.unifiedId) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()

                        if (pressedCount >= 2 || scale > 1.02f) {
                            val newScale = (scale * zoomChange).coerceIn(1f, 5f)
                            scale = newScale
                            if (newScale <= 1.01f) {
                                offset = Offset.Zero
                            } else {
                                val maxX = (containerSize.width * (newScale - 1f)) / 2f
                                val maxY = (containerSize.height * (newScale - 1f)) / 2f
                                offset = Offset(
                                    x = (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                    y = (offset.y + panChange.y).coerceIn(-maxY, maxY),
                                )
                            }
                            if (pressedCount >= 2 || newScale > 1.02f) {
                                event.changes.forEach { change ->
                                    if (change.positionChanged()) {
                                        change.consume()
                                    }
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = imageRequest,
            imageLoader = container.imageLoader,
            contentDescription = item.displayName,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun CloudVideoPlayerPage(
    item: UnifiedMediaItem,
    isCurrentPage: Boolean,
    showChrome: Boolean,
    cloudServiceName: String,
    onToggleChrome: () -> Unit,
) {
    val context = LocalContext.current
    val container = LocalAppContainer.current

    // Defer ExoPlayer creation until the video is actually the active page (zero neighbor codec churn!)
    if (!isCurrentPage) {
        val posterModel = remember(
            item.unifiedId,
            item.localContentUri,
            item.cloudThumbFileId,
            item.cloudThumbUrl,
            item.primaryCloudId,
            item.sha1,
        ) {
            item.toCloudThumbModel(preferFullResolution = false)
        }
        val posterRequest = remember(posterModel) {
            ImageRequest.Builder(context)
                .data(posterModel)
                .crossfade(true)
                .build()
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            AsyncImage(
                model = posterRequest,
                imageLoader = container.imageLoader,
                contentDescription = item.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "播放视频",
                    tint = Color.White,
                    modifier = Modifier.size(34.dp),
                )
            }
        }
        return
    }

    var retryKey by remember(item.unifiedId) { mutableIntStateOf(0) }
    var isBuffering by remember(item.unifiedId) { mutableStateOf(true) }
    var playbackError by remember(item.unifiedId) { mutableStateOf<String?>(null) }

    val isCloudStream = !item.primaryCloudId.isNullOrBlank() && (
        item.displayState == DisplayState.CLOUD_ONLY ||
            item.isSlimThumbnail ||
            item.localContentUri.isNullOrBlank()
        )
    val videoUri = remember(item.localContentUri, item.primaryCloudId, isCloudStream) {
        when {
            !isCloudStream && !item.localContentUri.isNullOrBlank() -> Uri.parse(item.localContentUri)
            !item.primaryCloudId.isNullOrBlank() -> Uri.parse("micloud://file/${item.primaryCloudId}")
            !item.localContentUri.isNullOrBlank() -> Uri.parse(item.localContentUri)
            else -> null
        }
    }

    if (videoUri == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(onClick = onToggleChrome),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "无法解析视频播放地址",
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }

    val exoPlayer = remember(item.unifiedId, videoUri, retryKey) {
        val builder = ExoPlayer.Builder(context)
        if (isCloudStream) {
            builder.setMediaSourceFactory(
                DefaultMediaSourceFactory(container.createCloudMediaDataSourceFactory()),
            )
        }
        builder.build().apply {
            setMediaItem(MediaItem.fromUri(videoUri))
            playWhenReady = true
            prepare()
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    playbackError = null
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                playbackError = error.localizedMessage ?: "视频流加载失败（请检查网络或小米云会话）"
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        exoPlayer.pause()
    }

    val playerModifier = if (showChrome) {
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(top = 62.dp, bottom = 86.dp)
    } else {
        Modifier.fillMaxSize()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    player = exoPlayer
                    useController = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                }
            },
            update = { view ->
                if (view.player != exoPlayer) {
                    view.player = exoPlayer
                }
            },
            onRelease = { view ->
                view.player = null
            },
            modifier = playerModifier,
        )

        if (isBuffering && playbackError == null) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(color = Color.White)
                if (isCloudStream) {
                    Text(
                        text = "正在通过${cloudServiceName}分段缓冲视频…",
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        if (playbackError != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xCC1E1E24),
                modifier = Modifier.padding(24.dp),
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = DangerRed,
                        modifier = Modifier.size(32.dp),
                    )
                    Text(
                        text = playbackError ?: "播放失败",
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = {
                            playbackError = null
                            isBuffering = true
                            retryKey++
                        },
                        shape = CircleShape,
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("重试播放")
                    }
                }
            }
        }
    }
}

/**
 * HyperOS 4 Gallery-style two-column Details Sheet (`拍摄时间`, `文件信息` with blue ☁️ icon, etc.).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HyperOsDetailsSheet(
    item: UnifiedMediaItem,
    cloudServiceName: String,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val zoned = remember(item.takenTimeMs) {
        Instant.ofEpochMilli(item.takenTimeMs.coerceAtLeast(0L)).atZone(ZoneId.systemDefault())
    }
    val dateLine = remember(zoned) { HYPER_DATE_FMT.format(zoned) }
    val weekTimeLine = remember(zoned) { HYPER_DETAIL_WEEK_FMT.format(zoned) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "详情",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                StorageStatusPill(displayState = item.displayState)
            }

            HyperOsDetailRow(label = "拍摄时间") {
                Text(
                    text = dateLine,
                    style = MaterialTheme.typography.bodyLarge,
                    color = HyperOsBlue,
                )
                Text(
                    text = weekTimeLine,
                    style = MaterialTheme.typography.bodyMedium,
                    color = HyperOsBlue,
                )
            }

            HyperOsDetailRow(label = "文件信息") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (item.cloudCount > 0) {
                        Icon(
                            imageVector = Icons.Rounded.Cloud,
                            contentDescription = "已同步云端",
                            tint = CloudOnlyBlue,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (item.cloudCount > 0) HyperOsBlue else MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val resText = if (item.width > 0 && item.height > 0) "  ${item.width}x${item.height}px" else ""
                val durText = if (item.mediaKind == MediaKind.VIDEO && item.durationMs > 0L) {
                    "  ${formatDuration(item.durationMs)}"
                } else {
                    ""
                }
                Text(
                    text = "${formatBytes(item.sizeBytes)}$resText$durText",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HyperOsDetailRow(label = "所属相册") {
                Text(
                    text = item.bucketName.ifBlank { "默认相册" },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (item.isMotionPhoto) {
                        "${item.mimeType} · 实况动态照片"
                    } else {
                        item.mimeType
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HyperOsDetailRow(label = "存储分布") {
                Text(
                    text = "${item.displayState.toChineseLabel()}（${item.syncStatus.toChineseLabel()}）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "本地 ${item.localCount} 份 · $cloudServiceName ${item.cloudCount} 份",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HyperOsDetailRow(label = "SHA-1") {
                Text(
                    text = item.sha1 ?: "尚未计算",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HyperOsDetailRow(label = "同步内核") {
                Text(
                    text = AetherNative.engineVersionOrFallback(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!item.lastError.isNullOrBlank()) {
                HyperOsDetailRow(label = "最近异常") {
                    Text(
                        text = item.lastError,
                        style = MaterialTheme.typography.bodySmall,
                        color = DangerRed,
                    )
                }
            }
        }
    }
}

@Composable
private fun HyperOsDetailRow(
    label: String,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = "$label：",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(86.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            content()
        }
    }
}
