package com.midrive.gallery.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.midrive.gallery.domain.MediaCounts
import kotlinx.coroutines.flow.Flow

data class MediaCountsTuple(
    val allCount: Int,
    val localOnlyCount: Int,
    val cloudOnlyCount: Int,
    val bothCount: Int,
    val releasableLocalBytes: Long,
) {
    fun toDomain(): MediaCounts = MediaCounts(
        allCount = allCount,
        localOnlyCount = localOnlyCount,
        cloudOnlyCount = cloudOnlyCount,
        bothCount = bothCount,
        releasableLocalBytes = releasableLocalBytes,
    )
}

data class LocalSha1Update(
    val mediaStoreId: Long,
    val sizeBytes: Long,
    val dateModifiedSec: Long,
    val sha1: String,
)

@Dao
interface LocalMediaDao {

    @Query("SELECT * FROM local_media WHERE isTrashed = 0")
    suspend fun getAllActive(): List<LocalMediaEntity>

    @Query("SELECT * FROM local_media")
    suspend fun getAll(): List<LocalMediaEntity>

    @Query("SELECT * FROM local_media WHERE mediaStoreId = :mediaStoreId LIMIT 1")
    suspend fun getById(mediaStoreId: Long): LocalMediaEntity?

    @Query("SELECT * FROM local_media WHERE mediaStoreId IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<LocalMediaEntity>

    @Query("SELECT * FROM local_media WHERE isTrashed = 0 AND slimCheckPending = 0 AND sha1 = :sha1Lower")
    suspend fun getActiveBySha1Exact(sha1Lower: String): List<LocalMediaEntity>

    suspend fun getActiveBySha1(sha1: String): List<LocalMediaEntity> =
        getActiveBySha1Exact(sha1.trim().lowercase())

    @Query("SELECT * FROM local_media WHERE isTrashed = 0 AND slimCheckPending = 0 AND isSlimThumbnail = 0 AND (sha1 IS NULL OR sha1 = '')")
    suspend fun getUnhashedActive(): List<LocalMediaEntity>

    @Query("SELECT COUNT(*) FROM local_media WHERE isTrashed = 0")
    suspend fun countActive(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<LocalMediaEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: LocalMediaEntity)

    /**
     * Transactionally merges scanned MediaStore rows against live DB rows so concurrent hashing,
     * in-place slimming, or restores are NEVER clobbered by a stale scanner snapshot.
     */
    @Transaction
    suspend fun mergeUpsertBatch(incoming: List<LocalMediaEntity>) {
        if (incoming.isEmpty()) return
        val liveById = incoming.map { it.mediaStoreId }
            .chunked(500)
            .flatMap { chunk -> getByIds(chunk) }
            .associateBy { it.mediaStoreId }
        val merged = incoming.map { row ->
            val normalizedRow = row.copy(sha1 = row.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() })
            val live = liveById[row.mediaStoreId]
            when {
                // Newer direct write (markSlimmed / restoreOriginalInPlace / preserveLocalCopy) wins!
                live != null && live.scanGeneration > normalizedRow.scanGeneration -> live
                live != null &&
                    live.mediaGeneration == normalizedRow.mediaGeneration &&
                    live.contentUri == normalizedRow.contentUri &&
                    live.sizeBytes == normalizedRow.sizeBytes &&
                    live.dateModifiedSec == normalizedRow.dateModifiedSec -> {
                    val liveSha1 = live.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    val mergedSha1 = when {
                        normalizedRow.isSlimThumbnail && normalizedRow.sha1 != null -> normalizedRow.sha1
                        live.isSlimThumbnail && liveSha1 != null -> liveSha1
                        else -> normalizedRow.sha1 ?: liveSha1
                    }
                    normalizedRow.copy(
                        sha1 = mergedSha1,
                        isSlimThumbnail = normalizedRow.isSlimThumbnail || live.isSlimThumbnail,
                        isMotionPhoto = if (live.microVideoOffset != null) live.isMotionPhoto else normalizedRow.isMotionPhoto,
                        microVideoOffset = normalizedRow.microVideoOffset ?: live.microVideoOffset,
                        isTrashed = false,
                    )
                }
                else -> normalizedRow
            }
        }
        upsertAll(merged)
    }

    @Query("UPDATE local_media SET slimCheckPending = 1 WHERE mediaStoreId = :id AND scanGeneration = :generation")
    suspend fun deferSlimCheck(id: Long, generation: Long)

    @Query("UPDATE local_media SET sha1 = :sha1Lower WHERE mediaStoreId = :mediaStoreId")
    suspend fun updateSha1Exact(mediaStoreId: Long, sha1Lower: String)

    @Query(
        """
        UPDATE local_media
        SET sha1 = :sha1Lower
        WHERE mediaStoreId = :mediaStoreId
          AND isSlimThumbnail = 0 AND slimCheckPending = 0
          AND sizeBytes = :sizeBytes
          AND dateModifiedSec = :dateModifiedSec
        """,
    )
    suspend fun updateSha1IfUnchangedExact(
        mediaStoreId: Long,
        sizeBytes: Long,
        dateModifiedSec: Long,
        sha1Lower: String,
    )

    suspend fun updateSha1(mediaStoreId: Long, sha1: String) =
        updateSha1Exact(mediaStoreId, sha1.trim().lowercase())

    @Transaction
    suspend fun updateSha1Batch(updates: List<Pair<Long, String>>) {
        for ((id, sha1) in updates) {
            updateSha1Exact(id, sha1.trim().lowercase())
        }
    }

    @Transaction
    suspend fun updateSha1IfUnchangedBatch(updates: List<LocalSha1Update>) {
        for (u in updates) {
            updateSha1IfUnchangedExact(
                mediaStoreId = u.mediaStoreId,
                sizeBytes = u.sizeBytes,
                dateModifiedSec = u.dateModifiedSec,
                sha1Lower = u.sha1.trim().lowercase(),
            )
        }
    }

    @Query(
        """
        UPDATE local_media
        SET sizeBytes = :sizeBytes, dateModifiedSec = :dateModifiedSec, sha1 = :sha1Lower,
            scanGeneration = :scanGeneration
        WHERE mediaStoreId = :mediaStoreId
        """,
    )
    suspend fun updateFileDigestAndSizeExact(
        mediaStoreId: Long,
        sizeBytes: Long,
        dateModifiedSec: Long,
        sha1Lower: String,
        scanGeneration: Long,
    )

    suspend fun updateFileDigestAndSize(
        mediaStoreId: Long,
        sizeBytes: Long,
        dateModifiedSec: Long,
        sha1: String,
        scanGeneration: Long = System.currentTimeMillis(),
    ) = updateFileDigestAndSizeExact(
        mediaStoreId,
        sizeBytes,
        dateModifiedSec,
        sha1.trim().lowercase(),
        scanGeneration,
    )

    @Query(
        """
        UPDATE local_media
        SET isSlimThumbnail = 1, slimCheckPending = 0, isMotionPhoto = 0, microVideoOffset = NULL,
            sizeBytes = :sizeBytes, dateModifiedSec = :dateModifiedSec, sha1 = :originalSha1Lower,
            scanGeneration = :scanGeneration
        WHERE mediaStoreId = :mediaStoreId
        """,
    )
    suspend fun markSlimmedExact(
        mediaStoreId: Long,
        sizeBytes: Long,
        dateModifiedSec: Long,
        originalSha1Lower: String,
        scanGeneration: Long,
    )

    suspend fun markSlimmed(
        mediaStoreId: Long,
        sizeBytes: Long,
        dateModifiedSec: Long,
        originalSha1: String,
        scanGeneration: Long = System.currentTimeMillis(),
    ) = markSlimmedExact(
        mediaStoreId,
        sizeBytes,
        dateModifiedSec,
        originalSha1.trim().lowercase(),
        scanGeneration,
    )

    @Query("DELETE FROM local_media WHERE mediaStoreId IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM local_media WHERE scanGeneration < :currentGeneration")
    suspend fun deleteStale(currentGeneration: Long)

    @Query("UPDATE local_media SET isTrashed = 1 WHERE mediaStoreId IN (:ids)")
    suspend fun markTrashedByIds(ids: List<Long>)
}

@Dao
interface CloudMediaDao {

    @Query("SELECT * FROM cloud_media WHERE isInTrash = 0")
    suspend fun getAllActive(): List<CloudMediaEntity>

    @Query("SELECT * FROM cloud_media WHERE cloudFileId = :cloudFileId LIMIT 1")
    suspend fun getById(cloudFileId: String): CloudMediaEntity?

    @Query("SELECT * FROM cloud_media WHERE isInTrash = 0 AND sha1 = :sha1Lower")
    suspend fun getActiveBySha1Exact(sha1Lower: String): List<CloudMediaEntity>

    suspend fun getActiveBySha1(sha1: String): List<CloudMediaEntity> =
        getActiveBySha1Exact(sha1.trim().lowercase())

    @Query(
        """
        SELECT c.* FROM cloud_media c
        WHERE c.isInTrash = 0
          AND c.sizeBytes > :minSizeBytes
          AND LOWER(c.fileName) LIKE :escapedLowerPrefix || '%' ESCAPE '\'
        ORDER BY c.sizeBytes DESC
        """,
    )
    suspend fun getActiveLargerWithEscapedStemPrefix(
        escapedLowerPrefix: String,
        minSizeBytes: Long,
    ): List<CloudMediaEntity>

    @Query("SELECT * FROM cloud_media WHERE isInTrash = 0 AND LOWER(fileName) = LOWER(:fileName)")
    suspend fun getActiveByFileNameIgnoreCase(fileName: String): List<CloudMediaEntity>

    suspend fun getActiveLargerWithStemPrefix(stemPrefix: String, minSizeBytes: Long): List<CloudMediaEntity> {
        val escaped = stemPrefix
            .lowercase()
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        return getActiveLargerWithEscapedStemPrefix(escaped, minSizeBytes)
    }

    @Query("SELECT COUNT(*) FROM cloud_media WHERE isInTrash = 0")
    suspend fun countActive(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<CloudMediaEntity>)

    // Upload completion must not replace an entry created by a concurrent index refresh.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUploadedIfAbsent(item: CloudMediaEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: CloudMediaEntity)

    @Query("UPDATE cloud_media SET isInTrash = 1 WHERE cloudFileId IN (:ids)")
    suspend fun markTrashedByIds(ids: List<String>)

    @Query("UPDATE cloud_media SET cloudThumbFileId = :thumbFileId WHERE sha1 = :sha1Lower")
    suspend fun updateThumbForSha1Exact(sha1Lower: String, thumbFileId: String)

    suspend fun updateThumbForSha1(sha1: String, thumbFileId: String) =
        updateThumbForSha1Exact(sha1.trim().lowercase(), thumbFileId)

    @Query("DELETE FROM cloud_media WHERE syncGeneration < :currentGeneration")
    suspend fun deleteStale(currentGeneration: Long)

    @Query("DELETE FROM cloud_media")
    suspend fun deleteAll()

    @Query("DELETE FROM cloud_media")
    suspend fun clearAll()
}

@Dao
interface UnifiedMediaDao {

    @Query(
        """
        SELECT
            COUNT(*) AS allCount,
            COALESCE(SUM(CASE WHEN displayState = 'LOCAL_ONLY' THEN 1 ELSE 0 END), 0) AS localOnlyCount,
            COALESCE(SUM(CASE WHEN displayState = 'CLOUD_ONLY' THEN 1 ELSE 0 END), 0) AS cloudOnlyCount,
            COALESCE(SUM(CASE WHEN displayState = 'BOTH' THEN 1 ELSE 0 END), 0) AS bothCount,
            COALESCE(SUM(CASE WHEN displayState = 'BOTH' THEN sizeBytes ELSE 0 END), 0) AS releasableLocalBytes
        FROM unified_media
        WHERE (displayState != 'LOCAL_ONLY' OR isSlimThumbnail = 0)
        """,
    )
    fun observeCounts(): Flow<MediaCountsTuple>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE (displayState != 'LOCAL_ONLY' OR isSlimThumbnail = 0)
        ORDER BY takenTimeMs DESC, unifiedId DESC
        """,
    )
    fun observeAll(): Flow<List<UnifiedMediaEntity>>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE displayState = :displayState
          AND (displayState != 'LOCAL_ONLY' OR isSlimThumbnail = 0)
        ORDER BY takenTimeMs DESC, unifiedId DESC
        """,
    )
    fun observeByDisplayState(displayState: String): Flow<List<UnifiedMediaEntity>>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE bucketName = :bucketName
          AND (displayState != 'LOCAL_ONLY' OR isSlimThumbnail = 0)
        ORDER BY takenTimeMs DESC, unifiedId DESC
        """,
    )
    fun observeByBucket(bucketName: String): Flow<List<UnifiedMediaEntity>>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE bucketName = :bucketName AND displayState = :displayState
          AND (displayState != 'LOCAL_ONLY' OR isSlimThumbnail = 0)
        ORDER BY takenTimeMs DESC, unifiedId DESC
        """,
    )
    fun observeByBucketAndDisplayState(
        bucketName: String,
        displayState: String,
    ): Flow<List<UnifiedMediaEntity>>

    @Query("SELECT * FROM unified_media WHERE unifiedId = :unifiedId LIMIT 1")
    suspend fun getById(unifiedId: String): UnifiedMediaEntity?

    @Query("SELECT * FROM unified_media WHERE unifiedId IN (:unifiedIds)")
    suspend fun getByIds(unifiedIds: List<String>): List<UnifiedMediaEntity>

    @Query("SELECT * FROM unified_media")
    suspend fun getAllSnapshot(): List<UnifiedMediaEntity>

    // HARD SAFETY INVARIANT: Never return `isSlimThumbnail = 1` records for AutoBackup!
    @Query(
        """
        SELECT * FROM unified_media
        WHERE displayState = 'LOCAL_ONLY' AND isSlimThumbnail = 0 AND bucketName IN (:buckets)
        ORDER BY takenTimeMs DESC
        """,
    )
    suspend fun getLocalOnlyByBuckets(buckets: List<String>): List<UnifiedMediaEntity>

    // Smart Space Reclaim queries
    @Query(
        """
        SELECT * FROM unified_media
        WHERE displayState = 'BOTH' AND mediaKind = 'VIDEO'
        ORDER BY sizeBytes DESC, takenTimeMs ASC
        LIMIT :limit
        """,
    )
    suspend fun getReleasableVideos(limit: Int): List<UnifiedMediaEntity>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE displayState = 'BOTH' AND mediaKind = 'VIDEO' AND bucketName = :bucketName
        ORDER BY sizeBytes DESC, takenTimeMs ASC
        LIMIT :limit
        """,
    )
    suspend fun getReleasableVideosByBucket(bucketName: String, limit: Int): List<UnifiedMediaEntity>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE displayState = 'BOTH' AND takenTimeMs <= :cutoffTimeMs
        ORDER BY sizeBytes DESC, takenTimeMs ASC
        LIMIT :limit
        """,
    )
    suspend fun getReleasableOlderThan(cutoffTimeMs: Long, limit: Int): List<UnifiedMediaEntity>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE displayState = 'BOTH' AND bucketName = :bucketName AND takenTimeMs <= :cutoffTimeMs
        ORDER BY sizeBytes DESC, takenTimeMs ASC
        LIMIT :limit
        """,
    )
    suspend fun getReleasableOlderThanByBucket(
        bucketName: String,
        cutoffTimeMs: Long,
        limit: Int,
    ): List<UnifiedMediaEntity>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE displayState = 'BOTH' AND bucketName = :bucketName
        ORDER BY sizeBytes DESC, takenTimeMs ASC
        LIMIT :limit
        """,
    )
    suspend fun getReleasableByBucket(bucketName: String, limit: Int): List<UnifiedMediaEntity>

    @Query(
        """
        SELECT * FROM unified_media
        WHERE displayState = 'BOTH'
        ORDER BY sizeBytes DESC, takenTimeMs ASC
        LIMIT :limit
        """,
    )
    suspend fun getReleasableLargest(limit: Int): List<UnifiedMediaEntity>

    @Query("UPDATE unified_media SET syncStatus = :syncStatus, lastError = :lastError WHERE unifiedId = :unifiedId")
    suspend fun updateSyncStatus(unifiedId: String, syncStatus: String, lastError: String?)

    @Query("UPDATE unified_media SET syncStatus = :syncStatus, lastError = :lastError WHERE unifiedId IN (:unifiedIds)")
    suspend fun updateSyncStatusBatch(unifiedIds: List<String>, syncStatus: String, lastError: String?)

    @Query("UPDATE unified_media SET syncStatus = 'IDLE', lastError = NULL WHERE syncStatus LIKE 'DELETING_%'")
    suspend fun resetStuckDeletingStatuses()

    @Query("DELETE FROM unified_media")
    suspend fun deleteAll()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<UnifiedMediaEntity>)

    @Transaction
    suspend fun replaceAll(items: List<UnifiedMediaEntity>) {
        deleteAll()
        if (items.isNotEmpty()) {
            upsertAll(items)
        }
    }
}

@Dao
interface PendingOperationDao {

    @Query("SELECT COUNT(*) FROM pending_operations WHERE state NOT IN ('COMPLETED', 'ABORTED')")
    fun observeActiveCount(): Flow<Int>

    @Query(
        """
        SELECT * FROM pending_operations
        WHERE state IN ('PENDING', 'FAILED')
           OR (state = 'IN_PROGRESS' AND updatedAtMs < :staleInProgressCutoffMs)
        ORDER BY updatedAtMs ASC
        """,
    )
    suspend fun getRetryable(staleInProgressCutoffMs: Long): List<PendingOperationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(op: PendingOperationEntity): Long

    @Query("UPDATE pending_operations SET state = :state, retryCount = :retryCount, updatedAtMs = :updatedAtMs WHERE opId = :opId")
    suspend fun updateState(opId: Long, state: String, retryCount: Int, updatedAtMs: Long)

    @Query(
        """
        UPDATE pending_operations
        SET payloadJson = :payloadJson, state = :state, retryCount = :retryCount, updatedAtMs = :updatedAtMs
        WHERE opId = :opId
        """,
    )
    suspend fun updatePayloadAndState(
        opId: Long,
        payloadJson: String,
        state: String,
        retryCount: Int,
        updatedAtMs: Long,
    )

    @Query("DELETE FROM pending_operations WHERE opId = :opId")
    suspend fun deleteById(opId: Long)

    @Query("DELETE FROM pending_operations")
    suspend fun deleteAll()
}

@Dao
interface UploadExclusionDao {

    @Query("SELECT * FROM upload_exclusion_list ORDER BY createdAtMs DESC")
    fun observeAll(): Flow<List<UploadExclusionEntity>>

    @Query("SELECT sha1 FROM upload_exclusion_list")
    suspend fun getAllSha1s(): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM upload_exclusion_list WHERE sha1 = :sha1Lower)")
    suspend fun containsExact(sha1Lower: String): Boolean

    suspend fun contains(sha1: String): Boolean =
        containsExact(sha1.trim().lowercase())

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: UploadExclusionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<UploadExclusionEntity>)

    @Query("DELETE FROM upload_exclusion_list WHERE sha1 = :sha1Lower")
    suspend fun deleteBySha1Exact(sha1Lower: String)

    suspend fun deleteBySha1(sha1: String) =
        deleteBySha1Exact(sha1.trim().lowercase())

    @Query("DELETE FROM upload_exclusion_list")
    suspend fun deleteAll()
}
