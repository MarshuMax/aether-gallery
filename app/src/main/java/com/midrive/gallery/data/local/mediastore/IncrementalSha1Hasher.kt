package com.midrive.gallery.data.local.mediastore

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.midrive.gallery.data.local.db.CloudMediaDao
import com.midrive.gallery.data.local.db.LocalMediaDao
import com.midrive.gallery.data.local.db.LocalMediaEntity
import com.midrive.gallery.data.local.db.LocalSha1Update
import com.midrive.gallery.data.media.LocalSlimmer
import com.midrive.gallery.domain.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * Incremental streaming SHA-1 hasher for local MediaStore items (v2.3.0).
 *
 * - Hardware-accelerated `ring` SHA-1 via `AetherNative.sha1Fd` / `sha1FilePath`.
 * - Avoids Android Scoped Storage GPS EXIF redaction when `MANAGE_EXTERNAL_STORAGE` is granted
 *   even if `ACCESS_MEDIA_LOCATION` is denied.
 * - Uses conditional `updateSha1IfUnchangedBatch` so concurrent slim/restore writes are NEVER
 *   clobbered with a stale hash.
 * - Throttles `onProgress` callbacks to <= 4 Hz (250ms) to stop Compose recomposition storms.
 * - Supports cooperative pause via [isPaused] so foreground batch-releases never contend on DB locks.
 */
class IncrementalSha1Hasher(
    private val context: Context,
    private val localMediaDao: LocalMediaDao,
    private val cloudMediaDao: CloudMediaDao,
) {
    private val contentResolver = context.applicationContext.contentResolver

    suspend fun hashUnhashedItems(
        reconcileBatchSize: Int = 250,
        isPaused: (() -> Boolean)? = null,
        onProgress: ((hashedCount: Int, totalToHash: Int) -> Unit)? = null,
        onBatchHashed: (suspend () -> Unit)? = null,
    ): Int = withContext(Dispatchers.IO) {
        val unhashed = localMediaDao.getUnhashedActive()
        if (unhashed.isEmpty()) {
            onProgress?.invoke(0, 0)
            return@withContext 0
        }

        val cloudWeakKeys: Set<Pair<String, Long>> = cloudMediaDao.getAllActive()
            .asSequence()
            .map { it.fileName.lowercase() to it.sizeBytes }
            .toSet()

        val prioritized = prioritizeCandidates(unhashed, cloudWeakKeys)
        val total = prioritized.size
        var hashedCount = 0
        var sinceLastReconcile = 0
        var lastProgressEmitMs = 0L
        val pendingDbWrites = ArrayList<LocalSha1Update>(DB_WRITE_BATCH_SIZE)

        onProgress?.invoke(0, total)

        for (item in prioritized) {
            currentCoroutineContext().ensureActive()
            // Cooperatively yield SQLite/IO bandwidth while user is executing a foreground batch release.
            while (isPaused?.invoke() == true) {
                currentCoroutineContext().ensureActive()
                if (pendingDbWrites.isNotEmpty()) {
                    localMediaDao.updateSha1IfUnchangedBatch(pendingDbWrites)
                    pendingDbWrites.clear()
                }
                delay(150L)
            }

            val uri = Uri.parse(item.contentUri)
            val digest = computeSha1ForUri(uri)
            if (digest != null) {
                pendingDbWrites.add(
                    LocalSha1Update(
                        mediaStoreId = item.mediaStoreId,
                        sizeBytes = item.sizeBytes,
                        dateModifiedSec = item.dateModifiedSec,
                        sha1 = digest,
                    ),
                )
                sinceLastReconcile++
            }
            hashedCount++

            if (pendingDbWrites.size >= DB_WRITE_BATCH_SIZE) {
                localMediaDao.updateSha1IfUnchangedBatch(pendingDbWrites)
                pendingDbWrites.clear()
            }

            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastProgressEmitMs >= PROGRESS_THROTTLE_MS || hashedCount == total) {
                lastProgressEmitMs = nowMs
                onProgress?.invoke(hashedCount, total)
            }

            if (reconcileBatchSize > 0 && sinceLastReconcile >= reconcileBatchSize) {
                if (pendingDbWrites.isNotEmpty()) {
                    localMediaDao.updateSha1IfUnchangedBatch(pendingDbWrites)
                    pendingDbWrites.clear()
                }
                sinceLastReconcile = 0
                if (isPaused?.invoke() != true) {
                    onBatchHashed?.invoke()
                }
            }
        }

        if (pendingDbWrites.isNotEmpty()) {
            localMediaDao.updateSha1IfUnchangedBatch(pendingDbWrites)
            pendingDbWrites.clear()
        }
        onProgress?.invoke(hashedCount, total)

        if (sinceLastReconcile > 0) {
            onBatchHashed?.invoke()
        }
        hashedCount
    }

    /**
     * Opens an [InputStream] preferring [MediaStore.setRequireOriginal] when `ACCESS_MEDIA_LOCATION`
     * is granted, or direct unredacted filesystem read when `MANAGE_EXTERNAL_STORAGE` is granted,
     * safely falling back to standard `openInputStream(uri)`.
     */
    fun openOriginalOrNormalStream(uri: Uri): InputStream? {
        val hasMediaLocation = hasMediaLocationPermission()
        if (hasMediaLocation) {
            val originalStream = try {
                val originalUri = MediaStore.setRequireOriginal(uri)
                contentResolver.openInputStream(originalUri)
            } catch (_: SecurityException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (originalStream != null) {
                return originalStream
            }
        }
        // R2-NEW-2: If MANAGE_EXTERNAL_STORAGE is granted without ACCESS_MEDIA_LOCATION, read
        // directly from disk so Android FUSE never silently zeroes GPS EXIF bytes!
        resolveDirectReadableDiskFile(uri)?.let { file ->
            runCatching { FileInputStream(file) }.getOrNull()?.let { return it }
        }
        return runCatching { contentResolver.openInputStream(uri) }.getOrNull()
    }

    /**
     * P1-4 fail-closed unredacted stream opener for uploads on API 29+:
     * Uses [MediaStore.setRequireOriginal] (when `ACCESS_MEDIA_LOCATION` is granted) or direct
     * filesystem read (when `MANAGE_EXTERNAL_STORAGE` is granted), and returns `null` rather
     * than silently falling back to a GPS-redacted MediaStore stream!
     */
    fun openUnredactedOriginalStream(uri: Uri): InputStream? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return runCatching { contentResolver.openInputStream(uri) }.getOrNull()
        }
        if (hasMediaLocationPermission()) {
            val originalStream = try {
                val originalUri = MediaStore.setRequireOriginal(uri)
                contentResolver.openInputStream(originalUri)
            } catch (_: SecurityException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (originalStream != null) {
                return originalStream
            }
        }
        resolveDirectReadableDiskFile(uri)?.let { file ->
            runCatching { FileInputStream(file) }.getOrNull()?.let { return it }
        }
        return null
    }

    /**
     * P1-4 fail-closed unredacted SHA-1 computation on API 29+ (used before pinning uploads and
     * self-healing stale GPS-redacted cached hashes). Never falls back to redacted reads on API 29+.
     */
    suspend fun computeUnredactedSha1ForUri(uri: Uri): String? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return@withContext computeSha1ForUri(uri)
        }
        if (!hasMediaLocationPermission()) {
            val diskFile = resolveDirectReadableDiskFile(uri) ?: return@withContext null
            return@withContext runCatching { computeSha1ForFile(diskFile) }.getOrNull()
        }
        if (com.midrive.gallery.rust.AetherNative.isAvailable) {
            val originalUri = runCatching { MediaStore.setRequireOriginal(uri) }.getOrNull()
            if (originalUri != null) {
                val originalDigest = runCatching {
                    contentResolver.openFileDescriptor(originalUri, "r")?.use { pfd ->
                        com.midrive.gallery.rust.AetherNative.sha1Fd(pfd.fd)
                    }
                }.getOrNull()
                if (originalDigest != null) {
                    return@withContext originalDigest
                }
            }
            resolveDirectReadableDiskFile(uri)?.let { file ->
                com.midrive.gallery.rust.AetherNative.sha1FilePath(file.absolutePath)?.let {
                    return@withContext it
                }
            }
        }
        runCatching {
            openUnredactedOriginalStream(uri)?.use { stream ->
                computeSha1FromStream(stream)
            }
        }.getOrNull()
    }

    suspend fun computeSha1ForUri(uri: Uri): String? = withContext(Dispatchers.IO) {
        val hasMediaLocation = hasMediaLocationPermission()
        if (!hasMediaLocation) {
            resolveDirectReadableDiskFile(uri)?.let { file ->
                return@withContext runCatching { computeSha1ForFile(file) }.getOrNull()
            }
        }
        if (com.midrive.gallery.rust.AetherNative.isAvailable) {
            val targetUri = resolveOriginalOrNormalUri(uri)
            // Isolate setRequireOriginal fd open so SecurityException cleanly falls back to Rust sha1Fd on normal uri!
            val originalDigest = if (targetUri != uri) {
                runCatching {
                    contentResolver.openFileDescriptor(targetUri, "r")?.use { pfd ->
                        com.midrive.gallery.rust.AetherNative.sha1Fd(pfd.fd)
                    }
                }.getOrNull()
            } else {
                null
            }
            if (originalDigest != null) {
                return@withContext originalDigest
            }
            val normalDigest = runCatching {
                contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    com.midrive.gallery.rust.AetherNative.sha1Fd(pfd.fd)
                }
            }.getOrNull()
            if (normalDigest != null) {
                return@withContext normalDigest
            }
        }
        runCatching {
            openOriginalOrNormalStream(uri)?.use { stream ->
                computeSha1FromStream(stream)
            }
        }.getOrNull()
    }

    suspend fun computeSha1ForFile(file: File): String = withContext(Dispatchers.IO) {
        if (com.midrive.gallery.rust.AetherNative.isAvailable) {
            com.midrive.gallery.rust.AetherNative.sha1FilePath(file.absolutePath)?.let {
                return@withContext it
            }
        }
        FileInputStream(file).use { stream ->
            computeSha1FromStream(stream)
        }
    }

    private fun hasMediaLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    private fun resolveDirectReadableDiskFile(uri: Uri): File? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !Environment.isExternalStorageManager()) {
            return null
        }
        val path = LocalSlimmer.queryMediaStorePath(context, uri) ?: return null
        val file = File(path)
        return file.takeIf { it.exists() && it.isFile && it.canRead() }
    }

    private fun resolveOriginalOrNormalUri(uri: Uri): Uri {
        if (!hasMediaLocationPermission()) return uri
        return runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
    }

    private suspend fun computeSha1FromStream(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-1")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read <= 0) break
            md.update(buffer, 0, read)
        }
        return bytesToLowerHex(md.digest())
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 256 * 1024
        private const val DB_WRITE_BATCH_SIZE = 100
        private const val PROGRESS_THROTTLE_MS = 250L
        private const val HEX_CHARS = "0123456789abcdef"

        internal fun prioritizeCandidates(
            unhashed: List<LocalMediaEntity>,
            cloudWeakKeys: Set<Pair<String, Long>>,
        ): List<LocalMediaEntity> {
            return unhashed.sortedWith(
                compareBy<LocalMediaEntity>(
                    { item ->
                        val weakKey = item.displayName.lowercase() to item.sizeBytes
                        if (weakKey in cloudWeakKeys) 0 else 1
                    },
                    { item ->
                        if (item.mediaKind == MediaKind.PHOTO.name) 0 else 1
                    },
                ).thenByDescending { it.dateTakenMs },
            )
        }

        private fun bytesToLowerHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }
}
