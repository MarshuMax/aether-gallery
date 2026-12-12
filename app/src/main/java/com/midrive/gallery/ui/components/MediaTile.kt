package com.midrive.gallery.ui.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.SyncStatus
import com.midrive.gallery.domain.UnifiedMediaItem
import com.midrive.gallery.ui.LocalAppContainer
import com.midrive.gallery.ui.theme.BothGreen
import com.midrive.gallery.ui.theme.CloudOnlyBlue
import com.midrive.gallery.ui.theme.DangerRed
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.theme.LocalOnlyAmber
import com.midrive.gallery.ui.util.formatDuration
import com.midrive.gallery.ui.util.toChineseLabel
import com.midrive.gallery.ui.util.toCloudThumbModel

private val TileBottomScrimBrush = Brush.verticalGradient(
    0.68f to Color.Transparent,
    1.0f to Color.Black.copy(alpha = 0.28f),
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaTile(
    item: UnifiedMediaItem,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val container = LocalAppContainer.current
    val innerPadding = if (isSelectionMode) {
        val animated by animateDpAsState(
            targetValue = if (isSelected) 6.dp else 0.dp,
            label = "tile_select_padding",
        )
        animated
    } else {
        0.dp
    }
    val cornerRadius = if (isSelectionMode) {
        val animated by animateDpAsState(
            targetValue = if (isSelected) 10.dp else 0.dp,
            label = "tile_select_corner",
        )
        animated
    } else {
        0.dp
    }

    val thumbModel = remember(
        item.unifiedId,
        item.localContentUri,
        item.cloudThumbFileId,
        item.cloudThumbUrl,
        item.primaryCloudId,
        item.sha1,
    ) {
        item.toCloudThumbModel(preferFullResolution = false)
    }

    val imageRequest = remember(thumbModel) {
        ImageRequest.Builder(context)
            .data(thumbModel)
            .crossfade(160)
            .build()
    }

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .background(
                if (isSelected) HyperOsBlue.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant,
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .clip(RoundedCornerShape(cornerRadius))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .then(
                    if (isSelected) {
                        Modifier.border(2.dp, HyperOsBlue, RoundedCornerShape(cornerRadius))
                    } else {
                        Modifier
                    }
                ),
        ) {
            AsyncImage(
                model = imageRequest,
                imageLoader = container.imageLoader,
                contentDescription = item.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )

            // Whisper-light bottom edge scrim only (keeps photos crisp & bright like HyperOS Gallery)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(TileBottomScrimBrush),
            )

            // Top-right selection circle (HyperOS 4 Gallery puts checkboxes at top-right!)
            if (isSelectionMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp),
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = "已选中",
                            tint = HyperOsBlue,
                            modifier = Modifier
                                .size(22.dp)
                                .background(Color.White, CircleShape),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.RadioButtonUnchecked,
                            contentDescription = "未选中",
                            tint = Color.White.copy(alpha = 0.92f),
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }

            // Top-left: Subtle Motion Photo tag
            if (item.isMotionPhoto && !isSelectionMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = "动态",
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 11.sp,
                    )
                }
            }

            // Bottom-left: Subtle HyperOS-style storage / sync status micro-badge
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp),
            ) {
                when (item.syncStatus) {
                    SyncStatus.UPLOADING,
                    SyncStatus.DOWNLOADING,
                    SyncStatus.DELETING_LOCAL,
                    SyncStatus.DELETING_CLOUD,
                    SyncStatus.DELETING_BOTH,
                    SyncStatus.HASHING,
                    SyncStatus.QUEUED_UPLOAD,
                    SyncStatus.QUEUED_DOWNLOAD,
                    -> {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.56f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(11.dp),
                                strokeWidth = 1.5.dp,
                                color = Color.White,
                            )
                        }
                    }

                    SyncStatus.FAILED,
                    SyncStatus.CONFLICT,
                    -> {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(DangerRed.copy(alpha = 0.92f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = "同步异常",
                                tint = Color.White,
                                modifier = Modifier.size(11.dp),
                            )
                        }
                    }

                    SyncStatus.IDLE -> {
                        StorageMicroBadge(displayState = item.displayState)
                    }
                }
            }

            // Bottom-right: Clean HyperOS video duration tag
            if (item.mediaKind == MediaKind.VIDEO) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.52f))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(10.dp),
                    )
                    Text(
                        text = formatDuration(item.durationMs),
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 12.sp,
                    )
                }
            }
        }
    }
}

@Composable
fun StorageMicroBadge(
    displayState: DisplayState,
    modifier: Modifier = Modifier,
) {
    val (bgColor, icon, desc) = when (displayState) {
        DisplayState.BOTH -> Triple(BothGreen.copy(alpha = 0.85f), Icons.Rounded.CloudDone, "云端+本地")
        DisplayState.CLOUD_ONLY -> Triple(CloudOnlyBlue.copy(alpha = 0.90f), Icons.Rounded.Cloud, "仅云端")
        DisplayState.LOCAL_ONLY -> Triple(LocalOnlyAmber.copy(alpha = 0.88f), Icons.Rounded.Smartphone, "仅本地")
    }

    Box(
        modifier = modifier
            .size(17.dp)
            .clip(CircleShape)
            .background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = desc,
            tint = Color.White,
            modifier = Modifier.size(10.5.dp),
        )
    }
}

@Composable
fun StorageStatusPill(
    displayState: DisplayState,
    darkSurface: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    val (bg, fg, icon) = when (displayState) {
        DisplayState.BOTH -> Triple(
            if (darkSurface) BothGreen.copy(alpha = 0.24f) else semantics.bothContainer,
            if (darkSurface) Color(0xFF6EE7B7) else semantics.onBothContainer,
            Icons.Rounded.CloudDone,
        )
        DisplayState.CLOUD_ONLY -> Triple(
            if (darkSurface) CloudOnlyBlue.copy(alpha = 0.28f) else semantics.cloudOnlyContainer,
            if (darkSurface) Color(0xFF93C5FD) else semantics.onCloudOnlyContainer,
            Icons.Rounded.Cloud,
        )
        DisplayState.LOCAL_ONLY -> Triple(
            if (darkSurface) LocalOnlyAmber.copy(alpha = 0.26f) else semantics.localOnlyContainer,
            if (darkSurface) Color(0xFFFCD34D) else semantics.onLocalOnlyContainer,
            Icons.Rounded.Smartphone,
        )
    }

    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = bg,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = displayState.toChineseLabel(),
                style = MaterialTheme.typography.labelSmall,
                color = fg,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
