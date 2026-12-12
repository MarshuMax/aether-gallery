package com.midrive.gallery.ui.util

import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.domain.CloudThumbModel
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.SyncStatus
import com.midrive.gallery.domain.UnifiedMediaItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

fun formatBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    if (safe < 1024L) return "$safe B"
    val kb = safe / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    if (gb < 1024.0) return String.format(Locale.US, "%.2f GB", gb)
    val tb = gb / 1024.0
    return String.format(Locale.US, "%.2f TB", tb)
}

fun formatDuration(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

@Volatile
private var cachedDayEpoch: Long = Long.MIN_VALUE

@Volatile
private var cachedTodayBucket: Int = 0

@Volatile
private var cachedYesterdayBucket: Int = 0

private fun currentTodayAndYesterdayBuckets(): Pair<Int, Int> {
    val epochMinute = System.currentTimeMillis() / 60_000L
    if (epochMinute == cachedDayEpoch && cachedTodayBucket != 0) {
        return cachedTodayBucket to cachedYesterdayBucket
    }
    val today = java.time.LocalDate.now()
    val yesterday = today.minusDays(1)
    val todayB = today.year * 10000 + today.monthValue * 100 + today.dayOfMonth
    val yesterdayB = yesterday.year * 10000 + yesterday.monthValue * 100 + yesterday.dayOfMonth
    cachedTodayBucket = todayB
    cachedYesterdayBucket = yesterdayB
    cachedDayEpoch = epochMinute
    return todayB to yesterdayB
}

fun formatCompactCount(count: Int): String {
    val safe = count.coerceAtLeast(0)
    return when {
        safe < 10_000 -> safe.toString()
        safe < 100_000 -> String.format(Locale.US, "%.1f万", safe / 10_000.0)
        else -> "${safe / 10_000}万"
    }
}

fun formatDayBucket(dayBucket: Int): String {
    if (dayBucket <= 0) return "未知日期"
    val year = dayBucket / 10000
    val month = (dayBucket % 10000) / 100
    val day = dayBucket % 100
    if (year < 1970 || month !in 1..12 || day !in 1..31) {
        return dayBucket.toString()
    }

    val (todayBucket, yesterdayBucket) = currentTodayAndYesterdayBuckets()

    val paddedMonth = month.toString().padStart(2, '0')
    val paddedDay = day.toString().padStart(2, '0')
    val base = "${year}年${paddedMonth}月${paddedDay}日"

    return when (dayBucket) {
        todayBucket -> "今天 · $base"
        yesterdayBucket -> "昨天 · $base"
        else -> base
    }
}

fun formatDateTime(epochMs: Long): String {
    if (epochMs <= 0L) return "未知时间"
    val sdf = SimpleDateFormat("yyyy年MM月dd日 HH:mm", Locale.CHINA)
    return sdf.format(Date(epochMs))
}

fun formatRelativeTime(epochMs: Long): String {
    if (epochMs <= 0L) return "从未同步"
    val diffMs = abs(System.currentTimeMillis() - epochMs)
    return when {
        diffMs < 60_000L -> "刚刚"
        diffMs < 3_600_000L -> "${diffMs / 60_000L} 分钟前"
        diffMs < 86_400_000L -> "${diffMs / 3_600_000L} 小时前"
        else -> formatDateTime(epochMs)
    }
}

fun maskUserId(userId: String?): String {
    if (userId.isNullOrBlank()) return "未登录"
    return if (userId.length <= 6) {
        userId
    } else {
        "${userId.take(3)}***${userId.takeLast(3)}"
    }
}

fun DisplayState.toChineseLabel(): String = when (this) {
    DisplayState.BOTH -> "云端+本地"
    DisplayState.LOCAL_ONLY -> "仅本地"
    DisplayState.CLOUD_ONLY -> "仅云端"
}

fun SyncStatus.toChineseLabel(): String = when (this) {
    SyncStatus.IDLE -> "正常"
    SyncStatus.HASHING -> "计算校验中"
    SyncStatus.QUEUED_UPLOAD -> "等待上传"
    SyncStatus.UPLOADING -> "上传中"
    SyncStatus.QUEUED_DOWNLOAD -> "等待下载"
    SyncStatus.DOWNLOADING -> "下载中"
    SyncStatus.DELETING_LOCAL -> "删除本地中"
    SyncStatus.DELETING_CLOUD -> "删除云端中"
    SyncStatus.DELETING_BOTH -> "双向删除中"
    SyncStatus.CONFLICT -> "同步冲突"
    SyncStatus.FAILED -> "操作失败"
}

fun CloudEngineMode.toShortEngineLabel(): String = when (this) {
    CloudEngineMode.XIAOMI_GALLERY -> "云相册引擎"
    CloudEngineMode.XIAOMI_DRIVE -> "云盘引擎"
}

fun CloudEngineMode.toEngineDisplayName(): String = when (this) {
    CloudEngineMode.XIAOMI_GALLERY -> "小米云相册模式"
    CloudEngineMode.XIAOMI_DRIVE -> "小米云盘模式"
}

fun CloudEngineMode.toCloudServiceName(): String = when (this) {
    CloudEngineMode.XIAOMI_GALLERY -> "小米云相册"
    CloudEngineMode.XIAOMI_DRIVE -> "小米云盘"
}

fun UnifiedMediaItem.toCloudThumbModel(preferFullResolution: Boolean = false): CloudThumbModel =
    CloudThumbModel(
        unifiedId = unifiedId,
        localContentUri = localContentUri,
        cloudThumbFileId = cloudThumbFileId,
        cloudThumbUrl = cloudThumbUrl,
        cloudFileId = primaryCloudId,
        sha1 = sha1,
        isVideo = mediaKind == MediaKind.VIDEO,
        preferFullResolution = preferFullResolution,
    )
