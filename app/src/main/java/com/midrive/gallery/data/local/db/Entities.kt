package com.midrive.gallery.data.local.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.SyncStatus
import com.midrive.gallery.domain.UnifiedMediaItem
import com.midrive.gallery.domain.UploadExclusionEntry

@Entity(
    tableName = "local_media",
    indices = [
        Index(value = ["sha1"]),
        Index(value = ["bucketName"]),
        Index(value = ["scanGeneration"]),
    ],
)
data class LocalMediaEntity(
    @PrimaryKey val mediaStoreId: Long,
    val contentUri: String,
    val bucketId: String,
    val bucketName: String,
    val relativePath: String,
    val displayName: String,
    val mimeType: String,
    val mediaKind: String,
    val sizeBytes: Long,
    val dateTakenMs: Long,
    val dateModifiedSec: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val sha1: String?,
    val isMotionPhoto: Boolean,
    val microVideoOffset: Long?,
    val isTrashed: Boolean,
    val scanGeneration: Long,
    val isSlimThumbnail: Boolean = false,
    @ColumnInfo(defaultValue = "0") val slimCheckPending: Boolean = false,
    @ColumnInfo(defaultValue = "0") val mediaGeneration: Long = 0L,
)

@Entity(
    tableName = "cloud_media",
    indices = [
        Index(value = ["sha1"]),
        Index(value = ["bucketName"]),
        Index(value = ["syncGeneration"]),
        Index(value = ["isInTrash"]),
    ],
)
data class CloudMediaEntity(
    @PrimaryKey val cloudFileId: String,
    val parentFolderId: String,
    val bucketName: String,
    val cloudPath: String,
    val fileName: String,
    val mimeType: String,
    val mediaKind: String,
    val sizeBytes: Long,
    val sha1: String?,
    val createTimeMs: Long,
    val modifyTimeMs: Long,
    val takenTimeMs: Long,
    val cloudThumbFileId: String?,
    val cloudThumbUrl: String? = null,
    val isInTrash: Boolean,
    val syncGeneration: Long,
)

@Entity(
    tableName = "unified_media",
    indices = [
        Index(value = ["takenTimeMs"], orders = [Index.Order.DESC]),
        Index(value = ["displayState", "takenTimeMs"], orders = [Index.Order.ASC, Index.Order.DESC]),
        Index(value = ["bucketName", "takenTimeMs"], orders = [Index.Order.ASC, Index.Order.DESC]),
        Index(
            value = ["bucketName", "displayState", "takenTimeMs"],
            orders = [Index.Order.ASC, Index.Order.ASC, Index.Order.DESC],
        ),
        Index(value = ["sha1"]),
    ],
)
data class UnifiedMediaEntity(
    @PrimaryKey val unifiedId: String,
    val primaryLocalId: Long?,
    val localContentUri: String?,
    val localCount: Int,
    val primaryCloudId: String?,
    val cloudThumbFileId: String?,
    val cloudThumbUrl: String? = null,
    val cloudCount: Int,
    val displayState: String,
    val syncStatus: String,
    val takenTimeMs: Long,
    val dayBucket: Int,
    val displayName: String,
    val bucketName: String,
    val sizeBytes: Long,
    val mediaKind: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val sha1: String?,
    val isMotionPhoto: Boolean,
    val microVideoOffset: Long?,
    val lastError: String?,
    val isSlimThumbnail: Boolean = false,
)

@Entity(
    tableName = "pending_operations",
    indices = [
        Index(value = ["state"]),
        Index(value = ["unifiedId"]),
    ],
)
data class PendingOperationEntity(
    @PrimaryKey(autoGenerate = true) val opId: Long = 0L,
    val unifiedId: String,
    val opType: String,
    val state: String,
    val payloadJson: String,
    val retryCount: Int = 0,
    val updatedAtMs: Long,
)

@Entity(tableName = "upload_exclusion_list")
data class UploadExclusionEntity(
    @PrimaryKey val sha1: String,
    val displayName: String,
    val reason: String,
    val createdAtMs: Long,
)

private fun parseDisplayStateFast(raw: String): DisplayState = when (raw) {
    "BOTH" -> DisplayState.BOTH
    "CLOUD_ONLY" -> DisplayState.CLOUD_ONLY
    "LOCAL_ONLY" -> DisplayState.LOCAL_ONLY
    else -> DisplayState.LOCAL_ONLY
}

private fun parseSyncStatusFast(raw: String): SyncStatus = when (raw) {
    "IDLE" -> SyncStatus.IDLE
    "HASHING" -> SyncStatus.HASHING
    "QUEUED_UPLOAD" -> SyncStatus.QUEUED_UPLOAD
    "UPLOADING" -> SyncStatus.UPLOADING
    "QUEUED_DOWNLOAD" -> SyncStatus.QUEUED_DOWNLOAD
    "DOWNLOADING" -> SyncStatus.DOWNLOADING
    "DELETING_LOCAL" -> SyncStatus.DELETING_LOCAL
    "DELETING_CLOUD" -> SyncStatus.DELETING_CLOUD
    "DELETING_BOTH" -> SyncStatus.DELETING_BOTH
    "CONFLICT" -> SyncStatus.CONFLICT
    "FAILED" -> SyncStatus.FAILED
    else -> SyncStatus.IDLE
}

private fun parseMediaKindFast(raw: String): MediaKind = when (raw) {
    "VIDEO" -> MediaKind.VIDEO
    else -> MediaKind.PHOTO
}

fun UnifiedMediaEntity.toDomain(): UnifiedMediaItem = UnifiedMediaItem(
    unifiedId = unifiedId,
    primaryLocalId = primaryLocalId,
    localContentUri = localContentUri,
    localCount = localCount,
    primaryCloudId = primaryCloudId,
    cloudThumbFileId = cloudThumbFileId,
    cloudThumbUrl = cloudThumbUrl,
    cloudCount = cloudCount,
    displayState = parseDisplayStateFast(displayState),
    syncStatus = parseSyncStatusFast(syncStatus),
    takenTimeMs = takenTimeMs,
    dayBucket = dayBucket,
    displayName = displayName,
    bucketName = bucketName,
    sizeBytes = sizeBytes,
    mediaKind = parseMediaKindFast(mediaKind),
    mimeType = mimeType,
    width = width,
    height = height,
    durationMs = durationMs,
    sha1 = sha1,
    isMotionPhoto = isMotionPhoto,
    microVideoOffset = microVideoOffset,
    lastError = lastError,
    isSlimThumbnail = isSlimThumbnail,
)

fun UploadExclusionEntity.toDomain(): UploadExclusionEntry = UploadExclusionEntry(
    sha1 = sha1,
    displayName = displayName,
    reason = reason,
    createdAtMs = createdAtMs,
)
