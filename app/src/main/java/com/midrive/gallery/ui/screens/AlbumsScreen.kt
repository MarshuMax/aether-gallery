package com.midrive.gallery.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PhotoAlbum
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.domain.AlbumSummary
import com.midrive.gallery.domain.DisplayFilter
import com.midrive.gallery.ui.LocalAppContainer
import com.midrive.gallery.ui.state.AlbumsViewModel
import com.midrive.gallery.ui.state.singleViewModelFactory
import com.midrive.gallery.ui.theme.BothGreen
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.util.formatBytes
import com.midrive.gallery.ui.util.toCloudThumbModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlbumsScreen(
    onOpenAlbum: (bucketName: String, filter: DisplayFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = LocalAppContainer.current
    val viewModel: AlbumsViewModel = viewModel(
        factory = singleViewModelFactory { AlbumsViewModel(container.repository) },
    )

    val albums by viewModel.albums.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    val totalReleasableBytes = remember(albums) {
        albums.sumOf { it.releasableLocalBytes }
    }
    val topReleasableAlbum = remember(albums) {
        albums.maxByOrNull { it.releasableLocalBytes }?.takeIf { it.releasableLocalBytes > 0L }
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
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "相册",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    if (albums.isNotEmpty()) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Text(
                                text = "${albums.size}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                IconButton(onClick = viewModel::refresh) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新相册",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = viewModel::refresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 6.dp,
                    bottom = 116.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                if (totalReleasableBytes > 0L && topReleasableAlbum != null) {
                    item(
                        key = "album_reclaim_bar_chart",
                        span = { GridItemSpan(maxLineSpan) },
                    ) {
                        com.midrive.gallery.ui.components.AlbumReclaimBarChartCard(
                            albums = albums,
                            totalReleasableBytes = totalReleasableBytes,
                            onSelectAlbum = { bucket ->
                                onOpenAlbum(bucket, DisplayFilter.BOTH)
                            },
                        )
                    }
                }

                item(
                    key = "album_backup_hint",
                    span = { GridItemSpan(maxLineSpan) },
                ) {
                    val semantics = LocalGallerySemantics.current
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(0.5.dp, semantics.subtleDivider),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Backup,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = if (settings.autoBackupEnabled) {
                                    if (settings.cloudEngineMode == CloudEngineMode.XIAOMI_GALLERY) {
                                        "自动备份已开：点击相册右上角云朵可切换是否备份"
                                    } else {
                                        "自动备份已开：已勾选相册将增量传至 /${settings.backupRootFolderName}"
                                    }
                                } else {
                                    "点击封面右上角云朵可预设需要备份的相册"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (albums.isEmpty()) {
                    item(
                        key = "empty_albums",
                        span = { GridItemSpan(maxLineSpan) },
                    ) {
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
                                    imageVector = Icons.Rounded.PhotoAlbum,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                            Text(
                                text = "暂无相册分组",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "完成本地相册扫描或云端索引同步后，将按文件夹自动归类",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(
                        items = albums,
                        key = { it.bucketName },
                    ) { album ->
                        HyperOsAlbumCard(
                            album = album,
                            onClick = { onOpenAlbum(album.bucketName, DisplayFilter.ALL) },
                            onClickReleasable = { onOpenAlbum(album.bucketName, DisplayFilter.BOTH) },
                            onToggleBackup = { enabled ->
                                viewModel.toggleAlbumBackup(album.bucketName, enabled)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HyperOsAlbumCard(
    album: AlbumSummary,
    onClick: () -> Unit,
    onClickReleasable: () -> Unit,
    onToggleBackup: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val container = LocalAppContainer.current
    val semantics = LocalGallerySemantics.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // HyperOS 4 clean rounded-square cover thumbnail
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            val cover = album.coverItem
            if (cover != null) {
                val thumbModel = remember(
                    cover.unifiedId,
                    cover.localContentUri,
                    cover.cloudThumbFileId,
                    cover.cloudThumbUrl,
                    cover.primaryCloudId,
                ) {
                    cover.toCloudThumbModel(preferFullResolution = false)
                }
                val req = remember(thumbModel) {
                    ImageRequest.Builder(context)
                        .data(thumbModel)
                        .crossfade(true)
                        .build()
                }
                AsyncImage(
                    model = req,
                    imageLoader = container.imageLoader,
                    contentDescription = album.bucketName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(40.dp),
                )
            }

            // Compact top-right backup toggle pill
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .clip(CircleShape)
                    .clickable { onToggleBackup(!album.isBackupSelected) },
                shape = CircleShape,
                color = if (album.isBackupSelected) {
                    BothGreen.copy(alpha = 0.90f)
                } else {
                    Color.Black.copy(alpha = 0.44f)
                },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = if (album.isBackupSelected) Icons.Rounded.CloudDone else Icons.Rounded.CloudOff,
                        contentDescription = if (album.isBackupSelected) "已开启备份" else "未开启备份",
                        tint = Color.White,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = if (album.isBackupSelected) "同步" else "忽略",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            // Bottom-left quick reclaimable pill (1-tap jump into releasable filter for this album)
            if (album.releasableLocalBytes > 0L) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onClickReleasable),
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.62f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CleaningServices,
                            contentDescription = null,
                            tint = Color(0xFF6EE7B7),
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = "可释放 ${formatBytes(album.releasableLocalBytes)}",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // Clean Xiaomi Gallery title + count below cover (zero card border clutter!)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = album.bucketName.ifBlank { "未命名相册" },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "${album.totalCount}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(modifier = Modifier.width(1.dp))
                Text(
                    text = "本地 ${album.localCount} · 云端 ${album.cloudCount}",
                    style = MaterialTheme.typography.labelSmall,
                    color = semantics.subtleDivider.let { MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f) },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (album.totalCount > 0) {
                val cloudCoverage = (album.cloudCount.toFloat() / album.totalCount.toFloat()).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 3.dp)
                        .height(3.5.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    if (cloudCoverage > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(cloudCoverage.coerceAtLeast(0.04f))
                                .height(3.5.dp)
                                .clip(CircleShape)
                                .background(
                                    if (album.releasableLocalBytes > 0L) BothGreen else com.midrive.gallery.ui.theme.CloudOnlyBlue,
                                ),
                        )
                    }
                }
            }
        }
    }
}
