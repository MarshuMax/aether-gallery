package com.midrive.gallery.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.midrive.gallery.ui.state.TimelineDateGroup
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure row-weighted geometry model mapping between `LazyVerticalGrid` indices and `[0f, 1f]`
 * scrubber fractions in $O(\log G)$ time (JVM unit-testable without Android dependencies).
 */
@Immutable
data class TimelineScrubEntry(
    val dayBucket: Int,
    val headerGridIndex: Int,
    val itemCount: Int,
    val photoRows: Int,
    val rowStart: Float,
    val rowEnd: Float,
    val firstItemFlatIndex: Int,
    val primaryBucketName: String,
) {
    val endGridIndex: Int
        get() = headerGridIndex + itemCount

    val year: Int
        get() = if (dayBucket > 0) dayBucket / 10000 else 0

    val month: Int
        get() = if (dayBucket > 0) (dayBucket % 10000) / 100 else 0

    val day: Int
        get() = if (dayBucket > 0) dayBucket % 100 else 0
}

@Immutable
data class TimelineMilestoneTag(
    val label: String,
    val year: Int,
    val month: Int,
    val fraction: Float,
    val targetGridIndex: Int,
)

@Immutable
data class ScrubTarget(
    val gridIndex: Int,
    val entry: TimelineScrubEntry,
    val approxItemNumber: Int,
    val totalItems: Int,
    val progressPercent: Int,
)

@Immutable
class TimelineScrubIndex(
    val entries: List<TimelineScrubEntry>,
    val columnCount: Int,
    val leadingHeaderCount: Int,
    val totalRows: Float,
    val totalItems: Int,
    val milestones: List<TimelineMilestoneTag>,
) {
    val isEmpty: Boolean
        get() = entries.isEmpty() || totalRows <= 0f

    /**
     * Maps normalized scrubber fraction `t ∈ [0f, 1f]` to the exact target `LazyVerticalGrid`
     * index and metadata in $O(\log G)$ time via binary search.
     */
    fun resolveAtFraction(fraction: Float): ScrubTarget? {
        if (isEmpty) return null
        val t = fraction.coerceIn(0f, 1f)
        if (t <= 0.001f) {
            val first = entries.first()
            return ScrubTarget(
                gridIndex = 0,
                entry = first,
                approxItemNumber = 1,
                totalItems = totalItems,
                progressPercent = 0,
            )
        }
        if (t >= 0.999f) {
            val last = entries.last()
            return ScrubTarget(
                gridIndex = last.endGridIndex,
                entry = last,
                approxItemNumber = totalItems,
                totalItems = totalItems,
                progressPercent = 100,
            )
        }

        val targetRow = t * totalRows
        val entryIdx = findEntryIndexForRow(targetRow)
        val entry = entries[entryIdx]
        val localRowOffset = (targetRow - entry.rowStart - HEADER_ROW_WEIGHT).coerceAtLeast(0f)
        val photoRowIndex = localRowOffset.toInt().coerceIn(0, (entry.photoRows - 1).coerceAtLeast(0))

        val gridIndex = if (localRowOffset <= 0.15f || entry.photoRows <= 1) {
            entry.headerGridIndex
        } else {
            (entry.headerGridIndex + 1 + photoRowIndex * columnCount).coerceAtMost(entry.endGridIndex)
        }
        val itemOffsetInGroup = (photoRowIndex * columnCount).coerceIn(0, (entry.itemCount - 1).coerceAtLeast(0))
        val approxItem = (entry.firstItemFlatIndex + itemOffsetInGroup + 1).coerceIn(1, totalItems.coerceAtLeast(1))
        val pct = (t * 100f).roundToInt().coerceIn(0, 100)

        return ScrubTarget(
            gridIndex = gridIndex,
            entry = entry,
            approxItemNumber = approxItem,
            totalItems = totalItems,
            progressPercent = pct,
        )
    }

    /**
     * Reverse-maps the grid's current `firstVisibleItemIndex` to `[0f, 1f]` thumb position in $O(\log G)$ time.
     */
    fun fractionForGridPosition(
        firstVisibleItemIndex: Int,
        canScrollBackward: Boolean,
        canScrollForward: Boolean,
    ): Float {
        if (isEmpty) return 0f
        if (!canScrollBackward) return 0f
        if (!canScrollForward) return 1f
        if (firstVisibleItemIndex <= leadingHeaderCount) return 0f

        val entryIdx = findEntryIndexForGridIndex(firstVisibleItemIndex)
        val entry = entries[entryIdx]
        val itemOffset = (firstVisibleItemIndex - entry.headerGridIndex - 1).coerceAtLeast(0)
        val rowInGroup = if (firstVisibleItemIndex <= entry.headerGridIndex) {
            0f
        } else {
            HEADER_ROW_WEIGHT + (itemOffset / columnCount).toFloat()
        }
        return ((entry.rowStart + rowInGroup) / totalRows).coerceIn(0f, 1f)
    }

    /**
     * Filters [milestones] so adjacent labels along the right track always maintain at least
     * [minSpacingPx] vertical separation and never overlap.
     */
    fun filterVisibleMilestones(trackHeightPx: Float, minSpacingPx: Float): List<TimelineMilestoneTag> {
        if (milestones.isEmpty() || trackHeightPx <= 0f) return emptyList()
        val result = ArrayList<TimelineMilestoneTag>(milestones.size)
        var lastAcceptedY = -Float.MAX_VALUE
        for (tag in milestones) {
            val y = tag.fraction * trackHeightPx
            if (y - lastAcceptedY >= minSpacingPx) {
                result.add(tag)
                lastAcceptedY = y
            }
        }
        return result
    }

    private fun findEntryIndexForRow(targetRow: Float): Int {
        var lo = 0
        var hi = entries.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val e = entries[mid]
            when {
                targetRow < e.rowStart -> hi = mid - 1
                targetRow > e.rowEnd -> lo = mid + 1
                else -> return mid
            }
        }
        return lo.coerceIn(0, entries.lastIndex)
    }

    private fun findEntryIndexForGridIndex(gridIndex: Int): Int {
        var lo = 0
        var hi = entries.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val e = entries[mid]
            when {
                gridIndex < e.headerGridIndex -> hi = mid - 1
                gridIndex > e.endGridIndex -> lo = mid + 1
                else -> return mid
            }
        }
        return lo.coerceIn(0, entries.lastIndex)
    }

    companion object {
        internal const val HEADER_ROW_WEIGHT = 0.42f

        fun build(
            groups: List<TimelineDateGroup>,
            columnCount: Int,
            leadingHeaderCount: Int,
        ): TimelineScrubIndex {
            val safeCols = columnCount.coerceAtLeast(1)
            if (groups.isEmpty()) {
                return TimelineScrubIndex(
                    entries = emptyList(),
                    columnCount = safeCols,
                    leadingHeaderCount = leadingHeaderCount,
                    totalRows = 0f,
                    totalItems = 0,
                    milestones = emptyList(),
                )
            }

            val entries = ArrayList<TimelineScrubEntry>(groups.size)
            var currentGridIdx = leadingHeaderCount
            var currentRow = 0f
            var flatIdx = 0

            for (group in groups) {
                val count = group.items.size
                val photoRows = ((count + safeCols - 1) / safeCols).coerceAtLeast(1)
                val rowStart = currentRow
                val rowEnd = rowStart + HEADER_ROW_WEIGHT + photoRows.toFloat()
                val primaryBucket = group.items.firstOrNull()?.bucketName?.ifBlank { "相册" } ?: "相册"
                entries.add(
                    TimelineScrubEntry(
                        dayBucket = group.dayBucket,
                        headerGridIndex = currentGridIdx,
                        itemCount = count,
                        photoRows = photoRows,
                        rowStart = rowStart,
                        rowEnd = rowEnd,
                        firstItemFlatIndex = flatIdx,
                        primaryBucketName = primaryBucket,
                    ),
                )
                currentGridIdx += 1 + count
                currentRow = rowEnd
                flatIdx += count
            }

            val totalRows = currentRow.coerceAtLeast(1f)
            val milestones = buildMilestones(entries, totalRows)

            return TimelineScrubIndex(
                entries = entries,
                columnCount = safeCols,
                leadingHeaderCount = leadingHeaderCount,
                totalRows = totalRows,
                totalItems = flatIdx,
                milestones = milestones,
            )
        }

        private fun buildMilestones(
            entries: List<TimelineScrubEntry>,
            totalRows: Float,
        ): List<TimelineMilestoneTag> {
            val distinctYears = entries.asSequence().map { it.year }.filter { it >= 1970 }.distinct().toList()
            val tags = mutableListOf<TimelineMilestoneTag>()

            if (distinctYears.size >= 2) {
                var lastYear = -1
                for (entry in entries) {
                    if (entry.year >= 1970 && entry.year != lastYear) {
                        lastYear = entry.year
                        tags.add(
                            TimelineMilestoneTag(
                                label = "${entry.year}",
                                year = entry.year,
                                month = entry.month,
                                fraction = (entry.rowStart / totalRows).coerceIn(0f, 1f),
                                targetGridIndex = entry.headerGridIndex,
                            ),
                        )
                    }
                }
            } else {
                var lastYearMonth = -1
                for (entry in entries) {
                    val ym = entry.year * 100 + entry.month
                    if (entry.year >= 1970 && entry.month in 1..12 && ym != lastYearMonth) {
                        lastYearMonth = ym
                        tags.add(
                            TimelineMilestoneTag(
                                label = "${entry.month}月",
                                year = entry.year,
                                month = entry.month,
                                fraction = (entry.rowStart / totalRows).coerceIn(0f, 1f),
                                targetGridIndex = entry.headerGridIndex,
                            ),
                        )
                    }
                }
            }
            return tags
        }

        fun formatBubbleDate(dayBucket: Int): String {
            if (dayBucket <= 0) return "未知日期"
            val year = dayBucket / 10000
            val month = (dayBucket % 10000) / 100
            val day = dayBucket % 100
            if (year < 1970 || month !in 1..12 || day !in 1..31) return dayBucket.toString()
            return "${year}年${month}月${day}日"
        }
    }
}

/**
 * HyperOS 4 Gallery-authentic right-edge timeline fast scrubber overlay:
 * - White rounded vertical pill thumb with dynamic `▲▼` / `▼` / `▲` direction chevrons.
 * - Auto-shows on scroll (plus brief initial discovery peek) and gently fades out when idle.
 * - Touching the thumb pill does NOT steal taps from the rightmost photo column outside the thumb.
 * - Dragging reveals a frosted-glass floating **Time + Location/Album + Position** capsule tracking
 *   the thumb vertically, alongside a subtle right-edge Year/Month proportion ruler with haptics.
 */
@Composable
fun TimelineFastScroller(
    gridState: LazyGridState,
    groups: List<TimelineDateGroup>,
    columnCount: Int,
    leadingHeaderCount: Int,
    locationsByDayFlow: StateFlow<Map<Int, String>>,
    onScrubDayChanged: (dayBucket: Int, items: List<com.midrive.gallery.domain.UnifiedMediaItem>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val semantics = LocalGallerySemantics.current
    val locationsByDay by locationsByDayFlow.collectAsStateWithLifecycle()

    val scrubScrollChannel = remember { Channel<Int>(Channel.CONFLATED) }
    LaunchedEffect(gridState) {
        for (targetIndex in scrubScrollChannel) {
            gridState.scrollToItem(targetIndex)
        }
    }

    val scrubIndex = remember(groups, columnCount, leadingHeaderCount) {
        TimelineScrubIndex.build(
            groups = groups,
            columnCount = columnCount,
            leadingHeaderCount = leadingHeaderCount,
        )
    }
    val itemsByDay = remember(groups) {
        groups.associate { it.dayBucket to it.items }
    }

    val isScrollable by remember(scrubIndex) {
        derivedStateOf {
            !scrubIndex.isEmpty &&
                scrubIndex.totalRows >= 4.5f &&
                (gridState.canScrollForward || gridState.canScrollBackward)
        }
    }
    val isGridScrolling by remember {
        derivedStateOf { gridState.isScrollInProgress }
    }
    val syncedFraction by remember(scrubIndex) {
        derivedStateOf {
            scrubIndex.fractionForGridPosition(
                firstVisibleItemIndex = gridState.firstVisibleItemIndex,
                canScrollBackward = gridState.canScrollBackward,
                canScrollForward = gridState.canScrollForward,
            )
        }
    }

    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var isThumbVisible by remember { mutableStateOf(false) }
    var hasDoneIntroPeek by remember { mutableStateOf(false) }
    var trackHeightPx by remember { mutableFloatStateOf(0f) }
    var lastHapticYearMonth by remember { mutableIntStateOf(-1) }
    var lastHapticTimeMs by remember { mutableLongStateOf(0L) }

    val displayFraction = if (isDragging) dragFraction else syncedFraction
    val currentTarget = remember(scrubIndex, displayFraction) {
        scrubIndex.resolveAtFraction(displayFraction)
    }

    // Request lazy GPS reverse-geocoding for the day currently under the scrubber thumb.
    LaunchedEffect(isDragging, currentTarget?.entry?.dayBucket) {
        val dayBucket = currentTarget?.entry?.dayBucket ?: return@LaunchedEffect
        if (isDragging) {
            delay(65L)
            val dayItems = itemsByDay[dayBucket]
            if (!dayItems.isNullOrEmpty()) {
                onScrubDayChanged(dayBucket, dayItems)
            }
        }
    }

    // Brief discovery peek on first load when library is scrollable so user immediately spots the scrubber.
    LaunchedEffect(isScrollable, scrubIndex.totalItems) {
        if (isScrollable && !hasDoneIntroPeek && scrubIndex.totalItems >= 20) {
            hasDoneIntroPeek = true
            isThumbVisible = true
            delay(2_200L)
            if (!isDragging && !isGridScrolling) {
                isThumbVisible = false
            }
        }
    }

    // Auto-show on scroll/drag and auto-hide cleanly after 1.8s idle.
    LaunchedEffect(isGridScrolling, isDragging, isScrollable) {
        if (!isScrollable) {
            isThumbVisible = false
            return@LaunchedEffect
        }
        if (isGridScrolling || isDragging) {
            isThumbVisible = true
        } else if (isThumbVisible) {
            delay(1_800L)
            isThumbVisible = false
        }
    }

    if (!isScrollable) return

    val thumbHeightDp by animateDpAsState(
        targetValue = if (isDragging) 54.dp else 46.dp,
        animationSpec = tween(durationMillis = 150),
        label = "scrubber_thumb_h",
    )
    val thumbWidthDp by animateDpAsState(
        targetValue = if (isDragging) 28.dp else 24.dp,
        animationSpec = tween(durationMillis = 150),
        label = "scrubber_thumb_w",
    )
    val thumbAlpha by animateFloatAsState(
        targetValue = if (isThumbVisible || isDragging) 1f else 0f,
        animationSpec = tween(durationMillis = if (isThumbVisible || isDragging) 140 else 280),
        label = "scrubber_alpha",
    )
    val thumbSlideOffsetDp by animateDpAsState(
        targetValue = if (isThumbVisible || isDragging) 0.dp else 22.dp,
        animationSpec = tween(durationMillis = if (isThumbVisible || isDragging) 160 else 280),
        label = "scrubber_slide",
    )

    val thumbHeightPx = with(density) { thumbHeightDp.toPx() }
    val usableTrackPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
    val thumbTopPx = (displayFraction * usableTrackPx).coerceIn(0f, usableTrackPx)
    val thumbCenterYPx = thumbTopPx + thumbHeightPx / 2f

    val latestIndex by rememberUpdatedState(scrubIndex)
    val latestThumbTopPx by rememberUpdatedState(thumbTopPx)
    val latestThumbHeightPx by rememberUpdatedState(thumbHeightPx)
    val latestUsableTrackPx by rememberUpdatedState(usableTrackPx)
    val latestVisible by rememberUpdatedState(isThumbVisible || isDragging)

    fun applyScrubAtY(pointerY: Float) {
        val halfThumb = latestThumbHeightPx / 2f
        val fraction = ((pointerY - halfThumb) / latestUsableTrackPx).coerceIn(0f, 1f)
        dragFraction = fraction
        val target = latestIndex.resolveAtFraction(fraction) ?: return
        val ym = target.entry.year * 100 + target.entry.month
        val nowMs = System.currentTimeMillis()
        if (ym != lastHapticYearMonth && lastHapticYearMonth != -1 && nowMs - lastHapticTimeMs >= 45L) {
            lastHapticTimeMs = nowMs
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        lastHapticYearMonth = ym
        scrubScrollChannel.trySend(target.gridIndex)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(top = 12.dp, bottom = 96.dp)
            .onSizeChanged { size ->
                trackHeightPx = size.height.toFloat()
            },
    ) {
        // 1. Subtle Year / Month proportion ruler along the right edge while dragging
        AnimatedVisibility(
            visible = isDragging && trackHeightPx > 0f,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(220)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .fillMaxHeight(),
        ) {
            val minTagSpacingPx = with(density) { 32.dp.toPx() }
            val bubbleClearancePx = with(density) { 44.dp.toPx() }
            val visibleTags = remember(scrubIndex, trackHeightPx, minTagSpacingPx) {
                scrubIndex.filterVisibleMilestones(usableTrackPx, minTagSpacingPx)
            }
            val activeYear = currentTarget?.entry?.year ?: -1
            val activeMonth = currentTarget?.entry?.month ?: -1

            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(92.dp),
            ) {
                // Sleek translucent vertical guide hairline centered behind the thumb
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 19.dp)
                        .width(2.dp)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)),
                )

                for (tag in visibleTags) {
                    val tagCenterY = tag.fraction * usableTrackPx + thumbHeightPx / 2f
                    // Hide tags directly behind the active floating capsule so they never visually collide
                    if (abs(tagCenterY - thumbCenterYPx) < bubbleClearancePx) continue
                    val isActiveMilestone = if (tag.label.endsWith("月")) {
                        tag.year == activeYear && tag.month == activeMonth
                    } else {
                        tag.year == activeYear
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isActiveMilestone) {
                            HyperOsBlue.copy(alpha = 0.92f)
                        } else {
                            semantics.glassSurface
                        },
                        border = BorderStroke(
                            0.5.dp,
                            if (isActiveMilestone) HyperOsBlue else semantics.glassBorder,
                        ),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(end = 40.dp)
                            .offset {
                                IntOffset(
                                    x = 0,
                                    y = (tagCenterY - with(density) { 11.dp.toPx() })
                                        .roundToInt()
                                        .coerceIn(0, (trackHeightPx - with(density) { 24.dp.toPx() }).roundToInt().coerceAtLeast(0)),
                                )
                            },
                    ) {
                        Text(
                            text = tag.label,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isActiveMilestone) Color.White else semantics.glassOnSurfaceMuted,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }

        // 2. HyperOS Frosted-Glass Floating Time + Location/Album + Position Capsule (tracks thumb Y)
        val bubbleHeightPx = with(density) { 54.dp.toPx() }
        val bubbleTopPx = (thumbCenterYPx - bubbleHeightPx / 2f)
            .coerceIn(0f, (trackHeightPx - bubbleHeightPx).coerceAtLeast(0f))

        AnimatedVisibility(
            visible = isDragging && currentTarget != null,
            enter = fadeIn(tween(110)) + scaleIn(
                initialScale = 0.90f,
                transformOrigin = TransformOrigin(1f, 0.5f),
                animationSpec = tween(130),
            ),
            exit = fadeOut(tween(180)) + scaleOut(
                targetScale = 0.92f,
                transformOrigin = TransformOrigin(1f, 0.5f),
                animationSpec = tween(180),
            ),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(end = 44.dp)
                .offset { IntOffset(x = 0, y = bubbleTopPx.roundToInt()) },
        ) {
            currentTarget?.let { target ->
                val dayLocation = locationsByDay[target.entry.dayBucket]?.takeIf { it.isNotBlank() }
                val dateTitle = remember(target.entry.dayBucket) {
                    TimelineScrubIndex.formatBubbleDate(target.entry.dayBucket)
                }
                val positionBadge = "${target.approxItemNumber}/${target.totalItems}"

                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = semantics.glassSurface,
                    border = BorderStroke(0.75.dp, semantics.glassBorder),
                    shadowElevation = 10.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 15.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = dateTitle,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = semantics.glassOnSurface,
                                maxLines = 1,
                            )
                            Surface(
                                shape = CircleShape,
                                color = HyperOsBlue.copy(alpha = 0.13f),
                            ) {
                                Text(
                                    text = "${target.progressPercent}%",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = HyperOsBlue,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = if (dayLocation != null) {
                                    Icons.Rounded.LocationOn
                                } else {
                                    Icons.Rounded.Folder
                                },
                                contentDescription = null,
                                tint = if (dayLocation != null) HyperOsBlue else semantics.glassOnSurfaceMuted,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = if (dayLocation != null) {
                                    "$dayLocation · $positionBadge"
                                } else {
                                    "${target.entry.primaryBucketName} · $positionBadge"
                                },
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = semantics.glassOnSurfaceMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        // 3. Right-Edge Touch Gesture Strip + HyperOS White Capsule Thumb (▲▼)
        // Only intercepts touches inside the thumb's vertical hit box when visible (never steals
        // taps from rightmost column photos outside the thumb!).
        val hitSlopPx = with(density) { 26.dp.toPx() }
        val isDark = MaterialTheme.colorScheme.background.red < 0.2f
        val thumbSurfaceColor = if (isDark) Color(0xF2262B36) else Color(0xFAFFFFFF)
        val thumbBorderColor = if (isDark) Color.White.copy(alpha = 0.18f) else Color.Black.copy(alpha = 0.08f)
        val arrowColor = if (isDragging) {
            HyperOsBlue
        } else if (isDark) {
            Color(0xFFF3F4F6)
        } else {
            Color(0xFF1F242D)
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .fillMaxHeight()
                .width(42.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!latestVisible) return@awaitEachGesture

                        val downY = down.position.y
                        val inThumbHitBox = downY >= (latestThumbTopPx - hitSlopPx) &&
                            downY <= (latestThumbTopPx + latestThumbHeightPx + hitSlopPx)
                        if (!inThumbHitBox) return@awaitEachGesture

                        down.consume()
                        isDragging = true
                        lastHapticYearMonth = -1
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        applyScrubAtY(downY)

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                change.consume()
                                applyScrubAtY(change.position.y)
                            }
                        } finally {
                            isDragging = false
                        }
                    }
                },
        ) {
            // The sleek HyperOS pill thumb
            if (thumbAlpha > 0.01f) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = thumbSurfaceColor,
                    border = BorderStroke(0.6.dp, thumbBorderColor),
                    shadowElevation = if (isDragging) 10.dp else 6.dp,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 6.dp)
                        .offset {
                            IntOffset(
                                x = with(density) { thumbSlideOffsetDp.toPx() }.roundToInt(),
                                y = thumbTopPx.roundToInt(),
                            )
                        }
                        .width(thumbWidthDp)
                        .height(thumbHeightDp)
                        .alpha(thumbAlpha),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        HyperOsScrubberChevrons(
                            showTopArrow = displayFraction > 0.015f,
                            showBottomArrow = displayFraction < 0.985f,
                            tint = arrowColor,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Draws HyperOS Gallery's crisp solid micro-triangles (`▲` / `▼`) matching
 * `fast_scroller_top_arrow`, `fast_scroller_arrow`, and `fast_scroller_bottom_arrow`.
 */
@Composable
private fun HyperOsScrubberChevrons(
    showTopArrow: Boolean,
    showBottomArrow: Boolean,
    tint: Color,
) {
    Canvas(
        modifier = Modifier
            .width(10.dp)
            .height(18.dp),
    ) {
        val cx = size.width / 2f
        val triW = size.width * 0.62f
        val triH = size.height * 0.24f
        val gap = size.height * 0.18f
        val centerY = size.height / 2f

        if (showTopArrow && showBottomArrow) {
            val topBaseY = centerY - gap / 2f
            val topPath = Path().apply {
                moveTo(cx, topBaseY - triH)
                lineTo(cx + triW / 2f, topBaseY)
                lineTo(cx - triW / 2f, topBaseY)
                close()
            }
            drawPath(topPath, color = tint)

            val bottomBaseY = centerY + gap / 2f
            val bottomPath = Path().apply {
                moveTo(cx, bottomBaseY + triH)
                lineTo(cx + triW / 2f, bottomBaseY)
                lineTo(cx - triW / 2f, bottomBaseY)
                close()
            }
            drawPath(bottomPath, color = tint)
        } else if (showBottomArrow) {
            val topY = centerY - triH / 2f
            val bottomPath = Path().apply {
                moveTo(cx, topY + triH)
                lineTo(cx + triW / 2f, topY)
                lineTo(cx - triW / 2f, topY)
                close()
            }
            drawPath(bottomPath, color = tint)
        } else if (showTopArrow) {
            val baseY = centerY + triH / 2f
            val topPath = Path().apply {
                moveTo(cx, baseY - triH)
                lineTo(cx + triW / 2f, baseY)
                lineTo(cx - triW / 2f, baseY)
                close()
            }
            drawPath(topPath, color = tint)
        }
    }
}
