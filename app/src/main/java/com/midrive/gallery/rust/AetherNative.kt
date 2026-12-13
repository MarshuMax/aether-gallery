package com.midrive.gallery.rust

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tri-state result from native Rust slim/official thumbnail detection
 * (JPEG, PNG, WebP, HEIC/HEIF, and MP4 `MiCloudSHA1`).
 */
sealed class SlimDetectState {
    data class Found(val originalSha1: String) : SlimDetectState()
    data object NoneParsed : SlimDetectState()
    data object Unsupported : SlimDetectState()
}

/**
 * JNI bridge to Aether's compiled native Rust core (`libaether_core.so` v2.1.0).
 *
 * Powers:
 * - Hardware-accelerated `ring` SHA-1 hashing (non-mutating `pread64` over file paths & Android fds)
 * - Native Rust MiCloud Gallery & Drive HTTP/TLS 1.3 (`ureq` + `rustls`) sync, HEAD/Range verify & zero-copy FD KSS upload
 * - Native Rust container parser for JPEG/PNG/WebP/HEIC EXIF `UserComment` & MP4 `MiCloudSHA1`
 * - Native Rust POSIX Xiaomi zero-trash release (`rename` -> `.midrive_gc_*.tmp` -> `ftruncate(0)` -> `unlink`)
 * - All JNI entrypoints wrapped in Rust `catch_unwind` (never SIGABRT on panic).
 */
object AetherNative {

    private val loaded = AtomicBoolean(false)

    val isAvailable: Boolean
        get() = loaded.get()

    init {
        try {
            System.loadLibrary("aether_core")
            loaded.set(true)
        } catch (_: UnsatisfiedLinkError) {
            loaded.set(false)
        } catch (_: Throwable) {
            loaded.set(false)
        }
    }

    fun engineVersionOrFallback(): String {
        if (!isAvailable) return "JVM Fallback (Unit Test)"
        return runCatching { nativeEngineVersion() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "Aether Rust Core 2.3.0"
    }

    fun sha1FilePath(path: String): String? {
        if (!isAvailable || path.isBlank()) return null
        return runCatching { nativeSha1FilePath(path) }.getOrNull()?.takeIf { it.length == 40 }
    }

    fun sha1Fd(fd: Int): String? {
        if (!isAvailable || fd < 0) return null
        return runCatching { nativeSha1Fd(fd) }.getOrNull()?.takeIf { it.length == 40 }
    }

    fun detectSlimSha1Path(path: String): String? =
        (detectSlimSha1PathTriState(path) as? SlimDetectState.Found)?.originalSha1

    fun detectSlimSha1Fd(fd: Int): String? =
        (detectSlimSha1FdTriState(fd) as? SlimDetectState.Found)?.originalSha1

    fun detectSlimSha1PathTriState(path: String): SlimDetectState {
        if (!isAvailable || path.isBlank()) return SlimDetectState.Unsupported
        val raw = runCatching { nativeDetectSlimSha1PathTriState(path) }.getOrNull()
        return parseTriState(raw)
    }

    fun detectSlimSha1FdTriState(fd: Int): SlimDetectState {
        if (!isAvailable || fd < 0) return SlimDetectState.Unsupported
        val raw = runCatching { nativeDetectSlimSha1FdTriState(fd) }.getOrNull()
        return parseTriState(raw)
    }

    private fun parseTriState(raw: String?): SlimDetectState {
        if (raw == null) return SlimDetectState.Unsupported
        if (raw == "NONE") return SlimDetectState.NoneParsed
        if (raw.startsWith("FOUND:")) {
            val sha1 = raw.removePrefix("FOUND:").trim().lowercase()
            if (sha1.length == 40) return SlimDetectState.Found(sha1)
        }
        return SlimDetectState.Unsupported
    }

    fun releaseHideTruncateUnlink(path: String): Long? {
        if (!isAvailable || path.isBlank()) return null
        return runCatching { nativeReleaseHideTruncateUnlink(path) }
            .getOrNull()
            ?.takeIf { it >= 0L }
    }

    fun sweepStaleGcTempsIfNeeded(dirPath: String, force: Boolean = false): Int {
        if (!isAvailable || dirPath.isBlank()) return 0
        return runCatching { nativeSweepStaleGcTempsIfNeeded(dirPath, force) }.getOrDefault(0)
    }

    fun restoreInPlace(targetPath: String, sourcePath: String): Boolean {
        if (!isAvailable || targetPath.isBlank() || sourcePath.isBlank()) return false
        return runCatching { nativeRestoreInPlace(targetPath, sourcePath) }.getOrDefault(false)
    }

    fun resetGallerySessionState() {
        if (!isAvailable) return
        runCatching { nativeResetGallerySessionState() }
    }

    fun invalidateGalleryPrepareKeepRateLimit() {
        if (!isAvailable) return
        runCatching { nativeInvalidateGalleryPrepareKeepRateLimit() }
    }

    fun updateGallerySessionToken(userId: String, serviceToken: String) {
        if (!isAvailable || userId.isBlank() || serviceToken.isBlank()) return
        runCatching { nativeUpdateGallerySessionToken(userId, serviceToken) }
    }

    // --- Raw JNI declarations (kept un-obfuscated via proguard-rules.pro) ---

    @JvmStatic
    external fun nativeEngineVersion(): String?

    @JvmStatic
    external fun nativeSha1FilePath(path: String): String?

    @JvmStatic
    external fun nativeSha1Fd(fd: Int): String?

    @JvmStatic
    external fun nativeDetectSlimSha1Path(path: String): String?

    @JvmStatic
    external fun nativeDetectSlimSha1Fd(fd: Int): String?

    @JvmStatic
    external fun nativeDetectSlimSha1PathTriState(path: String): String?

    @JvmStatic
    external fun nativeDetectSlimSha1FdTriState(fd: Int): String?

    @JvmStatic
    external fun nativeReleaseHideTruncateUnlink(path: String): Long

    @JvmStatic
    external fun nativeSweepStaleGcTempsIfNeeded(dirPath: String, force: Boolean): Int

    @JvmStatic
    external fun nativeRestoreInPlace(targetPath: String, sourcePath: String): Boolean

    @JvmStatic
    external fun nativeResetGallerySessionState()

    @JvmStatic
    external fun nativeInvalidateGalleryPrepareKeepRateLimit()

    @JvmStatic
    external fun nativeUpdateGallerySessionToken(userId: String, serviceToken: String)

    @JvmStatic
    external fun nativeGetQuota(sessionJson: String): String?

    @JvmStatic
    external fun nativeListChildren(
        sessionJson: String,
        isGalleryMode: Boolean,
        parentId: String,
        pageNo: Int,
        limit: Int,
        foldersOnly: Boolean,
    ): String?

    @JvmStatic
    external fun nativeCreateOrGetFolder(
        sessionJson: String,
        isGalleryMode: Boolean,
        parentId: String,
        name: String,
    ): String?

    @JvmStatic
    external fun nativeGetFileDetail(
        sessionJson: String,
        isGalleryMode: Boolean,
        fileId: String,
    ): String?

    @JvmStatic
    external fun nativeResolveDownloadSpec(
        sessionJson: String,
        isGalleryMode: Boolean,
        fileId: String,
        preferPostFallback: Boolean,
    ): String?

    @JvmStatic
    external fun nativeDownloadFile(
        sessionJson: String,
        isGalleryMode: Boolean,
        fileId: String,
        destPath: String,
    ): String?

    @JvmStatic
    external fun nativeDownloadThumbnailToFile(
        sessionJson: String,
        url: String,
        destPath: String,
    ): String?

    @JvmStatic
    external fun nativeDownloadBytes(
        sessionJson: String,
        isGalleryMode: Boolean,
        fileId: String,
    ): ByteArray?

    @JvmStatic
    external fun nativeDownloadThumbnailUrl(
        sessionJson: String,
        url: String,
    ): ByteArray?

    @JvmStatic
    external fun nativeUploadFile(
        sessionJson: String,
        isGalleryMode: Boolean,
        parentId: String,
        fileName: String,
        mimeType: String,
        localCreateTimeMs: Long,
        localModifyTimeMs: Long,
        sourcePath: String,
        expectedSizeBytes: Long,
        expectedSha1: String,
    ): String?

    @JvmStatic
    external fun nativeUploadFd(
        sessionJson: String,
        isGalleryMode: Boolean,
        parentId: String,
        fileName: String,
        mimeType: String,
        localCreateTimeMs: Long,
        localModifyTimeMs: Long,
        rawFd: Int,
        expectedSizeBytes: Long,
        expectedSha1: String,
    ): String?

    @JvmStatic
    external fun nativeDriveUploadBytes(
        sessionJson: String,
        parentId: String,
        fileName: String,
        mimeType: String,
        payload: ByteArray,
    ): String?

    @JvmStatic
    external fun nativeDriveRename(
        sessionJson: String,
        recordId: String,
        newName: String,
    ): String?

    @JvmStatic
    external fun nativeMoveToTrash(
        sessionJson: String,
        isGalleryMode: Boolean,
        targetsJson: String,
    ): String?

    @JvmStatic
    external fun nativeDriveListTrash(
        sessionJson: String,
        cursor: String,
    ): String?

    @JvmStatic
    external fun nativeDriveTrashAction(
        sessionJson: String,
        trashId: String,
        isPurge: Boolean,
    ): String?
}
