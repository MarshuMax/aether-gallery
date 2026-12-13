package com.midrive.gallery.data.local.mediastore

import com.midrive.gallery.rust.SlimDetectState
import com.midrive.gallery.data.media.LocalSlimmer
import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.midrive.gallery.data.local.db.LocalMediaDao
import com.midrive.gallery.data.local.db.LocalMediaEntity
import com.midrive.gallery.domain.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

data class LocalScanResult(
    val scannedCount: Int,
    val permissionMissing: Boolean,
    val scanGeneration: Long,
)

/**
 * API 29-35 safe Android MediaStore scanner for photos and videos.
 *
 * Key performance and reliability guarantees:
 * - Serialized via [scanMutex] so overlapping foreground/background scans never clobber each other.
 * - Retry unreadable headers without re-reading other unchanged files.
 * - Resilient against MIUI/HyperOS/OEM MediaStore selection quirks by falling back to minimal `SIZE > 0`.
 * - Merges into Room transactionally via `mergeUpsertBatch` so concurrent hashing/slimming updates are
 *   never overwritten by a stale scan snapshot.
 * - Preserves cached SHA-1 digests when `(sizeBytes, dateModifiedSec)` is unchanged.
 */
class MediaStoreScanner(
    private val context: Context,
    private val localMediaDao: LocalMediaDao,
) {
    private val contentResolver = context.applicationContext.contentResolver
    private val lastGeneration = AtomicLong(0L)
    private val scanMutex = Mutex()

    suspend fun scan(
        onFirstBatchReady: (suspend () -> Unit)? = null,
        forceRescanSlimMetadata: Boolean = false,
    ): LocalScanResult = scanMutex.withLock {
        withContext(Dispatchers.IO) {
            val canReadImages = hasImageReadPermission()
            val canReadVideos = hasVideoReadPermission()

            if (!canReadImages && !canReadVideos) {
                return@withContext LocalScanResult(
                    scannedCount = 0,
                    permissionMissing = true,
                    scanGeneration = lastGeneration.get(),
                )
            }

            val generation = nextGeneration()
            val existingById = localMediaDao.getAll().associateBy { it.mediaStoreId }
            val isColdStart = existingById.isEmpty()
            var firstBatchNotified = false
            val seenIds = HashSet<Long>(existingById.size.coerceAtLeast(256))
            var imageQuerySucceeded = false
            var videoQuerySucceeded = false

            val notifyFirstBatchIfNeeded: suspend () -> Unit = {
                if (isColdStart && !firstBatchNotified) {
                    firstBatchNotified = true
                    onFirstBatchReady?.invoke()
                }
            }

            if (canReadImages) {
                imageQuerySucceeded = scanCollection(
                    collectionUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    mediaKind = MediaKind.PHOTO,
                    existingById = existingById,
                    generation = generation,
                    seenIds = seenIds,
                    forceRescanSlimMetadata = forceRescanSlimMetadata,
                    onBatchFlushed = notifyFirstBatchIfNeeded,
                )
            }

            if (canReadVideos) {
                videoQuerySucceeded = scanCollection(
                    collectionUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    mediaKind = MediaKind.VIDEO,
                    existingById = existingById,
                    generation = generation,
                    seenIds = seenIds,
                    forceRescanSlimMetadata = forceRescanSlimMetadata,
                    onBatchFlushed = notifyFirstBatchIfNeeded,
                )
            }

            if (!imageQuerySucceeded && !videoQuerySucceeded) {
                return@withContext LocalScanResult(
                    scannedCount = 0,
                    permissionMissing = true,
                    scanGeneration = generation,
                )
            }

            // Prune only rows belonging to collections that were successfully scanned and not seen in this pass.
            val staleIds = existingById.values
                .asSequence()
                .filter { existing ->
                    val collectionScanned = when (existing.mediaKind) {
                        MediaKind.PHOTO.name -> imageQuerySucceeded
                        MediaKind.VIDEO.name -> videoQuerySucceeded
                        else -> imageQuerySucceeded || videoQuerySucceeded
                    }
                    collectionScanned && existing.mediaStoreId !in seenIds
                }
                .map { it.mediaStoreId }
                .toList()

            staleIds.chunked(UPSERT_BATCH_SIZE).forEach { chunk ->
                currentCoroutineContext().ensureActive()
                localMediaDao.deleteByIds(chunk)
            }

            LocalScanResult(
                scannedCount = seenIds.size,
                permissionMissing = false,
                scanGeneration = generation,
            )
        }
    }

    private suspend fun scanCollection(
        collectionUri: Uri,
        mediaKind: MediaKind,
        existingById: Map<Long, LocalMediaEntity>,
        generation: Long,
        seenIds: MutableSet<Long>,
        forceRescanSlimMetadata: Boolean,
        onBatchFlushed: suspend () -> Unit,
    ): Boolean {
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_TAKEN)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.MediaColumns.GENERATION_MODIFIED)
            add(MediaStore.MediaColumns.WIDTH)
            add(MediaStore.MediaColumns.HEIGHT)
            add(MediaStore.MediaColumns.BUCKET_ID)
            add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            add(MediaStore.MediaColumns.RELATIVE_PATH)
            if (mediaKind == MediaKind.VIDEO) {
                add(MediaStore.Video.Media.DURATION)
            }
        }.toTypedArray()

        val primarySelection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.IS_TRASHED} = 0 AND ${MediaStore.MediaColumns.SIZE} > 0"
        } else {
            "${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.SIZE} > 0"
        }
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        val cursor = queryCollectionResilient(
            collectionUri = collectionUri,
            projection = projection,
            primarySelection = primarySelection,
            sortOrder = sortOrder,
        ) ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Some vendor providers reject GENERATION_MODIFIED even on Android 11+.
            queryCollectionResilient(
                collectionUri, projection.filterNot { it == MediaStore.MediaColumns.GENERATION_MODIFIED }.toTypedArray(),
                primarySelection, sortOrder,
            )
        } else null
        if (cursor == null) return false

        val batch = ArrayList<LocalMediaEntity>(UPSERT_BATCH_SIZE)
        val isVideo = mediaKind == MediaKind.VIDEO

        cursor.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val dateTakenCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
            val dateModifiedCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val generationCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                c.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED)
            } else -1
            val widthCol = c.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val heightCol = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
            val bucketIdCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID)
            val bucketNameCol = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            val relPathCol = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val durationCol = if (isVideo) {
                c.getColumnIndex(MediaStore.Video.Media.DURATION)
            } else {
                -1
            }

            while (c.moveToNext()) {
                currentCoroutineContext().ensureActive()

                val id = c.getLong(idCol)
                val sizeBytes = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else 0L
                if (sizeBytes <= 0L) continue

                val displayName = if (nameCol >= 0 && !c.isNull(nameCol)) {
                    c.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "media_$id"
                } else {
                    "media_$id"
                }
                if (displayName.startsWith(".trashed-", ignoreCase = true) ||
                    displayName.startsWith(com.midrive.gallery.data.media.LocalSlimmer.GC_TMP_PREFIX) ||
                    displayName.startsWith(RESTORE_TMP_PREFIX)
                ) {
                    continue
                }
                val defaultMime = if (isVideo) "video/mp4" else "image/jpeg"
                val mimeType = if (mimeCol >= 0 && !c.isNull(mimeCol)) {
                    c.getString(mimeCol)?.ifBlank { defaultMime } ?: defaultMime
                } else {
                    defaultMime
                }
                val rawDateTaken = if (dateTakenCol >= 0 && !c.isNull(dateTakenCol)) c.getLong(dateTakenCol) else 0L
                val dateModifiedSec = if (dateModifiedCol >= 0 && !c.isNull(dateModifiedCol)) c.getLong(dateModifiedCol) else 0L
                val width = if (widthCol >= 0 && !c.isNull(widthCol)) c.getInt(widthCol) else 0
                val height = if (heightCol >= 0 && !c.isNull(heightCol)) c.getInt(heightCol) else 0
                val durationMs = if (durationCol >= 0 && !c.isNull(durationCol)) {
                    c.getLong(durationCol).coerceAtLeast(0L)
                } else {
                    0L
                }
                val bucketId = if (bucketIdCol >= 0 && !c.isNull(bucketIdCol)) c.getString(bucketIdCol) ?: "" else ""
                val relativePath = if (relPathCol >= 0 && !c.isNull(relPathCol)) c.getString(relPathCol) ?: "" else ""
                val rawBucketName = if (bucketNameCol >= 0 && !c.isNull(bucketNameCol)) c.getString(bucketNameCol) else null
                val bucketName = rawBucketName?.takeIf { it.isNotBlank() }
                    ?: extractBucketFromRelativePath(relativePath)
                    ?: "其他"

                val contentUri = ContentUris.withAppendedId(collectionUri, id)
                val dateTakenMs = DateTakenParser.resolveDateTakenMs(
                    rawDateTakenMs = rawDateTaken,
                    displayName = displayName,
                    dateModifiedSec = dateModifiedSec,
                )

                val existing = existingById[id]
                val mediaGeneration = if (generationCol >= 0 && !c.isNull(generationCol)) c.getLong(generationCol) else 0L
                val isUnchanged = existing != null &&
                    existing.mediaGeneration == mediaGeneration &&
                    existing.contentUri == contentUri.toString() &&
                    existing.sizeBytes == sizeBytes &&
                    existing.dateModifiedSec == dateModifiedSec

                val shouldDetectSlim = !isUnchanged || existing.slimCheckPending ||
                    existing.mimeType != mimeType || existing.displayName != displayName ||
                    (forceRescanSlimMetadata && !existing.isSlimThumbnail)
                val inspection = if (shouldDetectSlim && (
                        LocalSlimmer.isExifReadableImage(displayName, mimeType, mediaKind.name) ||
                            LocalSlimmer.isSlimDetectableVideo(displayName, mimeType, mediaKind.name)
                    )
                ) {
                    LocalSlimmer.inspectSlimMetadata(context, contentUri, isVideo)
                } else null
                val detectedSlimSha1 = (inspection as? SlimDetectState.Found)?.originalSha1
                val isSlimThumbnail = when {
                    detectedSlimSha1 != null -> true
                    isUnchanged -> existing.isSlimThumbnail
                    else -> false
                }
                val cachedSha1 = when {
                    detectedSlimSha1 != null -> detectedSlimSha1
                    isUnchanged -> existing.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    else -> null
                }
                val isMotion = if (isUnchanged && existing.microVideoOffset != null) {
                    existing.isMotionPhoto
                } else {
                    isLikelyMotionPhotoName(displayName = displayName, isVideo = isVideo)
                }
                val microVideoOffset = if (isUnchanged) existing.microVideoOffset else null

                seenIds.add(id)
                batch.add(
                    LocalMediaEntity(
                        mediaStoreId = id,
                        contentUri = contentUri.toString(),
                        bucketId = bucketId,
                        bucketName = bucketName,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        mediaKind = mediaKind.name,
                        sizeBytes = sizeBytes,
                        dateTakenMs = dateTakenMs,
                        dateModifiedSec = dateModifiedSec,
                        width = width,
                        height = height,
                        durationMs = durationMs,
                        sha1 = cachedSha1,
                        isMotionPhoto = isMotion,
                        microVideoOffset = microVideoOffset,
                        isTrashed = false,
                        scanGeneration = generation,
                        isSlimThumbnail = isSlimThumbnail,
                        slimCheckPending = inspection == SlimDetectState.Unsupported,
                        mediaGeneration = mediaGeneration,
                    ),
                )

                if (batch.size >= UPSERT_BATCH_SIZE) {
                    localMediaDao.mergeUpsertBatch(batch)
                    batch.clear()
                    onBatchFlushed()
                }
            }
        }

        if (batch.isNotEmpty()) {
            localMediaDao.mergeUpsertBatch(batch)
            batch.clear()
        }

        return true
    }

    private fun queryCollectionResilient(
        collectionUri: Uri,
        projection: Array<String>,
        primarySelection: String,
        sortOrder: String,
    ): Cursor? {
        return try {
            contentResolver.query(collectionUri, projection, primarySelection, null, sortOrder)
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            queryWithMinimalSelection(collectionUri, projection, sortOrder)
        } catch (_: SQLiteException) {
            queryWithMinimalSelection(collectionUri, projection, sortOrder)
        }
    }

    private fun queryWithMinimalSelection(
        collectionUri: Uri,
        projection: Array<String>,
        sortOrder: String,
    ): Cursor? {
        val safeSelection = "${MediaStore.MediaColumns.SIZE} > 0"
        return try {
            contentResolver.query(collectionUri, projection, safeSelection, null, sortOrder)
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            runCatching {
                contentResolver.query(collectionUri, projection, safeSelection, null, null)
            }.getOrNull()
        } catch (_: SQLiteException) {
            runCatching {
                contentResolver.query(collectionUri, projection, safeSelection, null, null)
            }.getOrNull()
        }
    }

    private fun extractBucketFromRelativePath(relativePath: String): String? {
        val trimmed = relativePath.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        return trimmed.substringAfterLast('/').takeIf { it.isNotBlank() }
    }

    private fun hasImageReadPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true
        }
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                isGranted(Manifest.permission.READ_MEDIA_IMAGES) ||
                    isGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                isGranted(Manifest.permission.READ_MEDIA_IMAGES)
            }
            else -> isGranted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun hasVideoReadPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true
        }
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                isGranted(Manifest.permission.READ_MEDIA_VIDEO) ||
                    isGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                isGranted(Manifest.permission.READ_MEDIA_VIDEO)
            }
            else -> isGranted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun nextGeneration(): Long {
        while (true) {
            val prev = lastGeneration.get()
            val candidate = maxOf(System.currentTimeMillis(), prev + 1L)
            if (lastGeneration.compareAndSet(prev, candidate)) {
                return candidate
            }
        }
    }

    companion object {
        private const val UPSERT_BATCH_SIZE = 500
        private const val RESTORE_TMP_PREFIX = ".midrive_restore_"

        internal fun isLikelyMotionPhotoName(displayName: String, isVideo: Boolean): Boolean =
            !isVideo && (
                displayName.startsWith("MVIMG_", ignoreCase = true) ||
                    displayName.startsWith("MP_", ignoreCase = true) ||
                    displayName.startsWith("LIVE_", ignoreCase = true)
                )
    }
}
