package com.midrive.gallery.data.local.mediastore

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Resolves accurate photo/video capture timestamps and `yyyyMMdd` day buckets.
 */
object DateTakenParser {

    // 1995-01-01T00:00:00Z
    private const val MIN_VALID_EPOCH_MS = 788_918_400_000L
    // 2099-01-01T00:00:00Z
    private const val MAX_VALID_EPOCH_MS = 4_070_908_800_000L
    private const val MIN_VALID_EPOCH_SEC = 788_918_400L
    private const val MAX_VALID_EPOCH_SEC = 4_070_908_800L

    private val PREFIXED_DATETIME_REGEX = Regex(
        """(?:IMG|VID|MVIMG|PANO|BURST|PXL|DSC|DJI|SVID|MP4)[_-]?(\d{4})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})""",
        RegexOption.IGNORE_CASE,
    )

    private val SCREENSHOT_DASH_REGEX = Regex(
        """Screenshot[_-](\d{4})-(\d{2})-(\d{2})-(\d{2})-(\d{2})-(\d{2})""",
        RegexOption.IGNORE_CASE,
    )

    private val EPOCH_MS_FILENAME_REGEX = Regex(
        """(?:mmexport|wx_camera_|IMG_|VID_)(\d{13})""",
        RegexOption.IGNORE_CASE,
    )

    private val GENERIC_DATETIME_REGEX = Regex(
        """(20\d{2})[-_]?(\d{2})[-_]?(\d{2})[-_](\d{2})[-_:]?(\d{2})[-_:]?(\d{2})""",
    )

    fun resolveDateTakenMs(
        rawDateTakenMs: Long?,
        displayName: String,
        dateModifiedSec: Long,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val normalizedRaw = normalizeEpochMs(rawDateTakenMs, nowMs)
        if (normalizedRaw != null) {
            return normalizedRaw
        }
        val fromName = parseFromFileName(displayName, zoneId, nowMs)
        if (fromName != null) {
            return fromName
        }
        if (dateModifiedSec > 0L) {
            val modifiedMs = normalizeEpochMs(dateModifiedSec * 1000L, nowMs)
            if (modifiedMs != null) return modifiedMs
        }
        return nowMs
    }

    fun parseFromFileName(
        displayName: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
        nowMs: Long = System.currentTimeMillis(),
    ): Long? {
        if (displayName.isBlank()) return null

        EPOCH_MS_FILENAME_REGEX.find(displayName)?.let { match ->
            val epochMs = match.groupValues[1].toLongOrNull()
            normalizeEpochMs(epochMs, nowMs)?.let { return it }
        }

        val dateMatch = PREFIXED_DATETIME_REGEX.find(displayName)
            ?: SCREENSHOT_DASH_REGEX.find(displayName)
            ?: GENERIC_DATETIME_REGEX.find(displayName)

        if (dateMatch != null) {
            val year = dateMatch.groupValues[1].toIntOrNull() ?: return null
            val month = dateMatch.groupValues[2].toIntOrNull() ?: return null
            val day = dateMatch.groupValues[3].toIntOrNull() ?: return null
            val hour = dateMatch.groupValues[4].toIntOrNull() ?: return null
            val minute = dateMatch.groupValues[5].toIntOrNull() ?: return null
            val second = dateMatch.groupValues[6].toIntOrNull() ?: return null

            if (year !in 1995..2099 || month !in 1..12 || day !in 1..31) return null
            if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null

            val parsedMs = runCatching {
                LocalDateTime.of(year, month, day, hour, minute, second)
                    .atZone(zoneId)
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull()
            return normalizeEpochMs(parsedMs, nowMs)
        }

        return null
    }

    fun computeDayBucket(
        epochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Int {
        val safeEpoch = if (epochMs > 0L) epochMs else System.currentTimeMillis()
        val date = Instant.ofEpochMilli(safeEpoch).atZone(zoneId).toLocalDate()
        return date.year * 10_000 + date.monthValue * 100 + date.dayOfMonth
    }

    private fun normalizeEpochMs(candidate: Long?, nowMs: Long): Long? {
        if (candidate == null || candidate <= 0L) return null
        val maxReasonable = minOf(MAX_VALID_EPOCH_MS, nowMs + 365L * 86_400_000L)
        val ms = when {
            candidate in MIN_VALID_EPOCH_MS..maxReasonable -> candidate
            candidate in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC -> candidate * 1000L
            else -> return null
        }
        return ms.takeIf { it in MIN_VALID_EPOCH_MS..maxReasonable }
    }
}
