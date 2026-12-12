package com.midrive.gallery.data.local.mediastore

import android.content.ContentResolver
import android.net.Uri

data class MotionPhotoMetadata(
    val isMotionPhoto: Boolean,
    val microVideoOffset: Long?,
)

/**
 * Lightweight XMP header parser for Xiaomi MVIMG / Google Pixel Motion Photos.
 * Reads at most the first 128 KiB of JPEG/HEIC images to avoid full-file scans.
 */
object MotionPhotoParser {

    private const val MAX_HEADER_BYTES = 128 * 1024
    private const val MIN_MOTION_PHOTO_BYTES = 64L * 1024L

    private val MICRO_VIDEO_OFFSET_ATTR_REGEX =
        Regex("""MicroVideoOffset\s*=\s*"(\d+)"""")
    private val MICRO_VIDEO_OFFSET_TAG_REGEX =
        Regex("""<[^>]*MicroVideoOffset[^>]*>(\d+)</[^>]*MicroVideoOffset>""")
    private val MOTION_PHOTO_FLAG_REGEX =
        Regex("""(?:GCamera:)?(?:MotionPhoto|MicroVideo)\s*=\s*"1"""")
    private val ITEM_VIDEO_THEN_LENGTH_REGEX =
        Regex("""Mime\s*=\s*"video/mp4"[^>]{0,240}?Length\s*=\s*"(\d+)"""")
    private val ITEM_LENGTH_THEN_VIDEO_REGEX =
        Regex("""Length\s*=\s*"(\d+)"[^>]{0,240}?Mime\s*=\s*"video/mp4"""")

    fun parse(
        contentResolver: ContentResolver,
        uri: Uri,
        totalFileSize: Long,
        mimeType: String,
    ): MotionPhotoMetadata {
        if (totalFileSize < MIN_MOTION_PHOTO_BYTES) {
            return NOT_MOTION_PHOTO
        }
        val lowerMime = mimeType.lowercase()
        val isSupportedImage = lowerMime.contains("jpeg") ||
            lowerMime.contains("jpg") ||
            lowerMime.contains("heic") ||
            lowerMime.contains("heif")
        if (!isSupportedImage) {
            return NOT_MOTION_PHOTO
        }

        return runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                val toRead = minOf(totalFileSize, MAX_HEADER_BYTES.toLong()).toInt()
                val buffer = ByteArray(toRead)
                var totalRead = 0
                while (totalRead < toRead) {
                    val read = stream.read(buffer, totalRead, toRead - totalRead)
                    if (read <= 0) break
                    totalRead += read
                }
                val slice = if (totalRead == buffer.size) buffer else buffer.copyOf(totalRead)
                parseXmpBytes(slice, totalFileSize)
            } ?: NOT_MOTION_PHOTO
        }.getOrDefault(NOT_MOTION_PHOTO)
    }

    /** Pure byte-array XMP parser for fast scanning and JVM unit testing. */
    fun parseXmpBytes(headerBytes: ByteArray, totalFileSize: Long): MotionPhotoMetadata {
        if (headerBytes.isEmpty()) return NOT_MOTION_PHOTO
        val text = String(headerBytes, Charsets.ISO_8859_1)

        // Motion Photo v1 / Xiaomi MVIMG: GCamera:MicroVideoOffset
        val v1Offset = MICRO_VIDEO_OFFSET_ATTR_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: MICRO_VIDEO_OFFSET_TAG_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (v1Offset != null && isValidOffset(v1Offset, totalFileSize)) {
            return MotionPhotoMetadata(isMotionPhoto = true, microVideoOffset = v1Offset)
        }

        // Motion Photo v2: GCamera:MotionPhoto="1" + Container:Item video/mp4 Length
        if (MOTION_PHOTO_FLAG_REGEX.containsMatchIn(text)) {
            val v2Length = ITEM_VIDEO_THEN_LENGTH_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: ITEM_LENGTH_THEN_VIDEO_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()
            val validOffset = v2Length?.takeIf { isValidOffset(it, totalFileSize) }
            return MotionPhotoMetadata(isMotionPhoto = true, microVideoOffset = validOffset)
        }

        return NOT_MOTION_PHOTO
    }

    private fun isValidOffset(offset: Long, totalFileSize: Long): Boolean {
        if (offset <= 0L) return false
        return totalFileSize <= 0L || offset < totalFileSize
    }

    val NOT_MOTION_PHOTO = MotionPhotoMetadata(isMotionPhoto = false, microVideoOffset = null)
}
