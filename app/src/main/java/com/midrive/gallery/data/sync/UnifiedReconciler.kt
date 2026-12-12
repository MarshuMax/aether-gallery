package com.midrive.gallery.data.sync

import androidx.room.withTransaction
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.data.local.db.AppDatabase
import com.midrive.gallery.data.local.db.CloudMediaEntity
import com.midrive.gallery.data.local.db.LocalMediaEntity
import com.midrive.gallery.data.local.db.UnifiedMediaEntity
import com.midrive.gallery.data.local.mediastore.DateTakenParser
import com.midrive.gallery.data.media.LocalSlimmer
import com.midrive.gallery.data.settings.SettingsStore
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.SyncStatus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId
import kotlin.math.abs

/**
 * Thrown when a cloud index scan unexpectedly returns 0 items for a root that previously
 * held more than [ReconcilerEngine.EMPTY_CLOUD_CIRCUIT_BREAKER_THRESHOLD] items.
 */
class EmptyCloudCircuitBreakerException(
    val previousCloudCount: Int,
) : IllegalStateException(
    "云端索引返回为空（原索引含 $previousCloudCount 项），已触发安全熔断，保留现有云端索引以防误删",
)

/**
 * Pure, deterministic reconciliation engine (JVM-testable without Android dependencies).
 *
 * Rules:
 * - Strong match ONLY when `sha1.isNotBlank() && local.sha1.equals(cloud.sha1, ignoreCase = true) && local.sizeBytes == cloud.sizeBytes`
 *   -> [DisplayState.BOTH] with `unifiedId = "sha1:$sha1"`.
 * - Filename/size alone NEVER promotes items to [DisplayState.BOTH].
 * - Local-only items (hashed or unhashed) -> [DisplayState.LOCAL_ONLY].
 * - Cloud-only items -> [DisplayState.CLOUD_ONLY].
 * - Links `/<root>/.thumbs/<sha1>.webp` thumbnail file IDs onto matching cloud / unified items.
 */
object ReconcilerEngine {

    const val EMPTY_CLOUD_CIRCUIT_BREAKER_THRESHOLD = 50
    private const val OFFICIAL_THUMB_TIME_TOLERANCE_MS = 120_000L
    private const val MAX_TIMEZONE_OFFSET_HOURS = 14L
    private const val HOUR_MS = 3_600_000L
    internal const val HEURISTIC_THUMB_MAX_PHOTO_BYTES = 4L * 1024L * 1024L
    internal const val HEURISTIC_THUMB_MAX_VIDEO_BYTES = 32L * 1024L * 1024L

    fun shouldTriggerEmptyCloudCircuitBreaker(
        previousCloudCount: Int,
        fetchedCloudCount: Int,
    ): Boolean = previousCloudCount > EMPTY_CLOUD_CIRCUIT_BREAKER_THRESHOLD && fetchedCloudCount == 0

    private data class StrongKey(
        val sha1: String,
        val sizeBytes: Long,
    )

    private data class ThumbMatchKey(
        val stemLower: String,
        val bucketLower: String,
    )

    internal fun fileNameStemLower(fileName: String): String {
        val trimmed = fileName.trim().lowercase()
        val dot = trimmed.lastIndexOf('.')
        return if (dot > 0) trimmed.substring(0, dot) else trimmed
    }

    internal fun normalizeExtensionFamily(fileName: String): String {
        val ext = fileName.trim().substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg", "jpe" -> "jpg"
            "heic", "heif" -> "heic"
            "mp4", "m4v" -> "mp4"
            else -> ext
        }
    }

    internal fun sameExtensionFamily(localName: String, cloudName: String): Boolean {
        val a = normalizeExtensionFamily(localName)
        val b = normalizeExtensionFamily(cloudName)
        return a.isNotEmpty() && a == b
    }

    internal fun isXiaomiStockOrServerBucket(bucketName: String): Boolean {
        val lower = bucketName.trim().lowercase()
        return lower == "camera" ||
            lower == "screenshots" ||
            lower == "snapshot" ||
            lower == "screenrecorder" ||
            lower == "creative" ||
            lower == "相机" ||
            lower == "截屏" ||
            lower == "录屏" ||
            lower.startsWith("album_")
    }

    internal fun isOfficialThumbnailSizeCompatible(localSizeBytes: Long, cloudSizeBytes: Long): Boolean =
        localSizeBytes > 0L &&
            localSizeBytes < cloudSizeBytes &&
            localSizeBytes * 100L <= cloudSizeBytes * 85L

    internal fun isCompatibleTimestamp(localTakenMs: Long, cloudTakenMs: Long): Boolean {
        val diff = abs(localTakenMs - cloudTakenMs)
        if (diff <= OFFICIAL_THUMB_TIME_TOLERANCE_MS) return true
        // Handle EXIF local time vs UTC timezone drift (exact whole-hour offsets up to +/-14h).
        val nearestHours = (diff + HOUR_MS / 2L) / HOUR_MS
        if (nearestHours in 1L..MAX_TIMEZONE_OFFSET_HOURS) {
            val remainder = abs(diff - nearestHours * HOUR_MS)
            if (remainder <= OFFICIAL_THUMB_TIME_TOLERANCE_MS) return true
        }
        return false
    }

    fun reconcile(
        localItems: List<LocalMediaEntity>,
        cloudItems: List<CloudMediaEntity>,
        cloudThumbBySha1: Map<String, String> = emptyMap(),
        existingStatuses: Map<String, Pair<SyncStatus, String?>> = emptyMap(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        enableOfficialThumbHeuristic: Boolean = true,
    ): List<UnifiedMediaEntity> {
        val normalizedThumbMap: Map<String, String> = if (cloudThumbBySha1.isEmpty()) {
            emptyMap()
        } else {
            cloudThumbBySha1.entries.associate { (k, v) -> k.trim().lowercase() to v }
        }

        val activeLocals = localItems.filter { !it.isTrashed }
        val activeClouds = cloudItems.filter { !it.isInTrash }

        val localByKey = LinkedHashMap<StrongKey, MutableList<LocalMediaEntity>>()
        val slimLocalsBySha1 = LinkedHashMap<String, MutableList<LocalMediaEntity>>()
        val unhashedLocals = mutableListOf<LocalMediaEntity>()

        for (local in activeLocals) {
            val sha1 = normalizeSha1(local.sha1)
            if (sha1 == null) {
                unhashedLocals.add(local)
            } else if (local.isSlimThumbnail) {
                slimLocalsBySha1.getOrPut(sha1) { mutableListOf() }.add(local)
            } else {
                val key = StrongKey(sha1, local.sizeBytes)
                localByKey.getOrPut(key) { mutableListOf() }.add(local)
            }
        }

        val cloudByKey = LinkedHashMap<StrongKey, MutableList<CloudMediaEntity>>()
        val unhashedClouds = mutableListOf<CloudMediaEntity>()

        for (cloud in activeClouds) {
            val sha1 = normalizeSha1(cloud.sha1)
            if (sha1 == null) {
                unhashedClouds.add(cloud)
            } else {
                val key = StrongKey(sha1, cloud.sizeBytes)
                cloudByKey.getOrPut(key) { mutableListOf() }.add(cloud)
            }
        }

        // P0-3 hardened heuristic: ONLY active in Xiaomi Cloud Gallery mode (disabled in Drive mode).
        // Attaches stock Xiaomi Gallery auto-downloaded EXIF-less official thumbnails onto their largest
        // CLOUD_ONLY original using conservative caps (4 MiB photo / 32 MiB video), matching extension
        // families (never pairs RAW .dng with .jpg), and stock-album-only cross-bucket fallback.
        // Strictly NEVER promotes to BOTH and NEVER touches preserved local copies.
        val cloudOnlyByBucketAndStem = HashMap<ThumbMatchKey, MutableList<Pair<String, CloudMediaEntity>>>()
        val cloudOnlyByStem = HashMap<String, MutableList<Pair<String, CloudMediaEntity>>>()
        if (enableOfficialThumbHeuristic) {
            for ((key, clouds) in cloudByKey) {
                if (localByKey[key].isNullOrEmpty()) {
                    for (cloud in clouds) {
                        if (cloud.sizeBytes > 0L) {
                            val stemLower = fileNameStemLower(cloud.fileName)
                            val tKey = ThumbMatchKey(
                                stemLower = stemLower,
                                bucketLower = cloud.bucketName.trim().lowercase(),
                            )
                            val entry = key.sha1 to cloud
                            cloudOnlyByBucketAndStem.getOrPut(tKey) { mutableListOf() }.add(entry)
                            cloudOnlyByStem.getOrPut(stemLower) { mutableListOf() }.add(entry)
                        }
                    }
                }
            }
            // Prefer the LARGEST cloud original first (e.g. 10 MB original over a 1 MB accidental duplicate).
            cloudOnlyByBucketAndStem.values.forEach { list ->
                if (list.size > 1) list.sortByDescending { it.second.sizeBytes }
            }
            cloudOnlyByStem.values.forEach { list ->
                if (list.size > 1) list.sortByDescending { it.second.sizeBytes }
            }
        }

        fun isCompatibleKindAndExtension(local: LocalMediaEntity, cloud: CloudMediaEntity): Boolean {
            val isLocalPhoto = local.mediaKind == MediaKind.PHOTO.name
            if (isLocalPhoto && cloud.mediaKind == MediaKind.VIDEO.name) {
                // Xiaomi videoLargeThumbnail is a .jpg cover for an .mp4/.mov cloud video.
                return normalizeExtensionFamily(local.displayName) == "jpg"
            }
            if (local.mediaKind != cloud.mediaKind) return false
            // Never pair RAW (.dng/.raw/.cr2/.arw/.nef) with edited/companion .jpg (or PNG with JPG).
            return sameExtensionFamily(local.displayName, cloud.fileName)
        }

        fun findMatchingCloudOnlySha1(local: LocalMediaEntity): String? {
            if (!enableOfficialThumbHeuristic) return null
            if (local.sizeBytes <= 0L) return null
            // Never heuristically classify a user's explicitly preserved local copy as a cloud thumbnail.
            if (SafeDeleteCoordinator.isPreservedLocalLocation(local.relativePath, local.bucketName)) {
                return null
            }
            val isPhoto = local.mediaKind == MediaKind.PHOTO.name
            val maxBytes = if (isPhoto) HEURISTIC_THUMB_MAX_PHOTO_BYTES else HEURISTIC_THUMB_MAX_VIDEO_BYTES
            if (local.sizeBytes > maxBytes) return null

            val stemLower = fileNameStemLower(local.displayName)
            val highEntropyName = LocalSlimmer.hasHighEntropyTimestampedName(local.displayName)
            val tKey = ThumbMatchKey(
                stemLower = stemLower,
                bucketLower = local.bucketName.trim().lowercase(),
            )

            // Tier 1: Same album bucket + exact filename stem + compatible extension family.
            val sameBucketMatch = cloudOnlyByBucketAndStem[tKey]?.firstOrNull { (_, cloud) ->
                isCompatibleKindAndExtension(local, cloud) &&
                    isOfficialThumbnailSizeCompatible(local.sizeBytes, cloud.sizeBytes) &&
                    (highEntropyName || isCompatibleTimestamp(local.dateTakenMs, cloud.takenTimeMs))
            }
            if (sameBucketMatch != null) return sameBucketMatch.first

            // Tier 2: Cross-bucket fallback ONLY when BOTH local & cloud live in Xiaomi stock/server
            // album aliases (e.g. Camera / Screenshots / snapshot / Album_xxx) — never third-party edit folders!
            if (highEntropyName && isXiaomiStockOrServerBucket(local.bucketName)) {
                val crossBucketMatch = cloudOnlyByStem[stemLower]?.firstOrNull { (_, cloud) ->
                    isXiaomiStockOrServerBucket(cloud.bucketName) &&
                        isCompatibleKindAndExtension(local, cloud) &&
                        isOfficialThumbnailSizeCompatible(local.sizeBytes, cloud.sizeBytes)
                }
                if (crossBucketMatch != null) return crossBucketMatch.first
            }

            return null
        }

        if (enableOfficialThumbHeuristic && cloudOnlyByStem.isNotEmpty()) {
            val localKeyIter = localByKey.entries.iterator()
            while (localKeyIter.hasNext()) {
                val (key, locals) = localKeyIter.next()
                if (!cloudByKey[key].isNullOrEmpty()) continue
                val remaining = mutableListOf<LocalMediaEntity>()
                for (local in locals) {
                    val matchedCloudSha1 = findMatchingCloudOnlySha1(local)
                    if (matchedCloudSha1 != null) {
                        slimLocalsBySha1.getOrPut(matchedCloudSha1) { mutableListOf() }.add(local)
                    } else {
                        remaining.add(local)
                    }
                }
                if (remaining.isEmpty()) {
                    localKeyIter.remove()
                } else if (remaining.size != locals.size) {
                    locals.clear()
                    locals.addAll(remaining)
                }
            }

            if (unhashedLocals.isNotEmpty()) {
                val iter = unhashedLocals.iterator()
                while (iter.hasNext()) {
                    val local = iter.next()
                    val matchedCloudSha1 = findMatchingCloudOnlySha1(local)
                    if (matchedCloudSha1 != null) {
                        slimLocalsBySha1.getOrPut(matchedCloudSha1) { mutableListOf() }.add(local)
                        iter.remove()
                    }
                }
            }
        }

        val allStrongKeys = LinkedHashSet<StrongKey>(localByKey.size + cloudByKey.size).apply {
            addAll(localByKey.keys)
            addAll(cloudByKey.keys)
        }

        // Detect extremely rare corrupt-metadata edge case where same sha1 has two distinct sizes.
        val sizesPerSha1 = HashMap<String, MutableSet<Long>>()
        for (key in allStrongKeys) {
            sizesPerSha1.getOrPut(key.sha1) { HashSet() }.add(key.sizeBytes)
        }

        val consumedSlimSha1s = HashSet<String>()

        val result = ArrayList<UnifiedMediaEntity>(
            allStrongKeys.size + slimLocalsBySha1.size + unhashedLocals.size + unhashedClouds.size,
        )

        for (key in allStrongKeys) {
            val locals = localByKey[key].orEmpty()
            val clouds = cloudByKey[key].orEmpty()
            val hasSizeCollision = (sizesPerSha1[key.sha1]?.size ?: 1) > 1
            val unifiedId = if (hasSizeCollision) {
                "sha1:${key.sha1}:${key.sizeBytes}"
            } else {
                "sha1:${key.sha1}"
            }

            when {
                locals.isNotEmpty() && clouds.isNotEmpty() -> {
                    val primaryLocal = choosePrimaryLocal(locals)
                    val primaryCloud = choosePrimaryCloud(clouds)
                    val thumbId = resolveThumbId(clouds, key.sha1, normalizedThumbMap)
                    val thumbUrl = resolveThumbUrl(clouds, primaryCloud)
                    val takenTimeMs = primaryLocal.dateTakenMs
                    val (status, error) = carryOverStatus(
                        existing = existingStatuses[unifiedId],
                        newState = DisplayState.BOTH,
                    )
                    consumedSlimSha1s.add(key.sha1)
                    result.add(
                        UnifiedMediaEntity(
                            unifiedId = unifiedId,
                            primaryLocalId = primaryLocal.mediaStoreId,
                            localContentUri = primaryLocal.contentUri,
                            localCount = locals.size,
                            primaryCloudId = primaryCloud.cloudFileId,
                            cloudThumbFileId = thumbId,
                            cloudThumbUrl = thumbUrl,
                            cloudCount = clouds.size,
                            displayState = DisplayState.BOTH.name,
                            syncStatus = status.name,
                            takenTimeMs = takenTimeMs,
                            dayBucket = DateTakenParser.computeDayBucket(takenTimeMs, zoneId),
                            displayName = primaryLocal.displayName,
                            bucketName = primaryLocal.bucketName,
                            sizeBytes = primaryLocal.sizeBytes,
                            mediaKind = primaryLocal.mediaKind,
                            mimeType = primaryLocal.mimeType,
                            width = primaryLocal.width,
                            height = primaryLocal.height,
                            durationMs = primaryLocal.durationMs,
                            sha1 = key.sha1,
                            isMotionPhoto = primaryLocal.isMotionPhoto,
                            microVideoOffset = primaryLocal.microVideoOffset,
                            lastError = error,
                            isSlimThumbnail = false,
                        ),
                    )
                }

                locals.isNotEmpty() -> {
                    val primaryLocal = choosePrimaryLocal(locals)
                    val takenTimeMs = primaryLocal.dateTakenMs
                    val (status, error) = carryOverStatus(
                        existing = existingStatuses[unifiedId]
                            ?: existingStatuses["local:${primaryLocal.mediaStoreId}"],
                        newState = DisplayState.LOCAL_ONLY,
                    )
                    result.add(
                        UnifiedMediaEntity(
                            unifiedId = unifiedId,
                            primaryLocalId = primaryLocal.mediaStoreId,
                            localContentUri = primaryLocal.contentUri,
                            localCount = locals.size,
                            primaryCloudId = null,
                            cloudThumbFileId = null,
                            cloudThumbUrl = null,
                            cloudCount = 0,
                            displayState = DisplayState.LOCAL_ONLY.name,
                            syncStatus = status.name,
                            takenTimeMs = takenTimeMs,
                            dayBucket = DateTakenParser.computeDayBucket(takenTimeMs, zoneId),
                            displayName = primaryLocal.displayName,
                            bucketName = primaryLocal.bucketName,
                            sizeBytes = primaryLocal.sizeBytes,
                            mediaKind = primaryLocal.mediaKind,
                            mimeType = primaryLocal.mimeType,
                            width = primaryLocal.width,
                            height = primaryLocal.height,
                            durationMs = primaryLocal.durationMs,
                            sha1 = key.sha1,
                            isMotionPhoto = primaryLocal.isMotionPhoto,
                            microVideoOffset = primaryLocal.microVideoOffset,
                            lastError = error,
                            isSlimThumbnail = false,
                        ),
                    )
                }

                clouds.isNotEmpty() -> {
                    val primaryCloud = choosePrimaryCloud(clouds)
                    val slimLocal = slimLocalsBySha1[key.sha1]?.let { choosePrimaryLocal(it) }
                    if (slimLocal != null) {
                        consumedSlimSha1s.add(key.sha1)
                    }
                    val thumbId = resolveThumbId(clouds, key.sha1, normalizedThumbMap)
                    val thumbUrl = resolveThumbUrl(clouds, primaryCloud)
                    val takenTimeMs = slimLocal?.dateTakenMs ?: primaryCloud.takenTimeMs
                    val (status, error) = carryOverStatus(
                        existing = existingStatuses[unifiedId]
                            ?: existingStatuses["cloud:${primaryCloud.cloudFileId}"],
                        newState = DisplayState.CLOUD_ONLY,
                    )
                    result.add(
                        UnifiedMediaEntity(
                            unifiedId = unifiedId,
                            primaryLocalId = slimLocal?.mediaStoreId,
                            localContentUri = slimLocal?.contentUri,
                            localCount = 0,
                            primaryCloudId = primaryCloud.cloudFileId,
                            cloudThumbFileId = thumbId,
                            cloudThumbUrl = thumbUrl,
                            cloudCount = clouds.size,
                            displayState = DisplayState.CLOUD_ONLY.name,
                            syncStatus = status.name,
                            takenTimeMs = takenTimeMs,
                            dayBucket = DateTakenParser.computeDayBucket(takenTimeMs, zoneId),
                            displayName = primaryCloud.fileName,
                            bucketName = slimLocal?.bucketName ?: primaryCloud.bucketName,
                            sizeBytes = primaryCloud.sizeBytes,
                            mediaKind = primaryCloud.mediaKind,
                            mimeType = primaryCloud.mimeType,
                            width = slimLocal?.width ?: 0,
                            height = slimLocal?.height ?: 0,
                            durationMs = 0L,
                            sha1 = key.sha1,
                            isMotionPhoto = false,
                            microVideoOffset = null,
                            lastError = error,
                            isSlimThumbnail = slimLocal != null,
                        ),
                    )
                }
            }
        }

        // Preserve any slimmed local thumbnails whose cloud original hasn't been paged in yet,
        // STRICTLY marking `isSlimThumbnail = true` so AutoBackup & manual backup NEVER upload them!
        for ((sha1, slimList) in slimLocalsBySha1) {
            if (sha1 in consumedSlimSha1s) continue
            val primarySlim = choosePrimaryLocal(slimList)
            val unifiedId = "local:${primarySlim.mediaStoreId}"
            val takenTimeMs = primarySlim.dateTakenMs
            val (status, error) = carryOverStatus(
                existing = existingStatuses[unifiedId],
                newState = DisplayState.LOCAL_ONLY,
            )
            result.add(
                UnifiedMediaEntity(
                    unifiedId = unifiedId,
                    primaryLocalId = primarySlim.mediaStoreId,
                    localContentUri = primarySlim.contentUri,
                    localCount = slimList.size,
                    primaryCloudId = null,
                    cloudThumbFileId = null,
                    cloudThumbUrl = null,
                    cloudCount = 0,
                    displayState = DisplayState.LOCAL_ONLY.name,
                    syncStatus = status.name,
                    takenTimeMs = takenTimeMs,
                    dayBucket = DateTakenParser.computeDayBucket(takenTimeMs, zoneId),
                    displayName = primarySlim.displayName,
                    bucketName = primarySlim.bucketName,
                    sizeBytes = primarySlim.sizeBytes,
                    mediaKind = primarySlim.mediaKind,
                    mimeType = primarySlim.mimeType,
                    width = primarySlim.width,
                    height = primarySlim.height,
                    durationMs = primarySlim.durationMs,
                    sha1 = sha1,
                    isMotionPhoto = false,
                    microVideoOffset = null,
                    lastError = error,
                    isSlimThumbnail = true,
                ),
            )
        }

        for (local in unhashedLocals) {
            val unifiedId = "local:${local.mediaStoreId}"
            val takenTimeMs = local.dateTakenMs
            val (status, error) = carryOverStatus(
                existing = existingStatuses[unifiedId],
                newState = DisplayState.LOCAL_ONLY,
            )
            result.add(
                UnifiedMediaEntity(
                    unifiedId = unifiedId,
                    primaryLocalId = local.mediaStoreId,
                    localContentUri = local.contentUri,
                    localCount = 1,
                    primaryCloudId = null,
                    cloudThumbFileId = null,
                    cloudThumbUrl = null,
                    cloudCount = 0,
                    displayState = DisplayState.LOCAL_ONLY.name,
                    syncStatus = status.name,
                    takenTimeMs = takenTimeMs,
                    dayBucket = DateTakenParser.computeDayBucket(takenTimeMs, zoneId),
                    displayName = local.displayName,
                    bucketName = local.bucketName,
                    sizeBytes = local.sizeBytes,
                    mediaKind = local.mediaKind,
                    mimeType = local.mimeType,
                    width = local.width,
                    height = local.height,
                    durationMs = local.durationMs,
                    sha1 = null,
                    isMotionPhoto = local.isMotionPhoto,
                    microVideoOffset = local.microVideoOffset,
                    lastError = error,
                ),
            )
        }

        for (cloud in unhashedClouds) {
            val unifiedId = "cloud:${cloud.cloudFileId}"
            val takenTimeMs = cloud.takenTimeMs
            val (status, error) = carryOverStatus(
                existing = existingStatuses[unifiedId],
                newState = DisplayState.CLOUD_ONLY,
            )
            result.add(
                UnifiedMediaEntity(
                    unifiedId = unifiedId,
                    primaryLocalId = null,
                    localContentUri = null,
                    localCount = 0,
                    primaryCloudId = cloud.cloudFileId,
                    cloudThumbFileId = cloud.cloudThumbFileId,
                    cloudThumbUrl = cloud.cloudThumbUrl?.takeIf { it.isNotBlank() },
                    cloudCount = 1,
                    displayState = DisplayState.CLOUD_ONLY.name,
                    syncStatus = status.name,
                    takenTimeMs = takenTimeMs,
                    dayBucket = DateTakenParser.computeDayBucket(takenTimeMs, zoneId),
                    displayName = cloud.fileName,
                    bucketName = cloud.bucketName,
                    sizeBytes = cloud.sizeBytes,
                    mediaKind = cloud.mediaKind,
                    mimeType = cloud.mimeType,
                    width = 0,
                    height = 0,
                    durationMs = 0L,
                    sha1 = null,
                    isMotionPhoto = false,
                    microVideoOffset = null,
                    lastError = error,
                ),
            )
        }

        result.sortWith(
            compareByDescending<UnifiedMediaEntity> { it.takenTimeMs }
                .thenByDescending { it.unifiedId },
        )
        return result
    }

    private fun normalizeSha1(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    private fun choosePrimaryLocal(items: List<LocalMediaEntity>): LocalMediaEntity {
        if (items.size == 1) return items[0]
        return items.minWith(
            compareBy<LocalMediaEntity> { if (it.bucketName.equals("Camera", ignoreCase = true)) 0 else 1 }
                .thenByDescending { it.dateTakenMs }
                .thenBy { it.mediaStoreId },
        )
    }

    private fun choosePrimaryCloud(items: List<CloudMediaEntity>): CloudMediaEntity {
        if (items.size == 1) return items[0]
        return items.minWith(
            compareBy<CloudMediaEntity> {
                if (it.cloudThumbFileId != null || !it.cloudThumbUrl.isNullOrBlank()) 0 else 1
            }
                .thenByDescending { it.takenTimeMs }
                .thenBy { it.cloudFileId },
        )
    }

    private fun resolveThumbId(
        clouds: List<CloudMediaEntity>,
        sha1: String,
        thumbBySha1: Map<String, String>,
    ): String? = thumbBySha1[sha1] ?: clouds.firstNotNullOfOrNull { it.cloudThumbFileId }

    private fun resolveThumbUrl(
        clouds: List<CloudMediaEntity>,
        primaryCloud: CloudMediaEntity,
    ): String? = primaryCloud.cloudThumbUrl?.takeIf { it.isNotBlank() }
        ?: clouds.firstNotNullOfOrNull { it.cloudThumbUrl?.takeIf { url -> url.isNotBlank() } }

    private fun carryOverStatus(
        existing: Pair<SyncStatus, String?>?,
        newState: DisplayState,
    ): Pair<SyncStatus, String?> {
        if (existing == null) return SyncStatus.IDLE to null
        val (status, error) = existing
        val stillValid = when (status) {
            SyncStatus.QUEUED_UPLOAD, SyncStatus.UPLOADING, SyncStatus.HASHING ->
                newState == DisplayState.LOCAL_ONLY
            SyncStatus.QUEUED_DOWNLOAD, SyncStatus.DOWNLOADING ->
                newState == DisplayState.CLOUD_ONLY
            SyncStatus.DELETING_LOCAL ->
                newState == DisplayState.LOCAL_ONLY || newState == DisplayState.BOTH
            SyncStatus.DELETING_CLOUD ->
                newState == DisplayState.CLOUD_ONLY || newState == DisplayState.BOTH
            SyncStatus.DELETING_BOTH ->
                true
            SyncStatus.FAILED, SyncStatus.CONFLICT ->
                true
            SyncStatus.IDLE ->
                false
        }
        return if (stillValid) status to error else SyncStatus.IDLE to null
    }
}

/**
 * Coordinates transactional Room rebuilds of `unified_media` from `local_media` and `cloud_media`.
 */
class UnifiedReconciler(
    private val db: AppDatabase,
    private val settingsStore: SettingsStore? = null,
) {
    private val reconcileMutex = Mutex()

    suspend fun reconcile(cloudThumbBySha1: Map<String, String> = emptyMap()): Int =
        reconcileMutex.withLock {
            db.withTransaction {
                rebuildInTransaction(cloudThumbBySha1)
            }
        }

    /**
     * Upserts a page of cloud items without triggering a full `unified_media` rebuild.
     * Used during large multi-page backfills so SQLite only rebuilds `unified_media`
     * periodically (e.g. page 1, every 10 pages, and on scan completion).
     */
    suspend fun upsertCloudPagesOnly(pageItems: List<CloudMediaEntity>) {
        if (pageItems.isEmpty()) return
        reconcileMutex.withLock {
            val cloudDao = db.cloudMediaDao()
            db.withTransaction {
                pageItems.chunked(UPSERT_BATCH_SIZE).forEach { chunk ->
                    cloudDao.upsertAll(chunk)
                }
            }
        }
    }

    /**
     * Progressively upserts a single fetched page of cloud items and reconciles immediately so
     * cloud photos appear in the UI starting on page 1.
     */
    suspend fun upsertCloudPageAndReconcile(pageItems: List<CloudMediaEntity>): Int =
        reconcileMutex.withLock {
            val cloudDao = db.cloudMediaDao()
            db.withTransaction {
                pageItems.chunked(UPSERT_BATCH_SIZE).forEach { chunk ->
                    cloudDao.upsertAll(chunk)
                }
                rebuildInTransaction(emptyMap())
            }
        }

    /**
     * Completes a progressive cloud scan. Only prunes stale rows when [completedFullScan] is true
     * (so truncated paginated scans never delete older items) and after checking the empty-cloud
     * circuit breaker.
     */
    suspend fun finalizeCloudSyncAndReconcile(
        syncGeneration: Long,
        fetchedCount: Int,
        previousCloudCount: Int,
        completedFullScan: Boolean,
    ): Int = reconcileMutex.withLock {
        if (!completedFullScan) {
            return@withLock db.withTransaction { rebuildInTransaction(emptyMap()) }
        }
        if (ReconcilerEngine.shouldTriggerEmptyCloudCircuitBreaker(previousCloudCount, fetchedCount)) {
            throw EmptyCloudCircuitBreakerException(previousCloudCount)
        }
        val cloudDao = db.cloudMediaDao()
        db.withTransaction {
            cloudDao.deleteStale(syncGeneration)
            rebuildInTransaction(emptyMap())
        }
    }

    /**
     * Atomically applies a full cloud scan result to `cloud_media` and rebuilds `unified_media`.
     * Trips [EmptyCloudCircuitBreakerException] before any stale purge if the cloud scan
     * unexpectedly returned 0 items for a root that previously had > 50 active cloud items.
     */
    suspend fun applyCloudScanAndReconcile(
        scannedCloudItems: List<CloudMediaEntity>,
        cloudThumbBySha1: Map<String, String>,
        syncGeneration: Long,
    ): Int = reconcileMutex.withLock {
        val cloudDao = db.cloudMediaDao()
        val previousCloudCount = cloudDao.countActive()
        if (ReconcilerEngine.shouldTriggerEmptyCloudCircuitBreaker(previousCloudCount, scannedCloudItems.size)) {
            throw EmptyCloudCircuitBreakerException(previousCloudCount)
        }

        val normalizedThumbs = cloudThumbBySha1.entries.associate { (k, v) ->
            k.trim().lowercase() to v
        }
        val enrichedCloudItems = scannedCloudItems.map { item ->
            val key = item.sha1?.trim()?.lowercase()
            val linkedThumb = if (key != null) normalizedThumbs[key] ?: item.cloudThumbFileId else item.cloudThumbFileId
            if (linkedThumb != item.cloudThumbFileId) {
                item.copy(cloudThumbFileId = linkedThumb)
            } else {
                item
            }
        }

        db.withTransaction {
            enrichedCloudItems.chunked(UPSERT_BATCH_SIZE).forEach { chunk ->
                cloudDao.upsertAll(chunk)
            }
            cloudDao.deleteStale(syncGeneration)
            rebuildInTransaction(normalizedThumbs)
        }
    }

    private suspend fun rebuildInTransaction(cloudThumbBySha1: Map<String, String>): Int {
        val localDao = db.localMediaDao()
        val cloudDao = db.cloudMediaDao()
        val unifiedDao = db.unifiedMediaDao()

        val existingStatuses = unifiedDao.getAllSnapshot().associate { entity ->
            val parsedStatus = runCatching { SyncStatus.valueOf(entity.syncStatus) }
                .getOrDefault(SyncStatus.IDLE)
            entity.unifiedId to (parsedStatus to entity.lastError)
        }

        val locals = localDao.getAllActive()
        val clouds = cloudDao.getAllActive()
        val enableHeuristic =
            (settingsStore?.current()?.cloudEngineMode ?: CloudEngineMode.XIAOMI_GALLERY) == CloudEngineMode.XIAOMI_GALLERY
        val unified = ReconcilerEngine.reconcile(
            localItems = locals,
            cloudItems = clouds,
            cloudThumbBySha1 = cloudThumbBySha1,
            existingStatuses = existingStatuses,
            enableOfficialThumbHeuristic = enableHeuristic,
        )

        unifiedDao.replaceAll(unified)
        return unified.size
    }

    companion object {
        private const val UPSERT_BATCH_SIZE = 500
    }
}
