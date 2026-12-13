package com.midrive.gallery.data.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.midrive.gallery.data.local.db.LocalMediaEntity
import com.midrive.gallery.domain.MediaKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Base64
import java.util.UUID

/**
 * Release requires explicit consent in SafeDeleteCoordinator. Stock Gallery's handling
 * of a missing local file depends on the device and its sync settings. When native
 * release is unavailable, JPEG slimming is allowed only with atomic replacement.
 */
object LocalSlimmer {

    private const val MAX_SLIM_EDGE_PX = 960
    private const val SLIM_JPEG_QUALITY = 72
    private const val MIN_SLIM_SOURCE_BYTES = 64L * 1024L
    const val MAX_DETECT_SLIM_FILE_BYTES = 4L * 1024L * 1024L
    private const val MIN_FREE_SPACE_HEADROOM_BYTES = 4L * 1024L * 1024L
    private const val COPY_BUFFER_BYTES = 64 * 1024
    internal const val GC_TMP_PREFIX = ".midrive_gc_"
    internal const val GC_TMP_SUFFIX = ".tmp"

    private val SHA1_HEX_REGEX = Regex("^[0-9a-f]{40}$")
    private val COMPACT_DATE_TIME_REGEX = Regex(
        "(?:^|[^0-9])20\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])[_-]?(?:[01]\\d|2[0-3])[0-5]\\d[0-5]\\d(?:[^0-9]|$)",
    )
    private val DASHED_DATE_TIME_REGEX = Regex(
        "(?:^|[^0-9])20\\d{2}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\\d|3[01])[-_ ](?:[01]\\d|2[0-3])-[0-5]\\d-[0-5]\\d(?:[^0-9]|$)",
    )
    private val EPOCH_MS_13_REGEX = Regex("(?:^|[^0-9])1[5-9]\\d{11}(?:[^0-9]|$)")
    private val jsonParser = Json { ignoreUnknownKeys = true }

    private val COPIED_EXIF_TAGS = arrayOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
    )

    sealed class SlimOutcome {
        data class Success(
            val newSizeBytes: Long,
            val savedBytes: Long,
            val preservedMtimeSec: Long,
        ) : SlimOutcome()

        data class Skipped(val reason: String) : SlimOutcome()
        data class Failed(val reason: String) : SlimOutcome()
    }

    sealed class NativeReleaseOutcome {
        data class Success(
            val freedBytes: Long,
            val releasedDiskPath: String = "",
        ) : NativeReleaseOutcome()

        data class Unavailable(val reason: String) : NativeReleaseOutcome()
        data class Failed(val reason: String) : NativeReleaseOutcome()
    }

    const val MAX_DETECT_SLIM_VIDEO_BYTES = 256L * 1024L * 1024L

    /**
     * Returns true when [displayName] embeds a second-precision date-time or 13-digit epoch-ms
     * timestamp (e.g. `MVIMG_20261206_173055_1796551381629edit.jpg`, `IMG_20261206_173055.jpg`,
     * `Screenshot_2026-12-11-21-36-53-553_com.midrive.gallery.jpg`, `mmexport1765459200123.jpg`).
     *
     * Generic names (`1.jpg`, `photo.jpg`, `IMG_0001.jpg`, `IMG_20261206.jpg`) return `false`
     * so they are never paired without timestamp agreement in the same album.
     */
    fun hasHighEntropyTimestampedName(displayName: String): Boolean {
        val stem = displayName.trim().substringBeforeLast('.', displayName.trim())
        if (stem.length < 13) return false
        return COMPACT_DATE_TIME_REGEX.containsMatchIn(stem) ||
            DASHED_DATE_TIME_REGEX.containsMatchIn(stem) ||
            EPOCH_MS_13_REGEX.containsMatchIn(stem)
    }

    fun isJpegPhoto(displayName: String, mimeType: String, mediaKind: String): Boolean {
        if (mediaKind != MediaKind.PHOTO.name) return false
        val mime = mimeType.lowercase()
        val name = displayName.lowercase()
        return mime == "image/jpeg" ||
            mime == "image/jpg" ||
            name.endsWith(".jpg") ||
            name.endsWith(".jpeg")
    }

    fun isExifReadableImage(displayName: String, mimeType: String, mediaKind: String): Boolean {
        if (mediaKind != MediaKind.PHOTO.name) return false
        if (isJpegPhoto(displayName, mimeType, mediaKind)) return true
        val mime = mimeType.lowercase()
        val name = displayName.lowercase()
        return mime == "image/png" ||
            mime == "image/webp" ||
            mime == "image/heic" ||
            mime == "image/heif" ||
            mime == "image/avif" ||
            name.endsWith(".jpe") ||
            name.endsWith(".jfif") ||
            name.endsWith(".png") ||
            name.endsWith(".webp") ||
            name.endsWith(".heic") ||
            name.endsWith(".heif") ||
            name.endsWith(".avif")
    }

    fun isSlimDetectableVideo(displayName: String, mimeType: String, mediaKind: String): Boolean {
        if (mediaKind != MediaKind.VIDEO.name) return false
        val mime = mimeType.lowercase()
        val name = displayName.lowercase()
        return mime == "video/mp4" ||
            mime == "video/quicktime" ||
            mime == "video/3gpp" ||
            mime == "video/x-m4v" ||
            name.endsWith(".mp4") ||
            name.endsWith(".m4v") ||
            name.endsWith(".mov") ||
            name.endsWith(".3gp")
    }

    /**
     * Formats EXIF `UserComment` matching `com.miui.gallery`'s `UserCommentData::write_to`.
     */
    fun formatXiaomiUserComment(originalSha1: String, extension: String = "jpg"): String {
        val cleanSha1 = originalSha1.trim().lowercase()
        val cleanExt = extension.trim().lowercase().ifBlank { "jpg" }
        return """{"ext":"$cleanExt","sha1":"$cleanSha1"}"""
    }

    /**
     * Parses Xiaomi Gallery's `UserCommentData` JSON (raw UTF-8 or Base64-encoded JSON whose keys
     * are strictly within `{"sha1", "ext"}`) from an EXIF `UserComment` attribute and returns the
     * validated 40-char lowercase SHA-1. Accepts both `{"sha1":"..."}` and `{"ext":"...","sha1":"..."}`
     * matching Rust native detection, while rejecting bare 40-hex strings, unrelated JSON keys, and
     * invalid `"ext"` values.
     */
    fun parseXiaomiSlimSha1(userComment: String?): String? =
        parseXiaomiSlimSha1Internal(userComment, requireExt = false)

    /**
     * Strict variant used exclusively before destructive in-place original restoration on photos:
     * requires BOTH a valid non-empty `"ext"` AND a valid 40-char lowercase `"sha1"`.
     */
    fun parseXiaomiSlimSha1Strict(userComment: String?): String? =
        parseXiaomiSlimSha1Internal(userComment, requireExt = true)

    private fun parseXiaomiSlimSha1Internal(userComment: String?, requireExt: Boolean): String? {
        if (userComment.isNullOrBlank()) return null
        val cleaned = userComment
            .replace("\u0000", "")
            .trim()
            .removePrefix("ASCII")
            .removePrefix("UNICODE")
            .trim()
        if (cleaned.isEmpty()) return null

        val directJson = extractJsonSubstring(cleaned)
        if (directJson != null) {
            parseSha1FromJson(directJson, requireExt)?.let { return it }
        }

        // Xiaomi UserCommentData also supports Base64-encoded JSON payloads.
        val decoded = runCatching {
            String(Base64.getMimeDecoder().decode(cleaned), Charsets.UTF_8)
        }.getOrNull()
        val decodedJson = decoded?.let { extractJsonSubstring(it) }
        if (decodedJson != null) {
            parseSha1FromJson(decodedJson, requireExt)?.let { return it }
        }
        return null
    }

    /**
     * Strictly verifies via AndroidX [ExifInterface] that a photo carries Xiaomi's full
     * `UserCommentData` JSON with BOTH a valid non-empty `"ext"` and `"sha1" == expectedSha1`.
     * Used to gate in-place overwrite during "下载原图" so a local photo carrying only `{"sha1":"..."}`
     * is never destructively overwritten in-place.
     */
    fun hasStrictExtSlimSha1(context: Context, uri: Uri, expectedSha1: String): Boolean {
        val target = expectedSha1.trim().lowercase()
        if (!SHA1_HEX_REGEX.matches(target)) return false
        return try {
            val userComment = if (uri.scheme == "file") {
                val path = uri.path ?: return false
                ExifInterface(path).getAttribute(ExifInterface.TAG_USER_COMMENT)
            } else {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    ExifInterface(stream).getAttribute(ExifInterface.TAG_USER_COMMENT)
                }
            }
            parseXiaomiSlimSha1Strict(userComment) == target
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Lightweight check used by `MediaStoreScanner` ONLY on new/changed images (<= 4 MiB, JPEG/PNG/WebP/HEIC;
     * Rust `pread64` reads only the first few KB of EXIF headers in ~0.05 ms) and MP4/MOV videos
     * (<= 256 MiB, O(1) Rust `moov/udta/meta` `MiCloudSHA1` seek).
     *
     * Uses Rust tri-state detection so normal non-slim photos never suffer redundant Java `ExifInterface` I/O!
     */
    fun detectSlimSha1(context: Context, uri: Uri, isVideo: Boolean = false): String? {
        if (com.midrive.gallery.rust.AetherNative.isAvailable) {
            val state = runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    com.midrive.gallery.rust.AetherNative.detectSlimSha1FdTriState(pfd.fd)
                }
            }.getOrNull()
            when (state) {
                is com.midrive.gallery.rust.SlimDetectState.Found -> return state.originalSha1
                is com.midrive.gallery.rust.SlimDetectState.NoneParsed -> return null
                else -> Unit
            }
        }
        if (isVideo) {
            // AndroidX ExifInterface cannot parse MP4 MiCloudSHA1 boxes.
            return null
        }
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                parseXiaomiSlimSha1(exif.getAttribute(ExifInterface.TAG_USER_COMMENT))
            }
        } catch (_: Throwable) {
            null
        }
    }

    // Size and mtime are indexing hints only. Always read the bytes before release.
    fun verifyLocalDiskFileUnchanged(
        diskFile: File,
        localEntity: LocalMediaEntity,
        expectedCloudSha1: String? = null,
        expectedCloudSizeBytes: Long = 0L,
    ): String? {
        val currentDiskSize = diskFile.length()
        if (currentDiskSize <= 0L) {
            return "本地文件已为空或无法读取，已中止释放"
        }
        val expectedSha1 = expectedCloudSha1?.trim()?.lowercase()?.takeIf { it.length == 40 }
        val localRowSha1 = localEntity.sha1?.trim()?.lowercase()?.takeIf { it.length == 40 }
        if (expectedSha1 != null && localRowSha1 != null && expectedSha1 != localRowSha1) {
            return "本地文件指纹与云端原件不一致，已中止释放以防误删"
        }
        if (expectedCloudSizeBytes > 0L && currentDiskSize != expectedCloudSizeBytes) {
            return "本地文件大小($currentDiskSize)与云端原件($expectedCloudSizeBytes)不一致，已中止释放"
        }
        val targetSha1 = expectedSha1 ?: localRowSha1
        if (targetSha1 == null || !SHA1_HEX_REGEX.matches(targetSha1) ||
            (localEntity.sizeBytes > 0L && currentDiskSize != localEntity.sizeBytes)
        ) return "本地文件大小或指纹异常，已保留原件"
        val before = diskFile.lastModified()
        if (computeDiskFileSha1(diskFile) != targetSha1 ||
            diskFile.length() != currentDiskSize || diskFile.lastModified() != before
        ) return "本地文件内容已变化或无法校验，已保留原件"
        return null
    }

    fun verifyLocalUriUnchanged(
        context: Context,
        localEntity: LocalMediaEntity,
        expectedCloudSha1: String? = null,
        expectedCloudSizeBytes: Long = 0L,
    ): String? {
        val uri = Uri.parse(localEntity.contentUri)
        val diskPath = queryMediaStorePath(context, uri)
        val diskFile = diskPath?.let { File(it) }
        if (diskFile != null && diskFile.exists() && diskFile.isFile) {
            return verifyLocalDiskFileUnchanged(
                diskFile = diskFile,
                localEntity = localEntity,
                expectedCloudSha1 = expectedCloudSha1,
                expectedCloudSizeBytes = expectedCloudSizeBytes,
            )
        }
        val targetSha1 = expectedCloudSha1?.trim()?.lowercase()?.takeIf { it.length == 40 }
            ?: localEntity.sha1?.trim()?.lowercase()?.takeIf { it.length == 40 }
            ?: return "缺少有效的本地原件指纹，已中止直接删除"
        val liveSha1 = computeUriSha1(context, uri)
        return if (liveSha1 == null || liveSha1 != targetSha1) {
            "检测到本地文件在上次扫描后发生修改（内容指纹已变化），已中止释放以保护未同步内容"
        } else {
            null
        }
    }

    fun releaseLocalForXiaomiNativeCloud(
        context: Context,
        localEntity: LocalMediaEntity,
        expectedCloudSha1: String? = null,
        expectedCloudSizeBytes: Long = 0L,
        mayCommit: () -> Boolean,
        notifyMediaScanner: Boolean = true,
    ): NativeReleaseOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !Environment.isExternalStorageManager()) {
            return NativeReleaseOutcome.Unavailable("未授予「所有文件访问权限」")
        }
        val uri = Uri.parse(localEntity.contentUri)
        val diskPath = queryMediaStorePath(context, uri)
            ?: return NativeReleaseOutcome.Unavailable("无法解析本地磁盘路径")
        val diskFile = File(diskPath)
        if (!diskFile.exists() || !diskFile.isFile) {
            return NativeReleaseOutcome.Unavailable("本地文件已不存在")
        }
        if (!diskFile.canWrite()) {
            return NativeReleaseOutcome.Unavailable("当前目录无直接写权限")
        }

        val identity = runCatching { android.system.Os.lstat(diskPath) }.getOrNull()
            ?: return NativeReleaseOutcome.Failed("无法确认文件身份，已保留原件")
        if (!android.system.OsConstants.S_ISREG(identity.st_mode)) {
            return NativeReleaseOutcome.Failed("目标不是普通文件，已跳过")
        }
        verifyLocalDiskFileUnchanged(
            diskFile = diskFile,
            localEntity = localEntity,
            expectedCloudSha1 = expectedCloudSha1,
            expectedCloudSizeBytes = expectedCloudSizeBytes,
        )?.let { driftError ->
            return NativeReleaseOutcome.Failed(driftError)
        }

        return try {
            val current = android.system.Os.lstat(diskPath)
            if (current.st_ino != identity.st_ino || current.st_dev != identity.st_dev ||
                current.st_size != identity.st_size || current.st_ctime != identity.st_ctime ||
                !mayCommit()
            ) return NativeReleaseOutcome.Failed("文件或授权状态已变化，已停止释放")
            val freed = com.midrive.gallery.rust.AetherNative.releaseHideTruncateUnlink(diskFile.absolutePath)
                ?: (if (mayCommit()) releaseFileViaHideTruncateUnlink(diskFile) else null)
                ?: return NativeReleaseOutcome.Unavailable("原子隐藏重命名未生效，将回退至原地瘦身")

            if (notifyMediaScanner) {
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(diskFile.absolutePath),
                    null,
                    null,
                )
                diskFile.parent?.let { parentPath ->
                    com.midrive.gallery.rust.AetherNative.sweepStaleGcTempsIfNeeded(parentPath, force = false)
                }
            }
            NativeReleaseOutcome.Success(
                freedBytes = freed.coerceAtLeast(localEntity.sizeBytes),
                releasedDiskPath = diskFile.absolutePath,
            )
        } catch (e: SecurityException) {
            NativeReleaseOutcome.Unavailable("系统权限受限：${e.message ?: "SecurityException"}")
        } catch (e: Exception) {
            NativeReleaseOutcome.Failed("小米原生释放失败：${e.message ?: "未知 I/O 错误"}")
        }
    }

    /**
     * Batch-notifies MediaStore once for all released disk paths and performs an O(1)-guarded
     * temp sweep only if any `unlink()` failed during the batch.
     */
    fun notifyBatchReleasedPaths(context: Context, releasedPaths: List<String>) {
        if (releasedPaths.isEmpty()) return
        MediaScannerConnection.scanFile(
            context.applicationContext,
            releasedPaths.toTypedArray(),
            null,
            null,
        )
        val uniqueParents = releasedPaths.mapNotNull { File(it).parent }.distinct()
        for (parent in uniqueParents) {
            com.midrive.gallery.rust.AetherNative.sweepStaleGcTempsIfNeeded(parent, force = false)
        }
    }

    private fun computeDiskFileSha1(file: File): String? {
        com.midrive.gallery.rust.AetherNative.sha1FilePath(file.absolutePath)?.let { return it }
        return runCatching {
            val md = java.security.MessageDigest.getInstance("SHA-1")
            val buf = ByteArray(256 * 1024)
            FileInputStream(file).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    private fun computeUriSha1(context: Context, uri: Uri): String? {
        if (com.midrive.gallery.rust.AetherNative.isAvailable) {
            val native = runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    com.midrive.gallery.rust.AetherNative.sha1Fd(pfd.fd)
                }
            }.getOrNull()
            if (native != null) return native
        }
        return runCatching {
            val md = java.security.MessageDigest.getInstance("SHA-1")
            val buf = ByteArray(256 * 1024)
            context.contentResolver.openInputStream(uri)?.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            } ?: return null
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    /**
     * Pure filesystem helper (JVM-testable):
     * 1. Atomic same-directory rename to `.midrive_gc_<uuid>.tmp` (dot-hidden + non-media extension).
     * 2. Truncate to 0 bytes so 100% of storage blocks are freed immediately before unlink.
     * 3. Direct POSIX unlink via [File.delete].
     * 4. If BOTH truncate AND unlink fail, rolls back `renameTo(diskFile)` and returns `null` so
     *    a multi-GB hidden `.tmp` file is NEVER silently stranded!
     *
     * Deliberately omits per-file `parentDir.listFiles()` to avoid O(N^2) Android FUSE stalls.
     */
    internal fun releaseFileViaHideTruncateUnlink(diskFile: File): Long? {
        val parentDir = diskFile.parentFile ?: return null
        if (!diskFile.exists() || !diskFile.isFile) return null

        val originalSize = diskFile.length().coerceAtLeast(0L)
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val hiddenTmp = File(parentDir, "$GC_TMP_PREFIX$token$GC_TMP_SUFFIX")

        if (!diskFile.renameTo(hiddenTmp)) {
            return null
        }

        val truncated = runCatching {
            RandomAccessFile(hiddenTmp, "rw").use { raf ->
                raf.setLength(0L)
            }
            true
        }.getOrDefault(false)

        val deleted = runCatching { hiddenTmp.delete() }.getOrDefault(false)
        if (!truncated && !deleted) {
            runCatching { hiddenTmp.renameTo(diskFile) }
            return null
        }
        if (!deleted && hiddenTmp.exists()) {
            runCatching { hiddenTmp.deleteOnExit() }
        }
        return originalSize
    }

    /**
     * Replaces a local synced JPEG photo IN-PLACE with a compact 20-45 KB JPEG thumbnail
     * embedding Xiaomi's native `UserCommentData` (`{"ext":"jpg","sha1":"<orig_sha1>"}`).
     */
    fun slimJpegInPlace(
        context: Context,
        localEntity: LocalMediaEntity,
        originalSha1: String,
        preFetchedThumbBytes: ByteArray? = null,
        mayCommit: () -> Boolean,
    ): SlimOutcome {
        val normalizedSha1 = originalSha1.trim().lowercase()
        if (!SHA1_HEX_REGEX.matches(normalizedSha1)) {
            return SlimOutcome.Failed("缺少有效的原图 SHA-1 指纹，已中止原地瘦身")
        }
        if (!isJpegPhoto(localEntity.displayName, localEntity.mimeType, localEntity.mediaKind)) {
            return SlimOutcome.Skipped("原地瘦身当前仅支持 JPG/JPEG 照片（视频或其他格式请使用系统「立即优化」或切至「小米云盘模式」）")
        }
        if (localEntity.isSlimThumbnail || localEntity.sizeBytes <= MIN_SLIM_SOURCE_BYTES) {
            return SlimOutcome.Skipped("该照片已是小体积缩略图，无需重复瘦身")
        }

        val uri = Uri.parse(localEntity.contentUri)
        val resolver = context.contentResolver

        val diskFile = queryMediaStorePath(context, uri)?.let { File(it) }
        if (diskFile == null || !diskFile.isFile || !diskFile.canWrite() || !mayCommit()) {
            return SlimOutcome.Skipped("无法安全替换文件，已保留原图")
        }

        val workDir = File(context.cacheDir, "slim_work").apply { mkdirs() }
        val tempFile = File(workDir, "${UUID.randomUUID()}.jpg")

        try {
            // 1. Read original EXIF tags before modifying anything.
            val sourceExifTags = readExifTags(resolver, uri)
            val ext = localEntity.displayName
                .substringAfterLast('.', "jpg")
                .lowercase()
                .takeIf { it == "jpg" || it == "jpeg" }
                ?: "jpg"

            // 2. Produce compact JPEG thumbnail into tempFile.
            val usedServerThumb = tryWriteServerThumb(
                preFetchedThumbBytes = preFetchedThumbBytes,
                originalSizeBytes = localEntity.sizeBytes,
                destFile = tempFile,
            )
            if (!usedServerThumb) {
                val generated = generateLocalThumbJpeg(
                    resolver = resolver,
                    uri = uri,
                    destFile = tempFile,
                )
                if (!generated) {
                    return SlimOutcome.Failed("无法解码本地原图生成缩略图")
                }
            }

            // 3. Write original EXIF + Xiaomi native UserCommentData JSON onto tempFile.
            val destExif = ExifInterface(tempFile.absolutePath)
            for ((tag, value) in sourceExifTags) {
                if (tag == ExifInterface.TAG_ORIENTATION && usedServerThumb) {
                    // Xiaomi cloud server thumbnails are already baked upright.
                    destExif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                } else {
                    destExif.setAttribute(tag, value)
                }
            }
            if (usedServerThumb && !sourceExifTags.containsKey(ExifInterface.TAG_ORIENTATION)) {
                destExif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            }
            destExif.setAttribute(
                ExifInterface.TAG_USER_COMMENT,
                formatXiaomiUserComment(normalizedSha1, ext),
            )
            destExif.saveAttributes()

            // 4. Verify EXIF UserComment SHA-1 and smaller byte size BEFORE touching the original file.
            val verifyExif = ExifInterface(tempFile.absolutePath)
            val verifiedSha1 = parseXiaomiSlimSha1(verifyExif.getAttribute(ExifInterface.TAG_USER_COMMENT))
            if (verifiedSha1 != normalizedSha1) {
                return SlimOutcome.Failed("缩略图 EXIF SHA-1 写入校验未通过，已中止以保护原图")
            }

            val newSize = tempFile.length()
            if (newSize < 1024L || newSize >= localEntity.sizeBytes) {
                return SlimOutcome.Skipped("缩略图体积未小于原图，已保留原图")
            }

            // Verify the current original after generating the thumbnail and before committing.
            val originalMtimeMs = diskFile.lastModified().takeIf { it > 0L }
                ?: (localEntity.dateModifiedSec * 1000L).takeIf { it > 0L }
                ?: localEntity.dateTakenMs
            verifyLocalDiskFileUnchanged(diskFile, localEntity, normalizedSha1, localEntity.sizeBytes)
                ?.let { return SlimOutcome.Failed(it) }
            if (!mayCommit() || !atomicReplaceOnDisk(diskFile, tempFile, originalMtimeMs)) {
                return SlimOutcome.Failed("无法安全替换缩略图，已停止瘦身")
            }
            MediaScannerConnection.scanFile(
                context.applicationContext, arrayOf(diskFile.absolutePath), arrayOf("image/jpeg"), null,
            )
            val finalSize = diskFile.length()
            val savedBytes = (localEntity.sizeBytes - finalSize).coerceAtLeast(0L)
            return SlimOutcome.Success(
                newSizeBytes = finalSize,
                savedBytes = savedBytes,
                preservedMtimeSec = (originalMtimeMs / 1000L).coerceAtLeast(localEntity.dateModifiedSec),
            )
        } catch (e: SecurityException) {
            return SlimOutcome.Failed("写入权限已变化，已停止瘦身")
        } catch (e: Exception) {
            return SlimOutcome.Failed("原地瘦身失败：${e.message ?: "未知 I/O 错误"}")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /**
     * Overwrites an existing slimmed local thumbnail file IN-PLACE with the downloaded full-res
     * original so restoring「下载原图」never creates duplicate gallery entries.
     *
     * P1-3 hardened: verifies free space and uses atomic same-directory temp + fsync + rename
     * when direct disk access is available (never truncating the target in-place before the full
     * copy succeeds).
     */
    fun restoreOriginalInPlace(
        context: Context,
        uri: Uri,
        downloadedOriginalFile: File,
        mimeType: String,
    ): Boolean {
        return try {
            val sourceLen = downloadedOriginalFile.length()
            if (sourceLen <= 0L) return false

            val diskPath = queryMediaStorePath(context, uri)
            val diskFile = diskPath?.let { File(it) }
            val originalMtimeMs = diskFile?.lastModified()?.takeIf { it > 0L } ?: 0L

            val canWriteDirectDisk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                Environment.isExternalStorageManager() &&
                diskFile != null &&
                diskFile.exists() &&
                diskFile.canWrite()

            if (canWriteDirectDisk) {
                if (!hasEnoughFreeSpace(diskFile.parentFile, sourceLen)) {
                    return false
                }
                val replaced = atomicReplaceOnDisk(
                    targetFile = diskFile,
                    sourceFile = downloadedOriginalFile,
                    preservedMtimeMs = originalMtimeMs,
                )
                if (!replaced) {
                    // Fail closed without non-atomic truncation so existing thumbnail stays intact!
                    return false
                }
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(diskFile.absolutePath),
                    arrayOf(mimeType.ifBlank { "image/jpeg" }),
                    null,
                )
                true
            } else {
                // The repository can save a separate original. Never truncate the existing URI.
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Overwrites an existing disk file (e.g., an official thumbnail freshly auto-downloaded by
     * stock Xiaomi Gallery before our last MediaStore scan) IN-PLACE with the downloaded original,
     * preserving original mtime and triggering MediaStore scan so no `(1)` duplicate is created.
     */
    fun restoreOriginalAtDiskPath(
        context: Context,
        targetFile: File,
        downloadedOriginalFile: File,
        mimeType: String,
        notifyMediaScanner: Boolean = true,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !Environment.isExternalStorageManager()) {
            return false
        }
        return try {
            val sourceLen = downloadedOriginalFile.length()
            if (sourceLen <= 0L || !targetFile.exists() || !targetFile.isFile || !targetFile.canWrite()) {
                return false
            }
            if (!hasEnoughFreeSpace(targetFile.parentFile, sourceLen)) {
                return false
            }
            val originalMtimeMs = targetFile.lastModified().takeIf { it > 0L } ?: 0L
            val replaced = atomicReplaceOnDisk(
                targetFile = targetFile,
                sourceFile = downloadedOriginalFile,
                preservedMtimeMs = originalMtimeMs,
            )
            if (!replaced) {
                return false
            }
            if (notifyMediaScanner) {
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(targetFile.absolutePath),
                    arrayOf(mimeType.ifBlank { "image/jpeg" }),
                    null,
                )
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasEnoughFreeSpace(dir: File?, requiredBytes: Long): Boolean {
        if (dir == null) return true
        val usable = runCatching { dir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        return usable >= requiredBytes + MIN_FREE_SPACE_HEADROOM_BYTES
    }

    internal fun atomicReplaceOnDisk(
        targetFile: File,
        sourceFile: File,
        preservedMtimeMs: Long,
    ): Boolean {
        val valid = runCatching {
            targetFile.isFile && sourceFile.isFile && sourceFile.length() > 0L &&
                !java.nio.file.Files.isSymbolicLink(targetFile.toPath()) &&
                !java.nio.file.Files.isSameFile(targetFile.toPath(), sourceFile.toPath())
        }.getOrDefault(false)
        if (!valid) return false
        if (com.midrive.gallery.rust.AetherNative.isAvailable) {
            // Rust nativeRestoreInPlace writes same-dir `.midrive_restore_<token>.tmp` + fsync + atomic rename.
            return com.midrive.gallery.rust.AetherNative.restoreInPlace(
                targetPath = targetFile.absolutePath,
                sourcePath = sourceFile.absolutePath,
            )
        }
        val parentDir = targetFile.parentFile ?: return false
        val expectedBytes = sourceFile.length()
        val tmpFile = runCatching {
            File.createTempFile(".midrive_restore_", ".tmp", parentDir)
        }.getOrNull() ?: return false
        return try {
            FileOutputStream(tmpFile).use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
                out.flush()
                out.fd.sync()
            }
            if (tmpFile.length() != expectedBytes || expectedBytes <= 0L) return false
            if (preservedMtimeMs > 0L) tmpFile.setLastModified(preservedMtimeMs)
            java.nio.file.Files.move(
                tmpFile.toPath(), targetFile.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    private fun readExifTags(
        resolver: android.content.ContentResolver,
        uri: Uri,
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                for (tag in COPIED_EXIF_TAGS) {
                    exif.getAttribute(tag)?.takeIf { it.isNotBlank() }?.let { result[tag] = it }
                }
                exif.getAttribute(ExifInterface.TAG_ORIENTATION)?.takeIf { it.isNotBlank() }?.let {
                    result[ExifInterface.TAG_ORIENTATION] = it
                }
            }
        }
        return result
    }

    private fun tryWriteServerThumb(
        preFetchedThumbBytes: ByteArray?,
        originalSizeBytes: Long,
        destFile: File,
    ): Boolean {
        if (preFetchedThumbBytes == null) return false
        if (preFetchedThumbBytes.size < 2048 || preFetchedThumbBytes.size > 240 * 1024) return false
        if (preFetchedThumbBytes.size.toLong() >= originalSizeBytes / 2L) return false
        // Verify valid JPEG SOI (0xFF 0xD8) and decodable dimensions.
        if (preFetchedThumbBytes[0] != 0xFF.toByte() || preFetchedThumbBytes[1] != 0xD8.toByte()) {
            return false
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(preFetchedThumbBytes, 0, preFetchedThumbBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

        destFile.writeBytes(preFetchedThumbBytes)
        return true
    }

    private fun generateLocalThumbJpeg(
        resolver: android.content.ContentResolver,
        uri: Uri,
        destFile: File,
    ): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return false
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (maxSide / (sampleSize * 2) >= MAX_SLIM_EDGE_PX) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return false

        val scaled = try {
            scaleDownIfNeeded(decoded, MAX_SLIM_EDGE_PX)
        } finally {
            // Recycled below if scaled != decoded
        }

        return try {
            FileOutputStream(destFile, false).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, SLIM_JPEG_QUALITY, out)
            }
        } finally {
            if (scaled !== decoded) {
                scaled.recycle()
            }
            decoded.recycle()
        }
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxEdge || w <= 0 || h <= 0) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val dstW = (w * ratio).toInt().coerceAtLeast(1)
        val dstH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, dstW, dstH, true)
    }

    @Suppress("DEPRECATION")
    internal fun queryMediaStorePath(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    private fun extractJsonSubstring(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }

    private fun parseSha1FromJson(jsonStr: String, requireExt: Boolean = false): String? {
        val obj = runCatching {
            jsonParser.parseToJsonElement(jsonStr) as? JsonObject
        }.getOrNull() ?: return null
        if (obj.keys.any { it != "sha1" && it != "ext" }) return null

        val sha1Elem = obj["sha1"] as? JsonPrimitive ?: return null
        if (!sha1Elem.isString) return null
        val sha1 = sha1Elem.content.trim().lowercase()
        if (!SHA1_HEX_REGEX.matches(sha1)) return null

        val hasExtKey = obj.containsKey("ext")
        val extElem = obj["ext"]
        if (!hasExtKey || extElem == null || extElem is JsonNull) {
            if (requireExt) return null
            return sha1
        }
        val extPrim = extElem as? JsonPrimitive ?: return null
        if (!extPrim.isString) return null
        val trimmedExt = extPrim.content.trim()
        if (trimmedExt.isEmpty()) {
            if (requireExt) return null
            return sha1
        }
        if (trimmedExt.length > 16 || trimmedExt.any { it.isWhitespace() || it == '/' || it == '\\' }) {
            return null
        }
        return sha1
    }
}
