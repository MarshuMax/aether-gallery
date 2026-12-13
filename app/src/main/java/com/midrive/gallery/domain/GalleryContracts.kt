package com.midrive.gallery.domain

import android.content.IntentSender
import com.midrive.core.micloud.model.CloudQuota
import com.midrive.core.micloud.model.CloudTrashItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class MediaKind {
    PHOTO,
    VIDEO,
}

enum class DisplayState {
    LOCAL_ONLY,
    CLOUD_ONLY,
    BOTH,
}

enum class DisplayFilter(val label: String) {
    ALL("全部"),
    BOTH("可释放"),
    LOCAL_ONLY("仅本地"),
    CLOUD_ONLY("仅云端"),
}

enum class SyncStatus {
    IDLE,
    HASHING,
    QUEUED_UPLOAD,
    UPLOADING,
    QUEUED_DOWNLOAD,
    DOWNLOADING,
    DELETING_LOCAL,
    DELETING_CLOUD,
    DELETING_BOTH,
    CONFLICT,
    FAILED,
}

enum class DeleteMode {
    LOCAL_ONLY,
    CLOUD_ONLY,
    BOTH,
}

enum class DeleteProgressPhase {
    VERIFYING_CLOUD,
    RELEASING_LOCAL,
    DELETING_CLOUD,
    FINALIZING,
}

data class DeleteProgressSnapshot(
    val phase: DeleteProgressPhase,
    val completed: Int,
    val total: Int,
    val freedBytes: Long = 0L,
    val currentFileName: String? = null,
)

data class UnifiedMediaItem(
    val unifiedId: String,
    val primaryLocalId: Long?,
    val localContentUri: String?,
    val localCount: Int,
    val primaryCloudId: String?,
    val cloudThumbFileId: String?,
    val cloudThumbUrl: String? = null,
    val cloudCount: Int,
    val displayState: DisplayState,
    val syncStatus: SyncStatus,
    val takenTimeMs: Long,
    val dayBucket: Int, // yyyyMMdd
    val displayName: String,
    val bucketName: String,
    val sizeBytes: Long,
    val mediaKind: MediaKind,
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

data class MediaCounts(
    val allCount: Int = 0,
    val localOnlyCount: Int = 0,
    val cloudOnlyCount: Int = 0,
    val bothCount: Int = 0,
    val releasableLocalBytes: Long = 0L,
) {
    val totalLocalCount: Int get() = localOnlyCount + bothCount
    val totalCloudCount: Int get() = cloudOnlyCount + bothCount
}

data class DeletePlan(
    val items: List<UnifiedMediaItem>,
    val localOnlyCount: Int,
    val cloudOnlyCount: Int,
    val bothCount: Int,
    val releasableLocalBytes: Long,
    val releasableCloudBytes: Long,
) {
    val totalCount: Int get() = items.size
    val canDeleteLocalOnly: Boolean get() = localOnlyCount > 0 || bothCount > 0
    val canDeleteCloudOnly: Boolean get() = cloudOnlyCount > 0 || bothCount > 0
    val canDeleteBoth: Boolean get() = bothCount > 0 || (localOnlyCount > 0 && cloudOnlyCount > 0)
    val hasUnbackedLocalItems: Boolean get() = localOnlyCount > 0
    val hasUnbackedCloudOnlyItems: Boolean get() = cloudOnlyCount > 0
}

/** Shared by the sheet and coordinator. Permission alone never grants consent. */
enum class LocalDeleteRoute { TRASH, DIRECT, BLOCKED }

fun localDeleteRoute(
    gallery: Boolean,
    hasSynced: Boolean,
    hasUnbacked: Boolean,
    supportsTrash: Boolean,
    directEnabled: Boolean,
    allFiles: Boolean,
): LocalDeleteRoute = when {
    !supportsTrash -> LocalDeleteRoute.BLOCKED
    !hasSynced -> LocalDeleteRoute.TRASH
    gallery && (!directEnabled || !allFiles) -> LocalDeleteRoute.BLOCKED
    directEnabled && allFiles && (gallery || !hasUnbacked) -> LocalDeleteRoute.DIRECT
    else -> LocalDeleteRoute.TRASH
}

/** Android trash can propagate deletions through Xiaomi Gallery, even when using Drive. */
fun permitsProtectedDeletion(
    protectionEnabled: Boolean,
    mode: DeleteMode,
    route: LocalDeleteRoute,
    hasUnbacked: Boolean,
): Boolean = !protectionEnabled || (mode == DeleteMode.LOCAL_ONLY && route == LocalDeleteRoute.DIRECT && !hasUnbacked)

sealed class DeleteExecutionResult {
    data class Completed(
        val mode: DeleteMode,
        val succeededCount: Int,
        val skippedCount: Int,
        val failedReasons: List<String> = emptyList(),
        val usedNativeCloudRelease: Boolean = false,
        val freedBytes: Long = 0L,
        val cancelledRemainingCount: Int = 0,
        val hadUnbackedCloudOnly: Boolean = false,
        val directlyDeleted: Boolean = false,
    ) : DeleteExecutionResult()

    /**
     * When running in default Android Scoped Storage mode without MANAGE_EXTERNAL_STORAGE,
     * Android requires user confirmation via IntentSender (MediaStore.createTrashRequest).
     * After user approves in Activity, call [GalleryRepositoryApi.continueAfterLocalApproval].
     */
    data class NeedsLocalPermission(
        val pendingBatchId: String,
        val intentSender: IntentSender,
        val count: Int,
    ) : DeleteExecutionResult()

    data class Blocked(val reason: String) : DeleteExecutionResult()
}

data class SyncProgressSnapshot(
    val isScanningLocal: Boolean = false,
    val scannedLocalCount: Int = 0,
    val isHashing: Boolean = false,
    val hashedCount: Int = 0,
    val totalLocalToHash: Int = 0,
    val isSyncingCloudIndex: Boolean = false,
    val syncedCloudCount: Int = 0,
    val isBackfillingCloud: Boolean = false,
    val cloudBackfillTotalEstimate: Int = 0,
    val isUploading: Boolean = false,
    val currentUploadFileName: String? = null,
    val currentUploadProgress: Float = 0f,
    val currentUploadBytes: Long = 0L,
    val currentUploadTotalBytes: Long = 0L,
    val uploadCompletedInBatch: Int = 0,
    val uploadTotalInBatch: Int = 0,
    val uploadedInSession: Int = 0,
    val pendingUploadCount: Int = 0,
    val isDownloading: Boolean = false,
    val currentDownloadFileName: String? = null,
    val currentDownloadProgress: Float = 0f,
    val currentDownloadBytes: Long = 0L,
    val currentDownloadTotalBytes: Long = 0L,
    val lastSyncTimeMs: Long? = null,
    val lastError: String? = null,
)

data class AppSettings(
    val cloudEngineMode: com.midrive.core.micloud.model.CloudEngineMode =
        com.midrive.core.micloud.model.CloudEngineMode.XIAOMI_GALLERY,
    val autoBackupEnabled: Boolean = false,
    val wifiOnlyBackup: Boolean = true,
    val backupRootFolderName: String = "PhotoVault",
    val selectedBackupBuckets: Set<String> = setOf("Camera"),
    val useDirectDeleteIfGranted: Boolean = false,
    // Temporary unlock is in memory only. A new process always starts protected.
    val protectCloudOriginals: Boolean = true,
    val gridColumnCount: Int = 4,
    val hyperOsConflictWarningDismissed: Boolean = false,
    val autoCheckUpdateEnabled: Boolean = true,
)

data class AccountUiState(
    val isLoggedIn: Boolean = false,
    val userId: String? = null,
    val hasLongLivedPassToken: Boolean = false,
    val quota: CloudQuota? = null,
    val e2eeWarning: Boolean = false,
    val sessionExpired: Boolean = false,
)

data class UploadExclusionEntry(
    val sha1: String,
    val displayName: String,
    val reason: String,
    val createdAtMs: Long,
)

data class AlbumSummary(
    val bucketName: String,
    val totalCount: Int,
    val localCount: Int,
    val cloudCount: Int,
    val coverItem: UnifiedMediaItem?,
    val isBackupSelected: Boolean,
    val bothCount: Int = 0,
    val releasableLocalBytes: Long = 0L,
)

/** Clean UI-facing repository contract implemented by Data layer and consumed by UI layer. */
interface GalleryRepositoryApi {
    val accountState: StateFlow<AccountUiState>
    val syncProgress: StateFlow<SyncProgressSnapshot>
    val deleteProgress: StateFlow<DeleteProgressSnapshot?>
    val settings: StateFlow<AppSettings>

    fun observeMediaCounts(): Flow<MediaCounts>
    fun observeTimelineItems(filter: DisplayFilter): Flow<List<UnifiedMediaItem>>
    fun observeAlbumSummaries(): Flow<List<AlbumSummary>>
    fun observeAlbumItems(bucketName: String, filter: DisplayFilter): Flow<List<UnifiedMediaItem>>
    fun observeExclusionList(): Flow<List<UploadExclusionEntry>>
    fun observePendingOperationCount(): Flow<Int>

    suspend fun getItemById(unifiedId: String): UnifiedMediaItem?

    // Auth
    suspend fun loginWithCookies(
        userId: String,
        serviceToken: String,
        passToken: String?,
        slh: String? = null,
        ph: String? = null,
    ): Result<AccountUiState>

    suspend fun requestSmsCode(phone11: String): Result<Int>
    suspend fun verifySmsLogin(phone11: String, code: String): Result<AccountUiState>
    suspend fun startQrLogin(): Result<Pair<String, suspend () -> Result<AccountUiState>>>
    suspend fun refreshQuota(): Result<CloudQuota>
    suspend fun logout()

    // Dual Engine
    suspend fun switchCloudEngine(mode: com.midrive.core.micloud.model.CloudEngineMode)

    // Scan / Sync / Backup
    suspend fun triggerFullRefresh(includeCloud: Boolean = true, forceCloudSync: Boolean = true)
    suspend fun backupSelectedItems(unifiedIds: List<String>): Result<Int>
    suspend fun backupPendingCandidatesNow(): Result<Int>
    suspend fun downloadCloudItemToLocal(unifiedId: String): Result<String>
    fun enqueueAutoBackupNow()

    // Safe 3-way Delete & Smart Space Reclaim
    fun buildDeletePlan(items: List<UnifiedMediaItem>): DeletePlan
    suspend fun executeDelete(
        items: List<UnifiedMediaItem>,
        mode: DeleteMode,
        directReleaseConfirmed: Boolean = false,
    ): DeleteExecutionResult
    fun cancelActiveDelete()
    suspend fun continueAfterLocalApproval(pendingBatchId: String, approved: Boolean): DeleteExecutionResult
    suspend fun clearPendingCloudDeletes()

    suspend fun queryReclaimableItems(
        videosOnly: Boolean = false,
        olderThanDays: Int? = null,
        bucketName: String? = null,
        limit: Int = 500,
    ): List<UnifiedMediaItem>

    // Exclusion list
    suspend fun removeFromExclusionList(sha1: String)

    // Cloud Trash
    suspend fun listCloudTrash(cursor: String? = null): Result<Pair<List<CloudTrashItem>, String?>>
    suspend fun restoreCloudTrash(trashItemId: String): Result<Unit>
    suspend fun purgeCloudTrash(trashItemId: String): Result<Unit>

    // Media streaming & thumbnails
    suspend fun resolveCloudVideoUrl(cloudFileId: String): Result<com.midrive.core.micloud.model.CloudDownloadSpec>
    suspend fun clearThumbnailCache(): Long

    // Settings
    suspend fun updateSettings(transform: (AppSettings) -> AppSettings)
}

/**
 * Unified Coil model passed by UI components to load either local MediaStore content
 * or a cloud-only item (preferring 20-30 KB thumbnail, never auto-downloading full original unless requested).
 */
data class CloudThumbModel(
    val unifiedId: String,
    val localContentUri: String?,
    val cloudThumbFileId: String?,
    val cloudThumbUrl: String? = null,
    val cloudFileId: String?,
    val sha1: String?,
    val isVideo: Boolean = false,
    val preferFullResolution: Boolean = false,
)

/** On-demand EXIF/video GPS reverse-geocoding cache for timeline date headers & scrubber. */
interface DayLocationResolverApi {
    val locationsByDay: StateFlow<Map<Int, String>>
    fun getCachedLocation(dayBucket: Int): String?
    fun requestLocationForDay(dayBucket: Int, items: List<UnifiedMediaItem>)
}

/** Shared container contract exposed by MiDriveGalleryApp so UI depends only on abstractions. */
interface AppContainerApi {
    val repository: GalleryRepositoryApi
    val imageLoader: coil.ImageLoader
    val locationResolver: DayLocationResolverApi
    val updateManager: AppUpdateManagerApi
    fun createCloudMediaDataSourceFactory(): androidx.media3.datasource.DataSource.Factory
}
