package com.midrive.gallery.data.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.midrive.gallery.data.local.db.LocalMediaEntity
import com.midrive.gallery.domain.MediaKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Base64
import java.util.UUID

/**
 * Local storage release & photo slimmer compatible with Xiaomi Gallery (`com.miui.gallery 5.4.3.6`).
 *
 * Two complementary zero-trash mechanisms for HyperOS:
 * 1. **Xiaomi Native Cloud Release** ([releaseLocalForXiaomiNativeCloud], primary when
 *    `MANAGE_EXTERNAL_STORAGE` is granted):
 *    - Works for ALL media formats: JPG, PNG, HEIC, Motion Photos (`MVIMG_`), and MP4 videos.
 *    - Atomic same-directory rename to a dot-hidden non-media temp file (`.midrive_gc_<uuid>.tmp`)
 *      so `ExternalScanResolver` skips it (`"this is a hide path."` + `"not image/video"`).
 *    - Immediate 0-byte truncate (`RandomAccessFile.setLength(0L)`) freeing 100% of storage blocks
 *      and triggering `"File size is empty, skip!"`, followed by direct POSIX unlink (`File.delete()`)
 *      — never calling `MediaStore.createTrashRequest()`, `contentResolver.delete()`, or File Explorer.
 *    - Triggers `CleanFileScanner` on the old path so stock Xiaomi Gallery clears `localFile = ''`
 *      WITHOUT touching「最近删除」, switches the photo/video to official blue `☁️` cloud-only state,
 *      auto-downloads Xiaomi's official lightweight thumbnail, and shows native「更多 → 下载原文件」.
 * 2. **In-Place EXIF Slimming** ([slimJpegInPlace], fallback when `MANAGE_EXTERNAL_STORAGE` is absent):
 *    - Replaces local JPEG bytes IN-PLACE with a compact thumbnail carrying Xiaomi's native
 *      EXIF `UserComment` (`{"ext":"jpg","sha1":"<orig_sha1>"}`), zero delete and zero trash.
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

        data class NeedsWritePermission(val uri: Uri) : SlimOutcome()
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
            name.endsWith(".png") ||
            name.endsWith(".webp") ||
            name.endsWith(".heic") ||
            name.endsWith(".heif")
    }

    fun isSlimDetectableVideo(displayName: String, mimeType: String, mediaKind: String): Boolean {
        if (mediaKind != MediaKind.VIDEO.name) return false
        val mime = mimeType.lowercase()
        val name = displayName.lowercase()
        return mime == "video/mp4" ||
            mime == "video/quicktime" ||
            name.endsWith(".mp4") ||
            name.endsWith(".m4v") ||
            name.endsWith(".mov")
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
     * Parses Xiaomi Gallery's `UserCommentData` JSON (raw UTF-8 or Base64-encoded JSON containing
     * both `"sha1"` and `"ext"`) from an EXIF `UserComment` attribute and returns the validated
     * 40-char lowercase SHA-1. Bare 40-hex strings are intentionally rejected so non-Xiaomi EXIF
     * comments can never misclassify a full-resolution photo as a slim thumbnail.
     */
    fun parseXiaomiSlimSha1(userComment: String?): String? {
        if (userComment.isNullOrBlank()) return null
        val cleaned = userComment
            .replace("\u0000", "")
            .removePrefix("ASCII")
            .trim()
        if (cleaned.isEmpty()) return null

        val directJson = extractJsonSubstring(cleaned)
        if (directJson != null) {
            parseSha1FromJson(directJson)?.let { return it }
        }

        // Xiaomi UserCommentData also supports Base64-encoded JSON payloads.
        val decoded = runCatching {
            String(Base64.getMimeDecoder().decode(cleaned), Charsets.UTF_8)
        }.getOrNull()
        val decodedJson = decoded?.let { extractJsonSubstring(it) }
        if (decodedJson != null) {
            parseSha1FromJson(decodedJson)?.let { return it }
        }
        return null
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

    private fun hasMediaLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Releases a cloud-synced local media file (photo, Motion Photo, HEIC, or video) using Xiaomi
     * HyperOS `CleanFileScanner`-compatible hide-rename + 0-byte truncate + direct unlink
     * executed natively in Rust (`libaether_core.so`) with JVM fallback.
     *
     * Performs a mandatory local TOCTOU check against [localEntity] and [expectedCloudSha1]
     * immediately before releasing: if the on-disk file was edited since the last scan and its
     * live SHA-1 no longer matches the cloud copy, release is BLOCKED so edits are never lost.
     */
    fun verifyLocalDiskFileUnchanged(
        diskFile: File,
        localEntity: LocalMediaEntity,
        expectedCloudSha1: String? = null,
        expectedCloudSizeBytes: Long = 0L,
        forceLiveSha1: Boolean = false,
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
        val currentDiskMtimeSec = diskFile.lastModified() / 1000L
        val sizeDrifted = localEntity.sizeBytes > 0L && currentDiskSize != localEntity.sizeBytes
        // Missing dateModifiedSec (<= 0) is treated as drifted so a live SHA-1 check is mandatory.
        val mtimeDrifted = localEntity.dateModifiedSec <= 0L ||
            kotlin.math.abs(currentDiskMtimeSec - localEntity.dateModifiedSec) > 2L
        if (forceLiveSha1 || sizeDrifted || mtimeDrifted || localRowSha1 == null) {
            val targetSha1 = expectedSha1 ?: localRowSha1
            val liveSha1 = computeDiskFileSha1(diskFile)
            if (sizeDrifted || targetSha1 == null || liveSha1 == null || liveSha1 != targetSha1) {
                return "检测到本地文件在上次扫描后发生修改（大小或指纹已变化），已中止释放以保护未同步的新内容"
            }
        }
        return null
    }

    fun verifyLocalUriUnchanged(
        context: Context,
        localEntity: LocalMediaEntity,
        expectedCloudSha1: String? = null,
        expectedCloudSizeBytes: Long = 0L,
    ): String? {
        val uri = Uri.parse(localEntity.contentUri)
        val forceLiveSha1 = !hasMediaLocationPermission(context)
        val diskPath = queryMediaStorePath(context, uri)
        val diskFile = diskPath?.let { File(it) }
        if (diskFile != null && diskFile.exists() && diskFile.isFile) {
            return verifyLocalDiskFileUnchanged(
                diskFile = diskFile,
                localEntity = localEntity,
                expectedCloudSha1 = expectedCloudSha1,
                expectedCloudSizeBytes = expectedCloudSizeBytes,
                forceLiveSha1 = forceLiveSha1,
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

        // P0-4 + R2-NEW-2 TOCTOU guard: unconditionally verify size, SHA-1, and live disk state
        // (forcing live SHA-1 when ACCESS_MEDIA_LOCATION is not granted) before releasing.
        verifyLocalDiskFileUnchanged(
            diskFile = diskFile,
            localEntity = localEntity,
            expectedCloudSha1 = expectedCloudSha1,
            expectedCloudSizeBytes = expectedCloudSizeBytes,
            forceLiveSha1 = !hasMediaLocationPermission(context),
        )?.let { driftError ->
            return NativeReleaseOutcome.Failed(driftError)
        }

        return try {
            val freed = com.midrive.gallery.rust.AetherNative.releaseHideTruncateUnlink(diskFile.absolutePath)
                ?: releaseFileViaHideTruncateUnlink(diskFile)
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

        // P0-4 TOCTOU guard before slimming: verify live file matches originalSha1 / sizeBytes.
        val preDiskPath = queryMediaStorePath(context, uri)
        val preDiskFile = preDiskPath?.let { File(it) }
        if (preDiskFile != null && preDiskFile.exists() && preDiskFile.isFile) {
            verifyLocalDiskFileUnchanged(
                diskFile = preDiskFile,
                localEntity = localEntity,
                expectedCloudSha1 = normalizedSha1,
                expectedCloudSizeBytes = localEntity.sizeBytes,
            )?.let { driftErr ->
                return SlimOutcome.Failed(driftErr)
            }
        } else {
            val liveSha1 = computeUriSha1(context, uri)
            if (liveSha1 == null || liveSha1 != normalizedSha1) {
                return SlimOutcome.Failed("检测到本地照片内容已变化，已中止原地瘦身以保护未同步原图")
            }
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

            // 5. Atomically replace target file IN-PLACE (zero delete, zero .trashed-).
            val diskPath = preDiskPath ?: queryMediaStorePath(context, uri)
            val diskFile = diskPath?.let { File(it) }
            val originalMtimeMs = diskFile?.lastModified()?.takeIf { it > 0L }
                ?: (localEntity.dateModifiedSec * 1000L).takeIf { it > 0L }
                ?: localEntity.dateTakenMs

            val canWriteDirectDisk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                Environment.isExternalStorageManager() &&
                diskFile != null &&
                diskFile.exists() &&
                diskFile.canWrite()

            if (canWriteDirectDisk) {
                val replacedAtomically = atomicReplaceOnDisk(
                    targetFile = diskFile,
                    sourceFile = tempFile,
                    preservedMtimeMs = originalMtimeMs,
                )
                if (!replacedAtomically) {
                    return SlimOutcome.Failed("原子替换缩略图失败（可能存储空间不足），原图已完整保留")
                }
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(diskFile.absolutePath),
                    arrayOf("image/jpeg"),
                    null,
                )
            } else {
                val targetDir = diskFile?.parentFile ?: Environment.getExternalStorageDirectory()
                if (!hasEnoughFreeSpace(targetDir, newSize)) {
                    return SlimOutcome.Failed("存储空间不足，已中止原地瘦身以保护原图")
                }
                try {
                    val copiedBytes = resolver.openOutputStream(uri, "wt")?.use { out ->
                        val n = FileInputStream(tempFile).use { input ->
                            input.copyTo(out, COPY_BUFFER_BYTES)
                        }
                        out.flush()
                        n
                    } ?: return SlimOutcome.Failed("无法打开本地文件写入流")
                    if (copiedBytes != newSize) {
                        return SlimOutcome.Failed("缩略图写入字节数不完整($copiedBytes / $newSize)")
                    }
                } catch (_: SecurityException) {
                    return SlimOutcome.NeedsWritePermission(uri)
                }
                if (diskFile != null && diskFile.exists()) {
                    if (originalMtimeMs > 0L) {
                        runCatching { diskFile.setLastModified(originalMtimeMs) }
                    }
                    MediaScannerConnection.scanFile(
                        context.applicationContext,
                        arrayOf(diskFile.absolutePath),
                        arrayOf("image/jpeg"),
                        null,
                    )
                }
            }

            val finalSize = diskFile?.takeIf { it.exists() && it.length() > 0L }?.length() ?: newSize
            val savedBytes = (localEntity.sizeBytes - finalSize).coerceAtLeast(0L)
            return SlimOutcome.Success(
                newSizeBytes = finalSize,
                savedBytes = savedBytes,
                preservedMtimeSec = (originalMtimeMs / 1000L).coerceAtLeast(localEntity.dateModifiedSec),
            )
        } catch (e: SecurityException) {
            return SlimOutcome.NeedsWritePermission(uri)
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
                val targetDir = diskFile?.parentFile ?: Environment.getExternalStorageDirectory()
                if (!hasEnoughFreeSpace(targetDir, sourceLen)) {
                    return false
                }
                val written = context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    val copied = FileInputStream(downloadedOriginalFile).use { input ->
                        input.copyTo(out, COPY_BUFFER_BYTES)
                    }
                    out.flush()
                    copied == sourceLen
                } ?: false
                if (written && diskFile != null && diskFile.exists()) {
                    MediaScannerConnection.scanFile(
                        context.applicationContext,
                        arrayOf(diskFile.absolutePath),
                        arrayOf(mimeType.ifBlank { "image/jpeg" }),
                        null,
                    )
                }
                written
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
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(targetFile.absolutePath),
                arrayOf(mimeType.ifBlank { "image/jpeg" }),
                null,
            )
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

    private fun atomicReplaceOnDisk(
        targetFile: File,
        sourceFile: File,
        preservedMtimeMs: Long,
    ): Boolean {
        if (com.midrive.gallery.rust.AetherNative.isAvailable) {
            // Rust nativeRestoreInPlace writes same-dir `.midrive_restore_<token>.tmp` + fsync + atomic rename.
            return com.midrive.gallery.rust.AetherNative.restoreInPlace(
                targetPath = targetFile.absolutePath,
                sourcePath = sourceFile.absolutePath,
            )
        }
        val parentDir = targetFile.parentFile ?: return false
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val tmpFile = File(parentDir, ".midrive_restore_$token.tmp")
        return try {
            FileOutputStream(tmpFile, false).use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, COPY_BUFFER_BYTES)
                }
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (tmpFile.length() != sourceFile.length()) {
                runCatching { tmpFile.delete() }
                return false
            }
            if (preservedMtimeMs > 0L) {
                runCatching { tmpFile.setLastModified(preservedMtimeMs) }
            }
            if (!tmpFile.renameTo(targetFile)) {
                runCatching { tmpFile.delete() }
                return false
            }
            true
        } catch (_: Throwable) {
            runCatching { tmpFile.delete() }
            false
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

    private fun parseSha1FromJson(jsonStr: String): String? {
        val obj = runCatching {
            jsonParser.parseToJsonElement(jsonStr) as? JsonObject
        }.getOrNull() ?: return null
        val ext = (obj["ext"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 16 }
            ?: return null
        if (ext.any { it.isWhitespace() || it == '/' || it == '\\' }) return null
        val sha1 = (obj["sha1"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            ?: return null
        return sha1.takeIf { SHA1_HEX_REGEX.matches(it) }
    }
}
