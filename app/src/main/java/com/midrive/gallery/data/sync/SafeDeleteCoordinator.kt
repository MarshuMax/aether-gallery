package com.midrive.gallery.data.sync

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.drive.MiKssDownloader
import com.midrive.gallery.domain.LocalDeleteRoute
import com.midrive.gallery.domain.localDeleteRoute
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import com.midrive.core.micloud.model.CloudDeleteTarget
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudRecordType
import com.midrive.gallery.data.local.db.AppDatabase
import com.midrive.gallery.data.local.db.CloudMediaEntity
import com.midrive.gallery.data.local.db.LocalMediaEntity
import com.midrive.gallery.data.local.db.PendingOperationEntity
import com.midrive.gallery.data.local.db.UploadExclusionEntity
import com.midrive.gallery.data.media.LocalSlimmer
import com.midrive.gallery.data.settings.SettingsStore
import com.midrive.gallery.domain.DeleteExecutionResult
import com.midrive.gallery.domain.DeleteMode
import com.midrive.gallery.domain.DeletePlan
import com.midrive.gallery.domain.DeleteProgressPhase
import com.midrive.gallery.domain.DeleteProgressSnapshot
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.SyncStatus
import com.midrive.gallery.domain.UnifiedMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Pure delete plan calculator (JVM-testable without Android dependencies). */
object DeletePlanBuilder {
    fun buildDeletePlan(items: List<UnifiedMediaItem>): DeletePlan {
        val uniqueItems = items.distinctBy { it.unifiedId }
        var localOnlyCount = 0
        var cloudOnlyCount = 0
        var bothCount = 0
        var releasableLocalBytes = 0L
        var releasableCloudBytes = 0L

        for (item in uniqueItems) {
            val bytes = item.sizeBytes.coerceAtLeast(0L)
            when (item.displayState) {
                DisplayState.LOCAL_ONLY -> {
                    if (!item.isSlimThumbnail) {
                        localOnlyCount++
                        releasableLocalBytes += bytes
                    }
                }
                DisplayState.CLOUD_ONLY -> {
                    cloudOnlyCount++
                    releasableCloudBytes += bytes
                }
                DisplayState.BOTH -> {
                    bothCount++
                    releasableLocalBytes += bytes
                    releasableCloudBytes += bytes
                }
            }
        }

        return DeletePlan(
            items = uniqueItems,
            localOnlyCount = localOnlyCount,
            cloudOnlyCount = cloudOnlyCount,
            bothCount = bothCount,
            releasableLocalBytes = releasableLocalBytes,
            releasableCloudBytes = releasableCloudBytes,
        )
    }
}

/**
 * Coordinates local, cloud and combined deletion.
 * - Verify current cloud bytes or a trusted live fingerprint before each direct release.
 * - Mandatory on-disk TOCTOU stat/SHA-1 verification before zero-trash POSIX release.
 * - Chunked DB checkpoints + single batched `MediaScannerConnection.scanFile` + zero per-file `read_dir`.
 * - Live [deleteProgress] StateFlow and cooperative [cancelActiveDelete] mid-batch cancellation.
 * - Preserved-folder protection (never destroys `云翼本地保留` or unrelated duplicate copies).
 * - Streaming SHA-1 verification during `CLOUD_ONLY` local safety copy (blocks silent GPS redaction).
 * - Session- and engine-scoped Outbox (`pending_operations`) with stale `IN_PROGRESS` recovery & payload shrinking.
 */
class SafeDeleteCoordinator(
    private val verifier: MiKssDownloader,
    private val context: Context,
    private val db: AppDatabase,
    private val cloudProvider: CloudStorageProvider,
    private val settingsStore: SettingsStore,
    private val reconciler: UnifiedReconciler,
) {
    private val contentResolver = context.applicationContext.contentResolver
    private val json = Json { ignoreUnknownKeys = true }
    private val pendingBatches = ConcurrentHashMap<String, PendingDeleteBatch>()

    private val _deleteProgress = MutableStateFlow<DeleteProgressSnapshot?>(null)
    val deleteProgress: StateFlow<DeleteProgressSnapshot?> = _deleteProgress.asStateFlow()

    private val coordinatorMutex = kotlinx.coroutines.sync.Mutex()
    private val activeDeleteFlag = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val outboxAbortFlag = AtomicBoolean(false)

    val isDeleteActive: Boolean
        get() = activeDeleteFlag.get()

    fun cancelActiveDelete() {
        cancelRequested.set(true)
    }

    private data class PendingDeleteBatch(
        val mode: DeleteMode,
        val engineMode: CloudEngineMode,
        val owner: String?,
        val currentLocalChunk: List<LocalMediaEntity>,
        val remainingLocalChunks: List<List<LocalMediaEntity>>,
        val cloudEntitiesAfterLocalApproval: List<CloudMediaEntity>,
        val cloudUnifiedIdsByFileId: Map<String, String>,
        val alreadySucceededUnifiedCount: Int,
        val localUnifiedIdsByMediaId: Map<Long, String>,
        val countedUnifiedIds: MutableSet<String>,
        val skippedCount: Int,
        val failedReasons: MutableList<String>,
        val affectedUnifiedIds: List<String>,
        val usedNativeCloudRelease: Boolean = false,
        val accumulatedFreedBytes: Long = 0L,
    )

    @Serializable
    private data class PreservedCopyRef(
        val uri: String,
        val sizeBytes: Long,
        val sha1: String? = null,
    )

    @Serializable
    private data class PendingCloudDeletePayload(
        val targets: List<PendingCloudTarget>,
        val engineMode: String? = null,
        val owner: String? = null,
        val preservedCopyByCloudId: Map<String, PreservedCopyRef> = emptyMap(),
        val deleteMode: String? = null,
        val localAlreadyDeleted: Boolean = false,
    )

    @Serializable
    private data class PendingCloudTarget(
        val id: String,
        val wireType: String,
    )

    private fun currentOwner(): String? {
        val userId = cloudProvider.currentSession()?.userId?.takeIf { it.isNotBlank() } ?: return null
        return settingsStore.sessionScope(userId)
    }

    fun buildDeletePlan(items: List<UnifiedMediaItem>): DeletePlan =
        DeletePlanBuilder.buildDeletePlan(items)

    suspend fun clearPendingCloudDeletes() = withContext(Dispatchers.IO) {
        outboxAbortFlag.set(true)
        coordinatorMutex.withLock {
            db.pendingOperationDao().deleteAll()
        }
    }

    suspend fun clearPendingBatchesForSessionChange() = withContext(Dispatchers.IO) {
        cancelRequested.set(true)
        outboxAbortFlag.set(true)
        coordinatorMutex.withLock {
            val staleIds = pendingBatches.values.flatMap { it.affectedUnifiedIds }
            pendingBatches.clear()
            if (staleIds.isNotEmpty()) {
                resetSyncStatuses(staleIds)
            }
            db.unifiedMediaDao().resetStuckDeletingStatuses()
        }
    }

    suspend fun executeDelete(
        items: List<UnifiedMediaItem>,
        mode: DeleteMode,
        directReleaseConfirmed: Boolean = false,
    ): DeleteExecutionResult = withContext(Dispatchers.IO) {
        val uniqueItems = items.distinctBy { it.unifiedId }
        if (uniqueItems.isEmpty()) {
            return@withContext DeleteExecutionResult.Completed(mode, 0, 0)
        }

        val initialOwner = currentOwner()
        val initialEngine = cloudProvider.engineMode
        coordinatorMutex.withLock {
            if (initialOwner != currentOwner() || initialEngine != cloudProvider.engineMode) {
                return@withLock DeleteExecutionResult.Blocked("账号或云端引擎已切换，请重新选择")
            }
            if (mode != DeleteMode.CLOUD_ONLY && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                return@withLock DeleteExecutionResult.Blocked("当前系统不支持回收站确认，已停用本地删除")
            }
            cancelRequested.set(false)
            activeDeleteFlag.set(true)
            try {
                when (mode) {
                    DeleteMode.LOCAL_ONLY -> executeLocalOnlyDelete(uniqueItems, directReleaseConfirmed)
                    DeleteMode.CLOUD_ONLY -> executeCloudOnlyDelete(uniqueItems)
                    DeleteMode.BOTH -> executeBothDelete(uniqueItems)
                }
            } finally {
                activeDeleteFlag.set(false)
                cancelRequested.set(false)
                _deleteProgress.value = null
            }
        }
    }

    suspend fun continueAfterLocalApproval(
        pendingBatchId: String,
        approved: Boolean,
    ): DeleteExecutionResult = withContext(Dispatchers.IO) {
        coordinatorMutex.withLock {
            val batch = pendingBatches.remove(pendingBatchId)
            if (batch == null) {
                // Process may have restarted while Android Trash dialog was open; clear any stranded DELETING_* rows.
                runCatching {
                    db.unifiedMediaDao().resetStuckDeletingStatuses()
                    reconciler.reconcile()
                }
                return@withLock DeleteExecutionResult.Blocked("待确认的本地操作批次已失效，状态已自动恢复，请重新确认")
            }

            if (batch.engineMode != cloudProvider.engineMode || batch.owner != currentOwner()) {
                resetSyncStatuses(batch.affectedUnifiedIds)
                reconciler.reconcile()
                return@withLock DeleteExecutionResult.Blocked("账号或云端引擎已切换，已中止旧批次")
            }

            cancelRequested.set(false)
            activeDeleteFlag.set(true)
            try {
                if (!approved) {
                    resetSyncStatuses(batch.affectedUnifiedIds)
                    if (batch.alreadySucceededUnifiedCount > 0) {
                        reconciler.reconcile()
                        val reasons = batch.failedReasons.toMutableList().apply { add("后续批次已被用户取消") }
                        return@withLock DeleteExecutionResult.Completed(
                            mode = batch.mode,
                            succeededCount = batch.alreadySucceededUnifiedCount,
                            skippedCount = batch.skippedCount,
                            failedReasons = reasons,
                            usedNativeCloudRelease = batch.usedNativeCloudRelease,
                            freedBytes = batch.accumulatedFreedBytes,
                        )
                }
                return@withLock DeleteExecutionResult.Blocked(
                    "已取消本地删除，文件未被修改",
                )
            }

            // User approved Android's system Trash request for currentLocalChunk.
            val deletedLocalIds = batch.currentLocalChunk.map { it.mediaStoreId }
            val chunkFreed = batch.currentLocalChunk.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            val totalFreed = batch.accumulatedFreedBytes + chunkFreed
            deleteLocalRowsChunked(deletedLocalIds)
            for (id in deletedLocalIds) {
                batch.localUnifiedIdsByMediaId[id]?.let { batch.countedUnifiedIds.add(it) }
            }

            // If >200 local items were selected, continue prompting next chunk.
            if (batch.remainingLocalChunks.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val nextChunk = batch.remainingLocalChunks.first()
                val rest = batch.remainingLocalChunks.drop(1)
                val nextUris = nextChunk.map { Uri.parse(it.contentUri) }
                val nextPendingIntent = MediaStore.createTrashRequest(contentResolver, nextUris, true)
                val nextBatchId = UUID.randomUUID().toString()
                pendingBatches[nextBatchId] = batch.copy(
                    currentLocalChunk = nextChunk,
                    remainingLocalChunks = rest,
                    alreadySucceededUnifiedCount = batch.countedUnifiedIds.size,
                    accumulatedFreedBytes = totalFreed,
                )
                return@withLock DeleteExecutionResult.NeedsLocalPermission(
                    pendingBatchId = nextBatchId,
                    intentSender = nextPendingIntent.intentSender,
                    count = nextUris.size,
                )
            }

            // All local chunks are now deleted. If BOTH mode, execute Step B (cloud soft-delete via Outbox).
            if (batch.mode == DeleteMode.BOTH && batch.cloudEntitiesAfterLocalApproval.isNotEmpty()) {
                _deleteProgress.value = DeleteProgressSnapshot(
                    phase = DeleteProgressPhase.DELETING_CLOUD,
                    completed = 0,
                    total = batch.cloudEntitiesAfterLocalApproval.size,
                )
                val cloudResult = executeCloudTrashWithOutbox(
                    primaryUnifiedId = batch.affectedUnifiedIds.firstOrNull() ?: "batch",
                    cloudEntities = batch.cloudEntitiesAfterLocalApproval,
                    deleteMode = DeleteMode.BOTH,
                    localAlreadyDeleted = true,
                    keepOutboxOnZeroSuccess = true,
                )
                if (cloudResult.errorMessages.isNotEmpty()) {
                    batch.failedReasons.addAll(cloudResult.errorMessages)
                }
                for (cloudId in cloudResult.succeededCloudIds) {
                    batch.cloudUnifiedIdsByFileId[cloudId]?.let { batch.countedUnifiedIds.add(it) }
                }
            }

            resetSyncStatuses(batch.affectedUnifiedIds)
            reconciler.reconcile()
            DeleteExecutionResult.Completed(
                mode = batch.mode,
                succeededCount = batch.countedUnifiedIds.size,
                skippedCount = batch.skippedCount,
                failedReasons = batch.failedReasons,
                usedNativeCloudRelease = batch.usedNativeCloudRelease,
                freedBytes = totalFreed,
            )
            } finally {
                activeDeleteFlag.set(false)
                cancelRequested.set(false)
                _deleteProgress.value = null
            }
        }
    }

    /**
     * Retries incomplete `DELETE_CLOUD` Outbox operations persisted in `pending_operations`,
     * including stale `IN_PROGRESS` operations orphaned by an earlier crash.
     *
     * P0-6 hardened:
     * - Serialized via [coordinatorMutex] and honors [outboxAbortFlag] if user clicks "取消全部".
     * - Scoped strictly to the active [CloudEngineMode].
     * - For `XIAOMI_GALLERY` preserved-copy deletes, re-verifies every preserved local copy on disk
     *   before replaying `moveToTrash` (dropping any target whose safety copy is missing/corrupted).
     * - Shrinks `payloadJson` on partial success.
     */
    suspend fun retryPendingCloudDeletes() = withContext(Dispatchers.IO) {
        if (cloudProvider.currentSession() == null) return@withContext
        coordinatorMutex.withLock {
            if (cloudProvider.currentSession() == null) return@withLock
            outboxAbortFlag.set(false)
            val opDao = db.pendingOperationDao()
            val now = System.currentTimeMillis()
            val staleCutoff = now - STALE_IN_PROGRESS_MS
            val retryable = opDao.getRetryable(staleCutoff).filter { it.opType == OP_TYPE_DELETE_CLOUD }
            if (retryable.isEmpty()) return@withLock

            val activeEngine = cloudProvider.engineMode.name
            var anyChanged = false
            for (op in retryable) {
                if (outboxAbortFlag.get() || cloudProvider.currentSession() == null) break
                if (op.retryCount >= MAX_OUTBOX_RETRIES) {
                    opDao.updateState(
                        opId = op.opId,
                        state = STATE_ABORTED,
                        retryCount = op.retryCount,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    continue
                }
                val payload = runCatching {
                    json.decodeFromString(PendingCloudDeletePayload.serializer(), op.payloadJson)
                }.getOrNull()
                if (payload == null || payload.targets.isEmpty()) {
                    opDao.deleteById(op.opId)
                    continue
                }
                // Legacy tasks and tasks from a previous account must never be replayed.
                if (payload.owner == null || payload.owner != currentOwner() || payload.engineMode == null) {
                    opDao.deleteById(op.opId)
                    continue
                }
                if (payload.engineMode != activeEngine) continue

                // P1-2 Outbox safety: ONLY auto-replay if this is a verified DeleteMode.BOTH retry
                // (where local files were already deleted in Step A) OR the target has a verified intact
                // preservedCopyByCloudId on disk. NEVER silently auto-delete cloud originals from an
                // unverified CLOUD_ONLY crash leftover!
                val isVerifiedBothRetry = payload.deleteMode == DeleteMode.BOTH.name && payload.localAlreadyDeleted
                val verifiedTargets = if (isVerifiedBothRetry) {
                    payload.targets
                } else {
                    payload.targets.filter { target ->
                        val ref = payload.preservedCopyByCloudId[target.id] ?: return@filter false
                        verifyPreservedUriIntact(
                            uri = Uri.parse(ref.uri),
                            expectedSizeBytes = ref.sizeBytes,
                            expectedSha1 = ref.sha1,
                        )
                    }
                }

                if (verifiedTargets.isEmpty()) {
                    opDao.updateState(
                        opId = op.opId,
                        state = STATE_ABORTED,
                        retryCount = MAX_OUTBOX_RETRIES,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    continue
                }

                val targets = verifiedTargets.map {
                    CloudDeleteTarget(id = it.id, type = CloudRecordType.fromWire(it.wireType))
                }
                if (outboxAbortFlag.get() || payload.owner != currentOwner() ||
                    payload.engineMode != cloudProvider.engineMode.name
                ) break
                val result = runCatching { cloudProvider.moveToTrash(targets) }.getOrNull()
                if (result == null) {
                    val nextRetryCount = op.retryCount + 1
                    val nextState = if (nextRetryCount >= MAX_OUTBOX_RETRIES) STATE_ABORTED else STATE_FAILED
                    opDao.updateState(
                        opId = op.opId,
                        state = nextState,
                        retryCount = nextRetryCount,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    continue
                }

                if (result.succeededIds.isNotEmpty()) {
                    markCloudTrashedChunked(result.succeededIds)
                    anyChanged = true
                }
                val succeededSet = result.succeededIds.toSet()
                val remaining = verifiedTargets.filterNot { it.id in succeededSet }
                if (result.allSucceeded || remaining.isEmpty()) {
                    opDao.deleteById(op.opId)
                } else {
                    val nextRetryCount = op.retryCount + 1
                    val nextState = if (nextRetryCount >= MAX_OUTBOX_RETRIES) STATE_ABORTED else STATE_FAILED
                    val remainingIds = remaining.mapTo(HashSet()) { it.id }
                    val shrunkPreserved = payload.preservedCopyByCloudId.filterKeys { it in remainingIds }
                    val shrunkJson = json.encodeToString(
                        PendingCloudDeletePayload.serializer(),
                        payload.copy(targets = remaining, preservedCopyByCloudId = shrunkPreserved),
                    )
                    opDao.updatePayloadAndState(
                        opId = op.opId,
                        payloadJson = shrunkJson,
                        state = nextState,
                        retryCount = nextRetryCount,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                }
            }
            if (anyChanged) {
                reconciler.reconcile()
            }
        }
    }

    private suspend fun executeLocalOnlyDelete(
        items: List<UnifiedMediaItem>,
        directReleaseConfirmed: Boolean,
    ): DeleteExecutionResult {
        // HARD SAFETY INVARIANT: NEVER send a Xiaomi slim thumbnail to MediaStore.createTrashRequest!
        val applicable = items.filter {
            !it.isSlimThumbnail && (it.displayState == DisplayState.LOCAL_ONLY || it.displayState == DisplayState.BOTH)
        }
        val skippedCount = items.size - applicable.size
        if (applicable.isEmpty()) {
            val hasSlim = items.any { it.isSlimThumbnail }
            return DeleteExecutionResult.Blocked(
                if (hasSlim) {
                    "所选项目为小米云端缩略图，已禁止删除本地以防联动误删云端原件"
                } else {
                    "所选项目均仅存在于云端，无需删除本地副本"
                },
            )
        }

        val bothCandidates = applicable.filter { it.displayState == DisplayState.BOTH }
        val rawLocalOnlyCandidates = applicable.filter { it.displayState == DisplayState.LOCAL_ONLY }

        val gallery = cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY
        val route = localDeleteRoute(
            gallery, bothCandidates.isNotEmpty(), rawLocalOnlyCandidates.isNotEmpty(),
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            settingsStore.current().useDirectDeleteIfGranted,
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager(),
        )
        if (route == LocalDeleteRoute.BLOCKED) {
            return DeleteExecutionResult.Blocked("无法安全释放。云相册需 Android 11 以上、所有文件访问权限及直接释放开关")
        }
        if ((route == LocalDeleteRoute.DIRECT) != directReleaseConfirmed) {
            return DeleteExecutionResult.Blocked("释放方式已变化，请重新确认")
        }
        val verifiedBothItems = mutableListOf<UnifiedMediaItem>()
        val failedReasons = mutableListOf<String>()
        var ghostCloudCleaned = false

        // P1-3: In XIAOMI_GALLERY mode, block trashing LOCAL_ONLY items inside stock synced folders
        // when sha1 is missing or cloud backfill is incomplete, preventing HyperOS 2-way sync from
        // deleting unindexed cloud originals!
        val localOnlyCandidates = if (gallery && rawLocalOnlyCandidates.isNotEmpty()) {
            val galleryIndexIncomplete = settingsStore.getGalleryBackfillNextPage() > 0 ||
                settingsStore.getLastCloudSyncTimeMs(CloudEngineMode.XIAOMI_GALLERY) <= 0L
            val allowed = mutableListOf<UnifiedMediaItem>()
            for (item in rawLocalOnlyCandidates) {
                val localRow = item.primaryLocalId?.let { db.localMediaDao().getById(it) }
                if (localRow?.isSlimThumbnail == true) {
                    failedReasons.add("${item.displayName}: 已检测为小米云端缩略图，禁止通过回收站删除")
                    continue
                }
                val inStockSynced = isStockSyncedFolder(
                    relativePath = localRow?.relativePath.orEmpty(),
                    bucketName = localRow?.bucketName ?: item.bucketName,
                )
                if (inStockSynced && (item.sha1.isNullOrBlank() || galleryIndexIncomplete)) {
                    val reason = if (galleryIndexIncomplete) {
                        "小米云相册索引尚未全量同步完成，已禁止将同步目录中的「仅本地」文件移入系统回收站，以防系统双向同步误删云端原件"
                    } else {
                        "文件尚未完成 SHA-1 校验，无法确认云端是否已有原件，已禁止移入系统回收站以防误删云端"
                    }
                    failedReasons.add("${item.displayName}: $reason")
                } else {
                    allowed.add(item)
                }
            }
            allowed
        } else {
            rawLocalOnlyCandidates
        }

        // Direct release verifies each item just before use, avoiding stale batch-wide results.
        // Reversible system trash requests can verify the selection concurrently.
        if (bothCandidates.isNotEmpty() && route == LocalDeleteRoute.TRASH) {
            val totalToVerify = bothCandidates.size
            val doneCount = AtomicInteger(0)
            _deleteProgress.value = DeleteProgressSnapshot(
                phase = DeleteProgressPhase.VERIFYING_CLOUD,
                completed = 0,
                total = totalToVerify,
                currentFileName = bothCandidates.first().displayName,
            )

            val semaphore = Semaphore(CLOUD_VERIFY_CONCURRENCY)
            val results = coroutineScope {
                bothCandidates.map { item ->
                    async(Dispatchers.IO) {
                        if (cancelRequested.get()) {
                            return@async Triple(item, "用户已中止", false)
                        }
                        semaphore.withPermit {
                            if (cancelRequested.get()) {
                                return@withPermit Triple(item, "用户已中止", false)
                            }
                            val (err, cleanedGhost) = verifyCloudCopyBeforeLocalDelete(item)
                            val completed = doneCount.incrementAndGet()
                            _deleteProgress.value = DeleteProgressSnapshot(
                                phase = DeleteProgressPhase.VERIFYING_CLOUD,
                                completed = completed,
                                total = totalToVerify,
                                currentFileName = item.displayName,
                            )
                            Triple(item, err, cleanedGhost)
                        }
                    }
                }.awaitAll()
            }

            for ((item, err, cleanedGhost) in results) {
                if (cleanedGhost) ghostCloudCleaned = true
                if (err == null) {
                    verifiedBothItems.add(item)
                } else if (err != "用户已中止") {
                    failedReasons.add("${item.displayName}: $err")
                }
            }

            if (cancelRequested.get()) {
                if (ghostCloudCleaned) reconciler.reconcile()
                return DeleteExecutionResult.Blocked("已取消本地释放操作，所有文件未被修改")
            }
        } else {
            verifiedBothItems.addAll(bothCandidates)
        }

        val verifiedItems = verifiedBothItems + localOnlyCandidates
        if (verifiedItems.isEmpty()) {
            if (ghostCloudCleaned) reconciler.reconcile()
            if (bothCandidates.isEmpty() && failedReasons.isNotEmpty()) {
                return DeleteExecutionResult.Blocked(failedReasons.first())
            }
            val detail = failedReasons.firstOrNull() ?: "云端副本校验未通过"
            return DeleteExecutionResult.Blocked("云端安全校验未通过，已禁止删除本地文件（$detail）")
        }

        val affectedUnifiedIds = verifiedItems.map { it.unifiedId }
        updateSyncStatusChunked(affectedUnifiedIds, SyncStatus.DELETING_LOCAL)

        if (gallery && verifiedBothItems.isNotEmpty()) {
            return executeGalleryNativeReleaseOrSlim(
                bothItems = verifiedBothItems,
                extraLocalOnlyItems = localOnlyCandidates,
                skippedCount = skippedCount,
                failedReasons = failedReasons,
                affectedUnifiedIds = affectedUnifiedIds,
            )
        }

        val (rawLocalEntities, rawUnifiedIdByLocalId) = resolveLocalEntities(verifiedItems)
        val bothUnifiedIds = verifiedBothItems.mapTo(HashSet()) { it.unifiedId }
        val localEntities = rawLocalEntities.filterNot { entity ->
            val uid = rawUnifiedIdByLocalId[entity.mediaStoreId]
            uid in bothUnifiedIds && isPreservedLocalLocation(entity.relativePath, entity.bucketName)
        }
        val unifiedIdByLocalId = rawUnifiedIdByLocalId.filterKeys { id ->
            localEntities.any { it.mediaStoreId == id }
        }
        if (localEntities.isEmpty()) {
            resetSyncStatuses(affectedUnifiedIds)
            reconciler.reconcile()
            return DeleteExecutionResult.Blocked("未找到可安全释放的本地媒体文件记录（已保护「本地保留」目录）")
        }

        // P1-2: Only allow direct unlink (bypassing 30-day Trash) for verified BOTH release in Drive mode!
        // Any batch containing unbacked LOCAL_ONLY items MUST use Android's 30-day Trash dialog.
        val allowDirectRelease = route == LocalDeleteRoute.DIRECT

        return dispatchLocalDeletion(
            mode = DeleteMode.LOCAL_ONLY,
            localEntities = localEntities,
            unifiedIdByLocalId = unifiedIdByLocalId,
            cloudEntitiesAfterLocalApproval = emptyList(),
            cloudUnifiedIdsByFileId = emptyMap(),
            skippedCount = skippedCount,
            failedReasons = failedReasons,
            affectedUnifiedIds = affectedUnifiedIds,
            allowDirectDelete = allowDirectRelease,
            bothItemsByUnifiedId = verifiedBothItems.associateBy { it.unifiedId },
        )
    }

    private suspend fun executeGalleryNativeReleaseOrSlim(
        bothItems: List<UnifiedMediaItem>,
        extraLocalOnlyItems: List<UnifiedMediaItem>,
        skippedCount: Int,
        failedReasons: MutableList<String>,
        affectedUnifiedIds: List<String>,
    ): DeleteExecutionResult {
        val succeededUnifiedIds = mutableSetOf<String>()
        val pendingReleasedLocalIds = mutableListOf<Long>()
        val pendingReleasedPaths = mutableListOf<String>()
        val owner = currentOwner()
        val jobContext = currentCoroutineContext()
        fun mayCommit() = owner != null && owner == currentOwner() &&
            cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY &&
            jobContext.isActive && !cancelRequested.get() && shouldUseDirectLocalDelete()

        var totalFreedBytes = 0L
        var processedCount = 0
        var cancelledRemaining = 0
        val totalBoth = bothItems.size

        suspend fun flushReleasedChunk() {
            if (pendingReleasedLocalIds.isNotEmpty()) {
                deleteLocalRowsChunked(pendingReleasedLocalIds.toList())
                pendingReleasedLocalIds.clear()
            }
            if (pendingReleasedPaths.isNotEmpty()) {
                LocalSlimmer.notifyBatchReleasedPaths(context, pendingReleasedPaths.toList())
                pendingReleasedPaths.clear()
            }
        }

        for (item in bothItems) {
            if (cancelRequested.get()) {
                cancelledRemaining = totalBoth - processedCount
                break
            }

            val localCopies = resolveLocalCopiesForGalleryRelease(item)
            if (localCopies.isEmpty()) {
                failedReasons.add("${item.displayName}: 未找到可安全释放的本地原文件（已保护「本地保留」目录）")
                processedCount++
                continue
            }

            _deleteProgress.value = DeleteProgressSnapshot(
                phase = DeleteProgressPhase.VERIFYING_CLOUD,
                completed = processedCount, total = totalBoth, freedBytes = totalFreedBytes,
                currentFileName = item.displayName,
            )
            val verificationError = verifyCloudCopyBeforeLocalDelete(item).first
            if (verificationError != null || !mayCommit()) {
                failedReasons.add("${item.displayName}: ${verificationError ?: "操作已取消或授权已变化"}")
                processedCount++
                continue
            }
            _deleteProgress.value = _deleteProgress.value?.copy(phase = DeleteProgressPhase.RELEASING_LOCAL)
            var cachedThumbBytes: ByteArray? = null
            var thumbFetched = false

            for (localEntity in localCopies) {
                if (!mayCommit()) {
                    failedReasons.add("${item.displayName}: 授权已变化或已取消")
                    break
                }
                // 1. Primary path: Xiaomi native hide-rename -> 0-byte truncate -> unlink (with TOCTOU guard).
                when (
                    val nativeOutcome = LocalSlimmer.releaseLocalForXiaomiNativeCloud(
                        context = context,
                        localEntity = localEntity,
                        expectedCloudSha1 = item.sha1,
                        expectedCloudSizeBytes = item.sizeBytes,
                        mayCommit = ::mayCommit,
                        notifyMediaScanner = false,
                    )
                ) {
                    is LocalSlimmer.NativeReleaseOutcome.Success -> {
                        pendingReleasedLocalIds.add(localEntity.mediaStoreId)
                        if (nativeOutcome.releasedDiskPath.isNotBlank()) {
                            pendingReleasedPaths.add(nativeOutcome.releasedDiskPath)
                        }
                        totalFreedBytes += nativeOutcome.freedBytes
                        succeededUnifiedIds.add(item.unifiedId)
                        continue
                    }
                    is LocalSlimmer.NativeReleaseOutcome.Failed -> {
                        failedReasons.add("${item.displayName}: ${nativeOutcome.reason}")
                        continue
                    }
                    is LocalSlimmer.NativeReleaseOutcome.Unavailable -> {
                        // Fall through to in-place EXIF slimming fallback below.
                    }
                }

                // Only a verified atomic JPEG replacement is allowed as fallback.
                val origSha1 = item.sha1?.trim()?.lowercase()
                if (origSha1.isNullOrBlank()) {
                    failedReasons.add("${item.displayName}: 缺少原图 SHA-1，已跳过本地释放")
                    continue
                }
                if (!LocalSlimmer.isJpegPhoto(
                        displayName = item.displayName,
                        mimeType = item.mimeType,
                        mediaKind = item.mediaKind.name,
                    )
                ) {
                    failedReasons.add(
                        "${item.displayName}: 释放视频/非 JPG 需要先在「设置」中开启「所有文件访问权限」以启用小米原生释放",
                    )
                    continue
                }

                if (!thumbFetched) {
                    cachedThumbBytes = fetchCloudThumbBestEffort(item.cloudThumbUrl)
                    thumbFetched = true
                }
                when (
                    val outcome = LocalSlimmer.slimJpegInPlace(
                        context = context,
                        localEntity = localEntity,
                        originalSha1 = origSha1,
                        mayCommit = ::mayCommit,
                        preFetchedThumbBytes = cachedThumbBytes,
                    )
                ) {
                    is LocalSlimmer.SlimOutcome.Success -> {
                        db.localMediaDao().markSlimmed(
                            mediaStoreId = localEntity.mediaStoreId,
                            sizeBytes = outcome.newSizeBytes,
                            dateModifiedSec = outcome.preservedMtimeSec,
                            originalSha1 = origSha1,
                        )
                        totalFreedBytes += outcome.savedBytes
                        succeededUnifiedIds.add(item.unifiedId)
                    }
                    is LocalSlimmer.SlimOutcome.Skipped -> {
                        failedReasons.add("${item.displayName}: ${outcome.reason}")
                    }
                    is LocalSlimmer.SlimOutcome.Failed -> {
                        failedReasons.add("${item.displayName}: ${outcome.reason}")
                    }
                }
            }

            processedCount++
            if (pendingReleasedLocalIds.size >= RELEASE_CHECKPOINT_BATCH) {
                flushReleasedChunk()
            }
        }

        // Flush remaining released items + single batched MediaScanner scan!
        flushReleasedChunk()

        _deleteProgress.value = DeleteProgressSnapshot(
            phase = DeleteProgressPhase.FINALIZING,
            completed = processedCount,
            total = totalBoth,
            freedBytes = totalFreedBytes,
        )

        // P1-2: Unbacked LOCAL_ONLY items ALWAYS use Android's 30-day Trash dialog (allowDirectDelete = false).
        if (extraLocalOnlyItems.isNotEmpty() && !cancelRequested.get()) {
            val (extraLocals, extraMap) = resolveLocalEntities(extraLocalOnlyItems)
            if (extraLocals.isNotEmpty()) {
                return dispatchLocalDeletion(
                    mode = DeleteMode.LOCAL_ONLY,
                    localEntities = extraLocals,
                    unifiedIdByLocalId = extraMap,
                    cloudEntitiesAfterLocalApproval = emptyList(),
                    cloudUnifiedIdsByFileId = emptyMap(),
                    skippedCount = skippedCount,
                    failedReasons = failedReasons,
                    affectedUnifiedIds = affectedUnifiedIds,
                    preSucceededUnifiedIds = succeededUnifiedIds,
                    usedNativeCloudRelease = succeededUnifiedIds.isNotEmpty(),
                    preFreedBytes = totalFreedBytes,
                    allowDirectDelete = false,
                )
            }
        }

        resetSyncStatuses(affectedUnifiedIds)
        reconciler.reconcile()
        if (succeededUnifiedIds.isEmpty() && failedReasons.isNotEmpty()) {
            return DeleteExecutionResult.Blocked(failedReasons.first())
        }
        return DeleteExecutionResult.Completed(
            mode = DeleteMode.LOCAL_ONLY,
            succeededCount = succeededUnifiedIds.size,
            skippedCount = skippedCount,
            failedReasons = failedReasons,
            usedNativeCloudRelease = true,
            freedBytes = totalFreedBytes,
            cancelledRemainingCount = cancelledRemaining,
        )
    }

    /**
     * P0-4 safe copy selector for Xiaomi native cloud release:
     * - NEVER releases copies inside `PRESERVED_LOCAL_FOLDER` (`云翼本地保留`).
     * - If duplicate copies exist across folders, targets copies in stock-synced folders first
     *   (or primary copy only) so independent copies in WeChat/unsynced folders are NOT destroyed!
     */
    private suspend fun resolveLocalCopiesForGalleryRelease(item: UnifiedMediaItem): List<LocalMediaEntity> {
        val (allCopies, _) = resolveLocalEntities(listOf(item))
        val nonPreserved = allCopies.filterNot { isPreservedLocalLocation(it.relativePath, it.bucketName) }
        if (nonPreserved.size <= 1) return nonPreserved
        val stockSynced = nonPreserved.filter { isStockSyncedFolder(it.relativePath, it.bucketName) }
        if (stockSynced.isNotEmpty()) return stockSynced
        val primary = nonPreserved.firstOrNull { it.mediaStoreId == item.primaryLocalId }
        return listOfNotNull(primary ?: nonPreserved.firstOrNull())
    }

    private suspend fun fetchCloudThumbBestEffort(cloudThumbUrl: String?): ByteArray? {
        val url = cloudThumbUrl?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { cloudProvider.downloadThumbnailUrl(url) }.getOrNull()
    }

    private suspend fun executeCloudOnlyDelete(
        items: List<UnifiedMediaItem>,
    ): DeleteExecutionResult {
        if (cloudProvider.currentSession() == null) {
            return DeleteExecutionResult.Blocked("尚未登录小米云，无法删除云端副本")
        }
        val applicable = items.filter {
            it.displayState == DisplayState.CLOUD_ONLY || it.displayState == DisplayState.BOTH
        }
        val skippedCount = items.size - applicable.size
        if (applicable.isEmpty()) {
            return DeleteExecutionResult.Blocked("所选项目均仅存在于本地，无需删除云端副本")
        }

        val preDeleteFailures = mutableListOf<String>()
        val preservedRefByUnifiedId = HashMap<String, PreservedCopyRef>()
        var cancelledRemaining = 0

        val itemsReadyForCloudDelete = if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY) {
            val safeItems = mutableListOf<UnifiedMediaItem>()
            for ((idx, item) in applicable.withIndex()) {
                if (cancelRequested.get()) {
                    cancelledRemaining = applicable.size - idx
                    break
                }
                _deleteProgress.value = DeleteProgressSnapshot(
                    phase = DeleteProgressPhase.DELETING_CLOUD,
                    completed = idx,
                    total = applicable.size,
                    currentFileName = item.displayName,
                )
                if (item.displayState == DisplayState.BOTH) {
                    val (preservedRef, copyError) = preserveLocalCopyBeforeGalleryCloudDelete(item)
                    if (copyError != null || preservedRef == null) {
                        preDeleteFailures.add("${item.displayName}: ${copyError ?: "本地安全副本校验失败"}")
                        continue
                    }
                    preservedRefByUnifiedId[item.unifiedId] = preservedRef
                }
                safeItems.add(item)
            }
            safeItems
        } else {
            // R2-NEW-3: In Xiaomi Drive mode, verify that every BOTH item's local original STILL
            // exists intact on disk before deleting its cloud copy (prevents silent data loss if
            // the local file was deleted/modified since the last scan).
            val safeItems = mutableListOf<UnifiedMediaItem>()
            for ((idx, item) in applicable.withIndex()) {
                if (cancelRequested.get()) {
                    cancelledRemaining = applicable.size - idx
                    break
                }
                _deleteProgress.value = DeleteProgressSnapshot(
                    phase = DeleteProgressPhase.DELETING_CLOUD,
                    completed = idx,
                    total = applicable.size,
                    currentFileName = item.displayName,
                )
                if (item.displayState == DisplayState.BOTH) {
                    val (localCopies, _) = resolveLocalEntities(listOf(item))
                    val verifiedLocal = localCopies.any { entity ->
                        LocalSlimmer.verifyLocalUriUnchanged(
                            context = context,
                            localEntity = entity,
                            expectedCloudSha1 = item.sha1,
                            expectedCloudSizeBytes = item.sizeBytes,
                        ) == null
                    }
                    if (!verifiedLocal) {
                        preDeleteFailures.add("${item.displayName}: 本地原件已缺失或已变化，已中止仅删云端以防数据丢失")
                        continue
                    }
                }
                safeItems.add(item)
            }
            safeItems
        }

        // R2-NEW-4: If the user cancelled during local-preservation/verification prep, abort ALL
        // cloud deletions immediately instead of still deleting items prepared before cancel.
        if (cancelRequested.get()) {
            reconciler.reconcile()
            return DeleteExecutionResult.Blocked("已取消云端删除操作，所有云端文件均未被删除")
        }

        if (itemsReadyForCloudDelete.isEmpty()) {
            reconciler.reconcile()
            return DeleteExecutionResult.Blocked(
                preDeleteFailures.firstOrNull() ?: "本地安全副本校验失败，已中止删除云端副本",
            )
        }

        val now = System.currentTimeMillis()
        // CRITICAL SAFETY INVARIANT: Insert into upload_exclusion_list BEFORE deleting cloud copy
        // so AutoBackupWorker will never re-upload remaining local files!
        val exclusions = itemsReadyForCloudDelete.mapNotNull { item ->
            val sha1 = item.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (sha1 != null && (item.displayState == DisplayState.BOTH || item.isSlimThumbnail)) {
                UploadExclusionEntity(
                    sha1 = sha1,
                    displayName = item.displayName,
                    reason = "仅删除云端副本，防止自动重新上传",
                    createdAtMs = now,
                )
            } else {
                null
            }
        }
        if (exclusions.isNotEmpty()) {
            exclusions.chunked(SQL_IN_CHUNK_SIZE).forEach { chunk ->
                db.uploadExclusionDao().upsertAll(chunk)
            }
        }

        val (cloudEntities, unifiedIdByCloudId) = resolveCloudEntities(itemsReadyForCloudDelete)
        if (cloudEntities.isEmpty()) {
            reconciler.reconcile()
            return DeleteExecutionResult.Blocked(
                preDeleteFailures.firstOrNull() ?: "未找到对应的云端文件记录",
            )
        }

        val preservedCopyByCloudId = HashMap<String, PreservedCopyRef>()
        for ((cloudId, uid) in unifiedIdByCloudId) {
            preservedRefByUnifiedId[uid]?.let { preservedCopyByCloudId[cloudId] = it }
        }

        val affectedUnifiedIds = itemsReadyForCloudDelete.map { it.unifiedId }
        updateSyncStatusChunked(affectedUnifiedIds, SyncStatus.DELETING_CLOUD)

        // P0-6: keepOutboxOnZeroSuccess = false so an immediate complete failure (0 deleted) NEVER
        // queues a surprise future background cloud deletion behind the user's back!
        val cloudResult = executeCloudTrashWithOutbox(
            primaryUnifiedId = affectedUnifiedIds.first(),
            cloudEntities = cloudEntities,
            preservedCopyByCloudId = preservedCopyByCloudId,
            deleteMode = DeleteMode.CLOUD_ONLY,
            localAlreadyDeleted = false,
            keepOutboxOnZeroSuccess = false,
        )
        cancelledRemaining += cloudResult.cancelledCount

        resetSyncStatuses(affectedUnifiedIds)
        reconciler.reconcile()

        val allErrors = preDeleteFailures + cloudResult.errorMessages
        if (cloudResult.succeededCloudIds.isEmpty() && allErrors.isNotEmpty()) {
            return DeleteExecutionResult.Blocked(allErrors.first())
        }

        val succeededUnifiedIds = cloudResult.succeededCloudIds
            .mapNotNull { unifiedIdByCloudId[it] }
            .toSet()
        val hadUnbackedCloudOnly = itemsReadyForCloudDelete.any {
            it.unifiedId in succeededUnifiedIds && it.displayState == DisplayState.CLOUD_ONLY
        }

        return DeleteExecutionResult.Completed(
            mode = DeleteMode.CLOUD_ONLY,
            succeededCount = succeededUnifiedIds.size,
            skippedCount = skippedCount,
            failedReasons = allErrors,
            cancelledRemainingCount = cancelledRemaining,
            hadUnbackedCloudOnly = hadUnbackedCloudOnly,
        )
    }

    /**
     * P0-6 + R2-NEW-5 hardened preservation guard:
     * 1. If a preserved copy exists in DB, verifies on-disk URI readability, byte length, and SHA-1!
     * 2. While copying to `Pictures/云翼本地保留/` or `Movies/云翼本地保留/`, computes streaming SHA-1,
     *    fsyncs the destination file descriptor, verifies EXACT SHA-1 parity with `source.sha1`,
     *    asserts `IS_PENDING = 0` update succeeds (`> 0`), and performs a post-publish read-back check!
     * 3. Returns `(PreservedCopyRef?, errorMessage?)` so any Outbox retry re-verifies the copy first.
     */
    private suspend fun preserveLocalCopyBeforeGalleryCloudDelete(
        item: UnifiedMediaItem,
    ): Pair<PreservedCopyRef?, String?> {
        val (localCopies, _) = resolveLocalEntities(listOf(item))
        if (localCopies.isEmpty()) {
            return null to "未找到对应的本地原文件，已中止仅删云端以防数据丢失"
        }

        val source = localCopies.firstOrNull { it.mediaStoreId == item.primaryLocalId } ?: localCopies.first()
        val expectedSha1 = source.sha1?.trim()?.lowercase()?.takeIf { it.length == 40 }
            ?: item.sha1?.trim()?.lowercase()?.takeIf { it.length == 40 }

        // Verify any cached preserved copy STILL exists intact on disk before skipping copy!
        val existingPreserved = localCopies.firstOrNull { isPreservedLocalLocation(it.relativePath, it.bucketName) }
        if (existingPreserved != null) {
            val verifiedExisting = verifyPreservedUriIntact(
                uri = Uri.parse(existingPreserved.contentUri),
                expectedSizeBytes = source.sizeBytes,
                expectedSha1 = expectedSha1,
            )
            if (verifiedExisting) {
                return PreservedCopyRef(
                    uri = existingPreserved.contentUri,
                    sizeBytes = source.sizeBytes,
                    sha1 = expectedSha1,
                ) to null
            }
        }

        val isVideo = source.mediaKind == MediaKind.VIDEO.name
        val collectionUri = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val baseDir = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val targetRelativePath = "$baseDir/$PRESERVED_LOCAL_FOLDER/"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, source.displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, source.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, targetRelativePath)
            put(MediaStore.MediaColumns.DATE_TAKEN, source.dateTakenMs)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val insertedUri = try {
            contentResolver.insert(collectionUri, values)
        } catch (e: Exception) {
            return null to "创建本地安全副本失败（${e.message ?: "MediaStore 写入拒绝"}）"
        } ?: return null to "无法在 $targetRelativePath 创建本地安全副本"

        val sourceUri = Uri.parse(source.contentUri)
        var copiedBytes = 0L
        val copiedSha1: String
        try {
            val inputStream = openOriginalOrNormalStream(sourceUri)
                ?: throw IOException("无法读取本地原文件")
            val sha1Digest = MessageDigest.getInstance("SHA-1")
            inputStream.use { input ->
                val pfd = contentResolver.openFileDescriptor(insertedUri, "w")
                    ?: throw IOException("无法打开目标文件写入描述符")
                pfd.use { descriptor ->
                    FileOutputStream(descriptor.fileDescriptor).use { output ->
                        val buffer = ByteArray(COPY_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            sha1Digest.update(buffer, 0, read)
                            copiedBytes += read
                        }
                        output.flush()
                        runCatching { descriptor.fileDescriptor.sync() }
                    }
                }
            }
            copiedSha1 = sha1Digest.digest().joinToString("") { "%02x".format(it) }

            if (copiedBytes <= 0L || (source.sizeBytes > 0L && copiedBytes != source.sizeBytes)) {
                throw IOException("副本大小校验不一致（已复制 $copiedBytes 字节，原文件 ${source.sizeBytes} 字节）")
            }
            if (expectedSha1 != null && copiedSha1 != expectedSha1) {
                throw IOException(
                    "副本指纹与原图不一致（可能缺少「读取媒体位置」权限导致 GPS EXIF 被系统抹除），请授予权限后重试",
                )
            }

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            val cleared = contentResolver.update(insertedUri, doneValues, null, null)
            if (cleared <= 0) {
                throw IOException("无法解除 MediaStore 待写入锁定状态(IS_PENDING)")
            }
            // R2-NEW-5: Post-publish read-back check guarantees the finalized MediaStore file is
            // readable and matches both byte length and SHA-1 before any cloud copy is touched.
            if (!verifyPreservedUriIntact(insertedUri, copiedBytes, copiedSha1)) {
                throw IOException("本地安全副本落盘后回读校验失败")
            }
        } catch (e: Exception) {
            runCatching { contentResolver.delete(insertedUri, null, null) }
            return null to "本地安全副本保存失败（${e.message ?: "存储写入异常"}），已中止删除云端副本"
        }

        val now = System.currentTimeMillis()
        val preservedId = ContentUris.parseId(insertedUri)
        db.localMediaDao().upsert(
            source.copy(
                mediaStoreId = preservedId,
                contentUri = insertedUri.toString(),
                bucketId = PRESERVED_LOCAL_FOLDER.hashCode().toString(),
                bucketName = PRESERVED_LOCAL_FOLDER,
                relativePath = targetRelativePath,
                sizeBytes = copiedBytes,
                sha1 = copiedSha1,
                dateModifiedSec = now / 1000L,
                isTrashed = false,
                scanGeneration = now,
            ),
        )
        return PreservedCopyRef(
            uri = insertedUri.toString(),
            sizeBytes = copiedBytes,
            sha1 = copiedSha1,
        ) to null
    }

    private fun verifyPreservedUriIntact(
        uri: Uri,
        expectedSizeBytes: Long,
        expectedSha1: String?,
    ): Boolean = runCatching {
        val stream = openOriginalOrNormalStream(uri) ?: return false
        val md = MessageDigest.getInstance("SHA-1")
        var total = 0L
        stream.use { input ->
            val buf = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
                total += n
            }
        }
        if (total <= 0L) return false
        if (expectedSizeBytes > 0L && total != expectedSizeBytes) return false
        if (expectedSha1 != null) {
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            if (actual != expectedSha1) return false
        }
        true
    }.getOrDefault(false)

    private fun openOriginalOrNormalStream(uri: Uri): InputStream? {
        val hasMediaLocation = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMediaLocation) {
            val originalStream = try {
                contentResolver.openInputStream(MediaStore.setRequireOriginal(uri))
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            LocalSlimmer.queryMediaStorePath(context, uri)?.let { path ->
                val diskFile = File(path)
                if (diskFile.exists() && diskFile.isFile && diskFile.canRead()) {
                    runCatching { FileInputStream(diskFile) }.getOrNull()?.let { return it }
                }
            }
        }
        return runCatching { contentResolver.openInputStream(uri) }.getOrNull()
    }

    private suspend fun executeBothDelete(
        items: List<UnifiedMediaItem>,
    ): DeleteExecutionResult {
        // P0-3: For CLOUD_ONLY items, ONLY include an attached local file if Room confirms it is a
        // verified EXIF/MP4 slim thumbnail (localRow.isSlimThumbnail == true) — NEVER delete a
        // heuristically paired independent local photo!
        val localDao = db.localMediaDao()
        val localItems = items.filter { item ->
            when (item.displayState) {
                DisplayState.LOCAL_ONLY, DisplayState.BOTH -> true
                DisplayState.CLOUD_ONLY -> {
                    val localId = item.primaryLocalId
                    localId != null && localDao.getById(localId)?.isSlimThumbnail == true
                }
            }
        }
        val cloudItems = items.filter {
            it.displayState == DisplayState.CLOUD_ONLY || it.displayState == DisplayState.BOTH
        }
        if (cloudItems.isNotEmpty() && cloudProvider.currentSession() == null) {
            return DeleteExecutionResult.Blocked("尚未登录小米云，无法执行双向删除")
        }

        val (localEntities, unifiedIdByLocalId) = resolveLocalEntities(localItems)
        val (cloudEntities, unifiedIdByCloudId) = resolveCloudEntities(cloudItems)
        val affectedUnifiedIds = items.map { it.unifiedId }

        updateSyncStatusChunked(affectedUnifiedIds, SyncStatus.DELETING_BOTH)

        if (localEntities.isEmpty()) {
            if (cloudEntities.isEmpty()) {
                resetSyncStatuses(affectedUnifiedIds)
                reconciler.reconcile()
                return DeleteExecutionResult.Blocked("未找到可删除的本地或云端文件")
            }
            val cloudResult = executeCloudTrashWithOutbox(
                primaryUnifiedId = affectedUnifiedIds.first(),
                cloudEntities = cloudEntities,
                deleteMode = DeleteMode.BOTH,
                localAlreadyDeleted = false,
                keepOutboxOnZeroSuccess = false,
            )
            resetSyncStatuses(affectedUnifiedIds)
            reconciler.reconcile()
            if (cloudResult.succeededCloudIds.isEmpty() && cloudResult.errorMessages.isNotEmpty()) {
                return DeleteExecutionResult.Blocked(cloudResult.errorMessages.first())
            }
            val succeededUnifiedIds = cloudResult.succeededCloudIds
                .mapNotNull { unifiedIdByCloudId[it] }
                .toSet()
            return DeleteExecutionResult.Completed(
                mode = DeleteMode.BOTH,
                succeededCount = succeededUnifiedIds.size,
                skippedCount = 0,
                failedReasons = cloudResult.errorMessages,
                cancelledRemainingCount = cloudResult.cancelledCount,
            )
        }

        // Step A: Local deletion FIRST. P1-2: BOTH delete ALWAYS uses Android 30-day Trash (allowDirectDelete = false).
        return dispatchLocalDeletion(
            mode = DeleteMode.BOTH,
            localEntities = localEntities,
            unifiedIdByLocalId = unifiedIdByLocalId,
            cloudEntitiesAfterLocalApproval = cloudEntities,
            cloudUnifiedIdsByFileId = unifiedIdByCloudId,
            skippedCount = 0,
            failedReasons = mutableListOf(),
            affectedUnifiedIds = affectedUnifiedIds,
            allowDirectDelete = false,
        )
    }

    private suspend fun dispatchLocalDeletion(
        mode: DeleteMode,
        localEntities: List<LocalMediaEntity>,
        unifiedIdByLocalId: Map<Long, String>,
        cloudEntitiesAfterLocalApproval: List<CloudMediaEntity>,
        cloudUnifiedIdsByFileId: Map<String, String>,
        skippedCount: Int,
        failedReasons: MutableList<String>,
        affectedUnifiedIds: List<String>,
        preSucceededUnifiedIds: Set<String> = emptySet(),
        usedNativeCloudRelease: Boolean = false,
        preFreedBytes: Long = 0L,
        allowDirectDelete: Boolean = false,
        bothItemsByUnifiedId: Map<String, UnifiedMediaItem> = emptyMap(),
    ): DeleteExecutionResult {
        val useDirectDelete = allowDirectDelete && shouldUseDirectLocalDelete()

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || (allowDirectDelete && !useDirectDelete)) {
            resetSyncStatuses(affectedUnifiedIds)
            reconciler.reconcile()
            return DeleteExecutionResult.Blocked("系统回收站不可用或授权已变化，已停止删除")
        }
        if (useDirectDelete) {
            val owner = currentOwner()
            val deletedLocalIds = mutableListOf<Long>()
            val succeededUnifiedIds = preSucceededUnifiedIds.toMutableSet()
            var freedBytes = preFreedBytes
            var cancelledRemaining = 0

            for ((idx, entity) in localEntities.withIndex()) {
                if (cancelRequested.get()) {
                    cancelledRemaining = localEntities.size - idx
                    break
                }
                _deleteProgress.value = DeleteProgressSnapshot(
                    phase = DeleteProgressPhase.RELEASING_LOCAL,
                    completed = idx,
                    total = localEntities.size,
                    freedBytes = freedBytes,
                    currentFileName = entity.displayName,
                )
                val linkedItem = unifiedIdByLocalId[entity.mediaStoreId]?.let { bothItemsByUnifiedId[it] }
                if (linkedItem == null || owner == null) {
                    failedReasons.add("${entity.displayName}: 无法确认云端对应项，已保留原件")
                    continue
                }
                val error = verifyCloudCopyBeforeLocalDelete(linkedItem).first
                    ?: LocalSlimmer.verifyLocalUriUnchanged(context, entity, linkedItem.sha1, linkedItem.sizeBytes)
                if (error != null) {
                    failedReasons.add("${entity.displayName}: $error")
                    continue
                }
                if (cancelRequested.get() || !currentCoroutineContext().isActive || !shouldUseDirectLocalDelete() ||
                    currentOwner() != owner || cloudProvider.engineMode != CloudEngineMode.XIAOMI_DRIVE
                ) {
                    cancelledRemaining = localEntities.size - idx
                    break
                }
                val uri = Uri.parse(entity.contentUri)
                val deleted = runCatching {
                    contentResolver.delete(uri, null, null) > 0
                }.getOrElse { err ->
                    failedReasons.add("${entity.displayName}: ${err.message ?: "本地删除失败"}")
                    false
                }
                if (deleted) {
                    deletedLocalIds.add(entity.mediaStoreId)
                    freedBytes += entity.sizeBytes.coerceAtLeast(0L)
                    unifiedIdByLocalId[entity.mediaStoreId]?.let { uid ->
                            succeededUnifiedIds.add(uid)
                    }
                } else if (failedReasons.none { it.startsWith("${entity.displayName}:") }) {
                    failedReasons.add("${entity.displayName}: 本地文件删除未生效")
                }
            }

            if (deletedLocalIds.isNotEmpty()) {
                deleteLocalRowsChunked(deletedLocalIds)
            }

            resetSyncStatuses(affectedUnifiedIds)
            reconciler.reconcile()
            if (succeededUnifiedIds.isEmpty() && failedReasons.isNotEmpty()) {
                return DeleteExecutionResult.Blocked(failedReasons.first())
            }
            return DeleteExecutionResult.Completed(
                mode = mode,
                succeededCount = succeededUnifiedIds.size,
                skippedCount = skippedCount,
                failedReasons = failedReasons,
                usedNativeCloudRelease = usedNativeCloudRelease,
                freedBytes = freedBytes,
                directlyDeleted = true,
                cancelledRemainingCount = cancelledRemaining,
            )
        }

        // R2-P0-2 (NEW-1): In Scoped Storage mode (MediaStore.createTrashRequest), unconditionally
        // verify every BOTH item's local file on disk BEFORE requesting Android Trash confirmation
        // so locally modified photos are NEVER silently trashed as "safely backed up".
        val verifiedLocalEntities = if (bothItemsByUnifiedId.isNotEmpty()) {
            val safe = ArrayList<LocalMediaEntity>(localEntities.size)
            for ((idx, entity) in localEntities.withIndex()) {
                if (cancelRequested.get()) {
                    resetSyncStatuses(affectedUnifiedIds)
                    reconciler.reconcile()
                    return DeleteExecutionResult.Blocked("已取消本地释放操作，所有文件未被修改")
                }
                val linkedItem = unifiedIdByLocalId[entity.mediaStoreId]?.let { bothItemsByUnifiedId[it] }
                if (linkedItem != null) {
                    _deleteProgress.value = DeleteProgressSnapshot(
                        phase = DeleteProgressPhase.VERIFYING_CLOUD,
                        completed = idx,
                        total = localEntities.size,
                        currentFileName = entity.displayName,
                    )
                    val driftError = LocalSlimmer.verifyLocalUriUnchanged(
                        context = context,
                        localEntity = entity,
                        expectedCloudSha1 = linkedItem.sha1,
                        expectedCloudSizeBytes = linkedItem.sizeBytes,
                    )
                    if (driftError != null) {
                        failedReasons.add("${entity.displayName}: $driftError")
                        continue
                    }
                }
                safe.add(entity)
            }
            safe
        } else {
            localEntities
        }

        // P1-2: Live TOCTOU slim-thumbnail & shrink check right before MediaStore.createTrashRequest
        // for LOCAL_ONLY deletes so newly slimmed Xiaomi thumbnails NEVER reach Android Trash!
        val finalTrashEntities = if (mode == DeleteMode.LOCAL_ONLY) {
            val safe = ArrayList<LocalMediaEntity>(verifiedLocalEntities.size)
            var markedAnySlim = false
            for (entity in verifiedLocalEntities) {
                if (cancelRequested.get()) {
                    if (markedAnySlim) reconciler.reconcile()
                    resetSyncStatuses(affectedUnifiedIds)
                    reconciler.reconcile()
                    return DeleteExecutionResult.Blocked("已取消本地释放操作，所有文件未被修改")
                }
                val uri = Uri.parse(entity.contentUri)
                val isVideo = entity.mediaKind == MediaKind.VIDEO.name
                val canCheckSlim = (!isVideo && LocalSlimmer.isExifReadableImage(entity.displayName, entity.mimeType, entity.mediaKind)) ||
                    (isVideo && LocalSlimmer.isSlimDetectableVideo(entity.displayName, entity.mimeType, entity.mediaKind))
                val liveSlimSha1 = if (canCheckSlim) {
                    LocalSlimmer.detectSlimSha1(context, uri, isVideo = isVideo)
                } else {
                    null
                }
                if (liveSlimSha1 != null) {
                    db.localMediaDao().markSlimmed(
                        mediaStoreId = entity.mediaStoreId,
                        sizeBytes = entity.sizeBytes,
                        dateModifiedSec = entity.dateModifiedSec,
                        originalSha1 = liveSlimSha1,
                    )
                    markedAnySlim = true
                    failedReasons.add("${entity.displayName}: 实时检测到为小米云端缩略图，已禁止移入系统回收站以防联动误删云端")
                    continue
                }
                val liveSize = queryLiveUriSizeBytes(uri)
                if (liveSize > 0L && entity.sizeBytes > 0L && liveSize < entity.sizeBytes) {
                    failedReasons.add(
                        "${entity.displayName}: 本地文件体积已缩小（$liveSize < ${entity.sizeBytes}），可能已被系统优化为缩略图，已禁止移入系统回收站",
                    )
                    continue
                }
                safe.add(entity)
            }
            if (markedAnySlim) {
                reconciler.reconcile()
            }
            safe
        } else {
            verifiedLocalEntities
        }

        if (finalTrashEntities.isEmpty()) {
            resetSyncStatuses(affectedUnifiedIds)
            reconciler.reconcile()
            return DeleteExecutionResult.Blocked(
                failedReasons.firstOrNull() ?: "本地原件完整性校验未通过，已禁止释放本地文件",
            )
        }

        // Default safe Android 11+ Scoped Storage mode: MediaStore.createTrashRequest in <= 200 chunks.
        val chunks = finalTrashEntities.chunked(MAX_TRASH_REQUEST_BATCH)
        val firstChunk = chunks.first()
        val remainingChunks = chunks.drop(1)
        val firstUris = firstChunk.map { Uri.parse(it.contentUri) }

        val pendingIntent = try {
            MediaStore.createTrashRequest(contentResolver, firstUris, true)
        } catch (e: Exception) {
            resetSyncStatuses(affectedUnifiedIds)
            return DeleteExecutionResult.Blocked("无法发起系统回收站确认请求：${e.message ?: "权限不足"}")
        }

        val batchId = UUID.randomUUID().toString()
        pendingBatches[batchId] = PendingDeleteBatch(
            owner = currentOwner(),
            mode = mode,
            engineMode = cloudProvider.engineMode,
            currentLocalChunk = firstChunk,
            remainingLocalChunks = remainingChunks,
            cloudEntitiesAfterLocalApproval = cloudEntitiesAfterLocalApproval,
            cloudUnifiedIdsByFileId = cloudUnifiedIdsByFileId,
            alreadySucceededUnifiedCount = preSucceededUnifiedIds.size,
            localUnifiedIdsByMediaId = unifiedIdByLocalId,
            countedUnifiedIds = preSucceededUnifiedIds.toMutableSet(),
            skippedCount = skippedCount,
            failedReasons = failedReasons,
            affectedUnifiedIds = affectedUnifiedIds,
            usedNativeCloudRelease = usedNativeCloudRelease,
            accumulatedFreedBytes = preFreedBytes,
        )

        return DeleteExecutionResult.NeedsLocalPermission(
            pendingBatchId = batchId,
            intentSender = pendingIntent.intentSender,
            count = firstUris.size,
        )
    }

    /**
     * P0-2 fail-closed pre-release cloud check.
     * Returns `(errorMessageOrNull, cleanedGhostCloudRow)`.
     */
    private suspend fun verifyCloudCopyBeforeLocalDelete(item: UnifiedMediaItem): Pair<String?, Boolean> {
        val cloudId = item.primaryCloudId
            ?: return "缺少云端文件 ID" to false
        if (cloudProvider.currentSession() == null) {
            return "未登录小米账号，无法校验云端副本" to false
        }
        if (item.sizeBytes <= 0L) {
            return "本地文件体积异常(0 字节)，已拦截释放" to false
        }
        val localSha1 = item.sha1?.trim()?.lowercase()?.takeIf { it.length == 40 }
            ?: return "缺少本地原件 SHA-1 指纹，已禁止释放" to false

        val detail = try {
            cloudProvider.getFileDetail(cloudId)
        } catch (e: Exception) {
            val msgLower = e.message.orEmpty().lowercase()
            if (msgLower.contains("status is not custom") || msgLower.contains("已被移入回收站")) {
                db.cloudMediaDao().markTrashedByIds(listOf(cloudId))
                return "云端副本已在小米云回收站中，已禁止释放本地原件" to true
            }
            if (e is kotlinx.coroutines.CancellationException) throw e
            return "云端接口校验失败，请检查网络和登录状态" to false
        }
        if (detail == null) {
            // Prune ghost cloud row immediately so it stops appearing as BOTH!
            db.cloudMediaDao().markTrashedByIds(listOf(cloudId))
            return "云端文件已不存在或已被移除" to true
        }

        val remoteItem = detail.first
        val downloadSpec = detail.second
        if (remoteItem.id != cloudId || downloadSpec.url.isBlank()) {
            return "云端文件下载地址无效" to false
        }
        // Fail closed: remote size MUST be positively verified (> 0) and exact-match local sizeBytes!
        if (remoteItem.sizeBytes <= 0L) {
            return "云端未能返回原件真实大小(size=${remoteItem.sizeBytes})，已禁止释放本地原件" to false
        }
        if (remoteItem.sizeBytes != item.sizeBytes) {
            return "云端原件体积校验不一致(云端=${remoteItem.sizeBytes}, 本地=${item.sizeBytes})" to false
        }
        val remoteSha1 = remoteItem.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (!Regex("[a-f0-9]{40}").matches(localSha1)) return "原件指纹格式异常" to false
        if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_DRIVE) {
            // Drive API always returns sha1 on /files/{id}; fail closed if absent or mismatched!
            if (remoteSha1 == null || remoteSha1 != localSha1) {
                return "小米云盘原件 SHA-1 实时校验未通过，已禁止释放" to false
            }
        } else if (remoteSha1 != null && localSha1 != remoteSha1) {
            return "云端文件 SHA-1 校验不一致" to false
        }

        // Cross-verify active `cloud_media` row still carries exact matching (sha1, sizeBytes).
        val cloudRow = db.cloudMediaDao().getById(cloudId)
        if (cloudRow == null || cloudRow.isInTrash) {
            return "云端索引记录已失效，请重新同步后再释放" to false
        }
        if (cloudRow.sizeBytes <= 0L || cloudRow.sizeBytes != item.sizeBytes) {
            return "云端索引体积与本地不一致，已拦截释放" to false
        }
        val cloudRowSha1 = cloudRow.sha1?.trim()?.lowercase()?.takeIf { it.length == 40 }
        if (cloudRowSha1 == null || localSha1 != cloudRowSha1) {
            return "云端索引 SHA-1 与本地不一致，已拦截释放" to false
        }
        if (remoteSha1 == null) {
            val verified = try {
                verifier.verifyOriginal(downloadSpec, item.sizeBytes, localSha1) { cancelRequested.get() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!verified) return "未能完整下载并核对云端原件，已保留本地文件" to false
        }
        return null to false
    }

    private data class CloudTrashOutcome(
        val succeededCloudIds: List<String>,
        val errorMessages: List<String>,
        val cancelledCount: Int = 0,
    )

    private suspend fun executeCloudTrashWithOutbox(
        primaryUnifiedId: String,
        cloudEntities: List<CloudMediaEntity>,
        preservedCopyByCloudId: Map<String, PreservedCopyRef> = emptyMap(),
        deleteMode: DeleteMode = DeleteMode.CLOUD_ONLY,
        localAlreadyDeleted: Boolean = false,
        keepOutboxOnZeroSuccess: Boolean = false,
    ): CloudTrashOutcome {
        val targets = cloudEntities.distinctBy { it.cloudFileId }.map { entity ->
            val recordType = if (entity.mediaKind == MediaKind.VIDEO.name) {
                CloudRecordType.VIDEO
            } else {
                CloudRecordType.PIC
            }
            CloudDeleteTarget(id = entity.cloudFileId, type = recordType)
        }

        val engineName = cloudProvider.engineMode.name
        val owner = currentOwner() ?: return CloudTrashOutcome(emptyList(), listOf("登录已失效，请重新确认"))
        val payload = PendingCloudDeletePayload(
            owner = owner,
            targets = targets.map { PendingCloudTarget(id = it.id, wireType = it.type.wireValue) },
            engineMode = engineName,
            preservedCopyByCloudId = preservedCopyByCloudId,
            deleteMode = deleteMode.name,
            localAlreadyDeleted = localAlreadyDeleted,
        )
        val payloadJson = json.encodeToString(PendingCloudDeletePayload.serializer(), payload)
        val opId = db.pendingOperationDao().insert(
            PendingOperationEntity(
                unifiedId = primaryUnifiedId,
                opType = OP_TYPE_DELETE_CLOUD,
                state = STATE_IN_PROGRESS,
                payloadJson = payloadJson,
                retryCount = 0,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )

        // R2-NEW-4: Chunk cloud deletions so cooperative cancel stops remaining chunks cleanly
        // without ever queuing user-cancelled items into the background Outbox.
        val chunkSize = if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY) 5 else 20
        val chunks = targets.chunked(chunkSize)
        val succeededCloudIds = mutableListOf<String>()
        val failedCloudIds = LinkedHashSet<String>()
        val errorMessages = mutableListOf<String>()
        var cancelledCount = 0
        var processedCount = 0

        try {
            for ((chunkIdx, chunk) in chunks.withIndex()) {
                if (cancelRequested.get() || currentOwner() != owner || cloudProvider.engineMode.name != engineName) {
                    cancelledCount = targets.size - processedCount
                    break
                }
                _deleteProgress.value = DeleteProgressSnapshot(
                    phase = DeleteProgressPhase.DELETING_CLOUD,
                    completed = processedCount,
                    total = targets.size,
                )
                try {
                    val batchResult = cloudProvider.moveToTrash(chunk)
                    if (batchResult.succeededIds.isNotEmpty()) {
                        markCloudTrashedChunked(batchResult.succeededIds)
                        succeededCloudIds.addAll(batchResult.succeededIds)
                    }
                    val chunkSucceededSet = batchResult.succeededIds.toSet()
                    for (t in chunk) {
                        if (t.id !in chunkSucceededSet) {
                            failedCloudIds.add(t.id)
                        }
                    }
                    for (f in batchResult.failures) {
                        errorMessages.add("云端删除失败(${f.recordId}): ${f.message ?: "err=${f.errCode}"}")
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    for (t in chunk) {
                        failedCloudIds.add(t.id)
                    }
                    errorMessages.add("云端移入回收站失败：${e.message ?: "网络或鉴权异常"}")
                    // Keep remaining unexecuted chunks out of silent retries if cancelled or on hard auth error.
                    if (cancelRequested.get()) {
                        cancelledCount = targets.size - (processedCount + chunk.size)
                        break
                    }
                    // Queue remaining unexecuted chunks only when keepOutboxOnZeroSuccess (BOTH mode after local delete).
                    if (keepOutboxOnZeroSuccess) {
                        for (laterIdx in (chunkIdx + 1) until chunks.size) {
                            for (t in chunks[laterIdx]) {
                                failedCloudIds.add(t.id)
                            }
                        }
                    }
                    break
                }
                processedCount += chunk.size
                _deleteProgress.value = DeleteProgressSnapshot(
                    phase = DeleteProgressPhase.DELETING_CLOUD,
                    completed = processedCount,
                    total = targets.size,
                )
            }

            // Only retain genuinely FAILED (never user-cancelled!) targets in Outbox.
            val retryableTargets = payload.targets.filter { it.id in failedCloudIds }
            if (retryableTargets.isEmpty()) {
                db.pendingOperationDao().deleteById(opId)
            } else if (succeededCloudIds.isEmpty() && !keepOutboxOnZeroSuccess) {
                // P0-6: Complete failure before any cloud item was deleted -> delete Outbox entry
                // so user gets an honest failure notice and nothing silently fires later!
                db.pendingOperationDao().deleteById(opId)
            } else {
                val retryIds = retryableTargets.mapTo(HashSet()) { it.id }
                val shrunkPreserved = preservedCopyByCloudId.filterKeys { it in retryIds }
                val shrunkJson = json.encodeToString(
                    PendingCloudDeletePayload.serializer(),
                    payload.copy(targets = retryableTargets, preservedCopyByCloudId = shrunkPreserved),
                )
                db.pendingOperationDao().updatePayloadAndState(
                    opId = opId,
                    payloadJson = shrunkJson,
                    state = STATE_FAILED,
                    retryCount = 1,
                    updatedAtMs = System.currentTimeMillis(),
                )
            }

            return CloudTrashOutcome(
                succeededCloudIds = succeededCloudIds,
                errorMessages = errorMessages,
                cancelledCount = cancelledCount,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { db.pendingOperationDao().deleteById(opId) }
            throw e
        }
    }

    private suspend fun resolveLocalEntities(
        items: List<UnifiedMediaItem>,
    ): Pair<List<LocalMediaEntity>, Map<Long, String>> {
        val localDao = db.localMediaDao()
        val entities = LinkedHashMap<Long, LocalMediaEntity>()
        val unifiedIdByLocalId = HashMap<Long, String>()

        for (item in items) {
            val sha1 = item.sha1?.trim()?.lowercase()
            val resolved: List<LocalMediaEntity> = when (item.displayState) {
                DisplayState.BOTH -> {
                    val matched = if (!sha1.isNullOrEmpty()) {
                        localDao.getActiveBySha1(sha1).filter {
                            !it.isTrashed && it.sizeBytes == item.sizeBytes && !it.isSlimThumbnail
                        }
                    } else {
                        emptyList()
                    }
                    if (matched.isNotEmpty()) {
                        matched
                    } else {
                        // P0-4: NEVER blindly fall back to primaryLocalId on BOTH items if edited/drifted!
                        val candidate = item.primaryLocalId?.let { localDao.getById(it) }
                        if (candidate != null &&
                            !candidate.isTrashed &&
                            !candidate.isSlimThumbnail &&
                            candidate.sizeBytes == item.sizeBytes &&
                            (sha1.isNullOrEmpty() || candidate.sha1.equals(sha1, ignoreCase = true))
                        ) {
                            listOf(candidate)
                        } else {
                            emptyList()
                        }
                    }
                }
                DisplayState.CLOUD_ONLY -> {
                    // P0-3: Only resolve verified EXIF/MP4 slim thumbnails for CLOUD_ONLY items.
                    val candidate = item.primaryLocalId?.let { localDao.getById(it) }
                    if (candidate != null && !candidate.isTrashed && candidate.isSlimThumbnail) {
                        listOf(candidate)
                    } else {
                        emptyList()
                    }
                }
                DisplayState.LOCAL_ONLY -> {
                    val matched = if (!sha1.isNullOrEmpty()) {
                        localDao.getActiveBySha1(sha1).filter {
                            !it.isTrashed && it.sizeBytes == item.sizeBytes && !it.isSlimThumbnail
                        }
                    } else {
                        emptyList()
                    }
                    if (matched.isNotEmpty()) {
                        matched
                    } else {
                        listOfNotNull(
                            item.primaryLocalId?.let { localDao.getById(it) }
                                ?.takeIf { !it.isTrashed && !it.isSlimThumbnail },
                        )
                    }
                }
            }
            for (entity in resolved) {
                entities[entity.mediaStoreId] = entity
                unifiedIdByLocalId[entity.mediaStoreId] = item.unifiedId
            }
        }
        return entities.values.toList() to unifiedIdByLocalId
    }

    private suspend fun resolveCloudEntities(
        items: List<UnifiedMediaItem>,
    ): Pair<List<CloudMediaEntity>, Map<String, String>> {
        val cloudDao = db.cloudMediaDao()
        val entities = LinkedHashMap<String, CloudMediaEntity>()
        val unifiedIdByCloudId = HashMap<String, String>()

        for (item in items) {
            val sha1 = item.sha1?.trim()?.lowercase()
            val matched = if (!sha1.isNullOrEmpty()) {
                cloudDao.getActiveBySha1(sha1).filter { it.sizeBytes == item.sizeBytes }
            } else {
                emptyList()
            }
            val resolved = if (matched.isNotEmpty()) {
                matched
            } else {
                listOfNotNull(item.primaryCloudId?.let { cloudDao.getById(it) })
            }
            for (entity in resolved) {
                entities[entity.cloudFileId] = entity
                unifiedIdByCloudId[entity.cloudFileId] = item.unifiedId
            }
        }
        return entities.values.toList() to unifiedIdByCloudId
    }

    private fun queryLiveUriSizeBytes(uri: Uri): Long {
        LocalSlimmer.queryMediaStorePath(context, uri)?.let { path ->
            val file = File(path)
            if (file.exists() && file.isFile) {
                val len = file.length()
                if (len > 0L) return len
            }
        }
        val afdLen = runCatching {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()
        if (afdLen != null && afdLen > 0L) return afdLen
        return runCatching {
            contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.SIZE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
            }
        }.getOrNull() ?: -1L
    }

    private fun shouldUseDirectLocalDelete(): Boolean {
        val settings = settingsStore.current()
        return settings.useDirectDeleteIfGranted &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
    }

    private suspend fun deleteLocalRowsChunked(ids: List<Long>) {
        ids.chunked(SQL_IN_CHUNK_SIZE).forEach { chunk ->
            db.localMediaDao().deleteByIds(chunk)
        }
    }

    private suspend fun markCloudTrashedChunked(ids: List<String>) {
        ids.chunked(SQL_IN_CHUNK_SIZE).forEach { chunk ->
            db.cloudMediaDao().markTrashedByIds(chunk)
        }
    }

    private suspend fun updateSyncStatusChunked(unifiedIds: List<String>, status: SyncStatus) {
        unifiedIds.chunked(SQL_IN_CHUNK_SIZE).forEach { chunk ->
            db.unifiedMediaDao().updateSyncStatusBatch(chunk, status.name, null)
        }
    }

    private suspend fun resetSyncStatuses(unifiedIds: List<String>) {
        updateSyncStatusChunked(unifiedIds, SyncStatus.IDLE)
    }

    companion object {
        private const val MAX_TRASH_REQUEST_BATCH = 200
        private const val SQL_IN_CHUNK_SIZE = 500
        private const val MAX_OUTBOX_RETRIES = 5
        private const val COPY_BUFFER_BYTES = 256 * 1024
        private const val CLOUD_VERIFY_CONCURRENCY = 4
        private const val RELEASE_CHECKPOINT_BATCH = 15
        private const val STALE_IN_PROGRESS_MS = 2L * 60L * 1000L
        internal const val PRESERVED_LOCAL_FOLDER = "云翼本地保留"

        private const val OP_TYPE_DELETE_CLOUD = "DELETE_CLOUD"
        private const val STATE_IN_PROGRESS = "IN_PROGRESS"
        private const val STATE_FAILED = "FAILED"
        private const val STATE_ABORTED = "ABORTED"

        internal fun isPreservedLocalLocation(relativePath: String, bucketName: String): Boolean =
            relativePath.contains(PRESERVED_LOCAL_FOLDER) || bucketName == PRESERVED_LOCAL_FOLDER

        internal fun isStockSyncedFolder(relativePath: String, bucketName: String): Boolean {
            val rel = relativePath.trim().replace('\\', '/').lowercase()
            val bucket = bucketName.trim().lowercase()
            return rel.startsWith("dcim/camera") ||
                rel.startsWith("dcim/screenshots") ||
                rel.startsWith("dcim/screenrecorder") ||
                rel.startsWith("dcim/creative") ||
                rel.startsWith("pictures/gallery/owner") ||
                bucket == "camera" ||
                bucket == "screenshots" ||
                bucket == "snapshot" ||
                bucket == "screenrecorder" ||
                bucket == "creative" ||
                bucket == "相机" ||
                bucket == "截屏" ||
                bucket == "录屏" ||
                bucket == "屏幕录制" ||
                bucket == "创意"
        }
    }
}
