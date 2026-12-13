package com.midrive.gallery.data.sync

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.auth.MiAuthClient
import com.midrive.core.micloud.model.CloudDownloadSpec
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudException
import com.midrive.core.micloud.model.CloudItem
import com.midrive.core.micloud.model.CloudQuota
import com.midrive.core.micloud.model.CloudRecordType
import com.midrive.core.micloud.model.CloudTrashItem
import com.midrive.core.micloud.model.LoginBootstrapParams
import com.midrive.core.micloud.model.MiAuthSession
import com.midrive.core.micloud.model.QrLoginChallenge
import com.midrive.gallery.data.auth.SecureTokenStore
import com.midrive.gallery.data.local.db.AppDatabase
import com.midrive.gallery.data.local.db.CloudMediaEntity
import com.midrive.gallery.data.local.db.LocalMediaEntity
import com.midrive.gallery.data.local.db.UnifiedMediaEntity
import com.midrive.gallery.data.local.db.toDomain
import com.midrive.gallery.data.local.mediastore.DateTakenParser
import com.midrive.gallery.data.local.mediastore.IncrementalSha1Hasher
import com.midrive.gallery.data.local.mediastore.MediaStoreScanner
import com.midrive.gallery.data.local.mediastore.MotionPhotoParser
import com.midrive.gallery.data.media.CloudThumbnailFetcher
import com.midrive.gallery.data.media.LocalSlimmer
import com.midrive.gallery.data.media.ThumbnailGenerator
import com.midrive.gallery.data.settings.SettingsStore
import com.midrive.gallery.domain.AccountUiState
import com.midrive.gallery.domain.AlbumSummary
import com.midrive.gallery.domain.AppSettings
import com.midrive.gallery.domain.DeleteExecutionResult
import com.midrive.gallery.domain.DeleteMode
import com.midrive.gallery.domain.DeletePlan
import com.midrive.gallery.domain.DeleteProgressSnapshot
import com.midrive.gallery.domain.DisplayFilter
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.GalleryRepositoryApi
import com.midrive.gallery.domain.MediaCounts
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.SyncProgressSnapshot
import com.midrive.gallery.domain.SyncStatus
import com.midrive.gallery.domain.UnifiedMediaItem
import com.midrive.gallery.domain.UploadExclusionEntry
import com.midrive.gallery.rust.RustCloudStorageProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal enum class UploadItemOutcome {
    UPLOADED,
    ALREADY_BACKED_UP,
    SKIPPED,
    SKIPPED_OFFICIAL_THUMBNAIL,
    FAILED,
}

/**
 * Primary repository implementing [GalleryRepositoryApi].
 * Coordinates local MediaStore scanning, background incremental SHA-1 hashing, dual-engine
 * Xiaomi Cloud Gallery / Xiaomi Cloud Drive index syncing (with resumable 100K backfill),
 * thumbnail generation/upload, original download with SHA-1 verification, and safe 3-way deletion.
 */
class GalleryRepositoryImpl(
    private val context: Context,
    private val db: AppDatabase,
    private val authClient: MiAuthClient,
    private val cloudProvider: CloudStorageProvider,
    private val secureTokenStore: SecureTokenStore,
    private val settingsStore: SettingsStore,
    private val mediaStoreScanner: MediaStoreScanner,
    private val sha1Hasher: IncrementalSha1Hasher,
    private val reconciler: UnifiedReconciler,
    private val thumbnailGenerator: ThumbnailGenerator,
    private val safeDeleteCoordinator: SafeDeleteCoordinator,
    private val syncNotificationManager: SyncNotificationManager = SyncNotificationManager(context.applicationContext),
    private val onClearCoilCaches: () -> Unit = {},
) : GalleryRepositoryApi {

    private val appContext = context.applicationContext
    private val contentResolver = appContext.contentResolver
    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _accountState = MutableStateFlow(AccountUiState())
    override val accountState: StateFlow<AccountUiState> = _accountState.asStateFlow()

    private val _syncProgress = MutableStateFlow(SyncProgressSnapshot())
    override val syncProgress: StateFlow<SyncProgressSnapshot> = _syncProgress.asStateFlow()

    override val deleteProgress: StateFlow<DeleteProgressSnapshot?> = safeDeleteCoordinator.deleteProgress

    override val settings: StateFlow<AppSettings> = settingsStore.settings

    private val pendingSmsBootstraps = ConcurrentHashMap<String, LoginBootstrapParams>()
    private val refreshMutex = Mutex()
    private val uploadMutex = Mutex()
    private val downloadMutex = Mutex()
    private val hashingMutex = Mutex()
    private val backfillMutex = Mutex()
    private val externalUploadActive = AtomicBoolean(false)
    private val hashingJobLock = Any()
    private var hashingJob: Job? = null
    private var backfillJob: Job? = null
    private val lastCloudSyncGeneration = AtomicLong(0L)

    init {
        val restored = cloudProvider.currentSession() ?: secureTokenStore.loadSession()
        if (restored != null) {
            if (cloudProvider.currentSession() == null) {
                cloudProvider.updateSession(restored)
            }
            _accountState.value = AccountUiState(
                isLoggedIn = true,
                userId = restored.userId,
                hasLongLivedPassToken = restored.hasLongLivedToken,
            )
            val cachedSyncMs = settingsStore.getLastCloudSyncTimeMs(cloudProvider.engineMode)
            if (cachedSyncMs > 0L) {
                _syncProgress.update { it.copy(lastSyncTimeMs = cachedSyncMs) }
            }
        }
        // Recover any DELETING_* rows stranded by process death while Android's Trash dialog was open.
        repositoryScope.launch {
            runCatching { db.unifiedMediaDao().resetStuckDeletingStatuses() }
        }
        // Mirror live batch delete / local-space-release progress directly into Android Notification Shade.
        repositoryScope.launch {
            safeDeleteCoordinator.deleteProgress.collect { snap ->
                if (snap != null && safeDeleteCoordinator.isDeleteActive) {
                    syncNotificationManager.showReleaseProgress(snap)
                }
            }
        }
    }

    internal fun onSessionRefreshed(session: MiAuthSession) {
        val active = cloudProvider.currentSession() ?: return
        if (active.userId != session.userId) return
        _accountState.update { current ->
            if (!current.isLoggedIn && cloudProvider.currentSession() == null) return@update current
            current.copy(
                isLoggedIn = true,
                userId = session.userId,
                hasLongLivedPassToken = session.hasLongLivedToken,
                sessionExpired = false,
            )
        }
    }

    override fun observeMediaCounts(): Flow<MediaCounts> =
        db.unifiedMediaDao().observeCounts()
            .conflate()
            .map { it.toDomain() }
            .flowOn(Dispatchers.Default)

    override fun observeTimelineItems(filter: DisplayFilter): Flow<List<UnifiedMediaItem>> {
        val flow = when (filter) {
            DisplayFilter.ALL -> db.unifiedMediaDao().observeAll()
            DisplayFilter.BOTH -> db.unifiedMediaDao().observeByDisplayState(DisplayState.BOTH.name)
            DisplayFilter.LOCAL_ONLY -> db.unifiedMediaDao().observeByDisplayState(DisplayState.LOCAL_ONLY.name)
            DisplayFilter.CLOUD_ONLY -> db.unifiedMediaDao().observeByDisplayState(DisplayState.CLOUD_ONLY.name)
        }
        return flow
            .conflate()
            .map { list -> list.map { it.toDomain() } }
            .flowOn(Dispatchers.Default)
    }

    override fun observeAlbumSummaries(): Flow<List<AlbumSummary>> =
        combine(
            db.unifiedMediaDao().observeAll(),
            settingsStore.settings.map { it.selectedBackupBuckets }.distinctUntilChanged(),
        ) { entities, selectedBuckets ->
            val domainItems = entities
                .filterNot { it.displayState == DisplayState.LOCAL_ONLY.name && it.isSlimThumbnail }
                .map { it.toDomain() }
            domainItems
                .groupBy { it.bucketName.ifBlank { "未分类" } }
                .map { (bucket, group) ->
                    var localCount = 0
                    var cloudCount = 0
                    var bothCount = 0
                    var releasableLocalBytes = 0L
                    var coverItem: UnifiedMediaItem? = null
                    for (item in group) {
                        when (item.displayState) {
                            DisplayState.LOCAL_ONLY -> localCount++
                            DisplayState.CLOUD_ONLY -> cloudCount++
                            DisplayState.BOTH -> {
                                localCount++
                                cloudCount++
                                bothCount++
                                releasableLocalBytes += item.sizeBytes.coerceAtLeast(0L)
                            }
                        }
                        if (coverItem == null || item.takenTimeMs > coverItem.takenTimeMs) {
                            coverItem = item
                        }
                    }
                    AlbumSummary(
                        bucketName = bucket,
                        totalCount = group.size,
                        localCount = localCount,
                        cloudCount = cloudCount,
                        coverItem = coverItem,
                        isBackupSelected = bucket in selectedBuckets,
                        bothCount = bothCount,
                        releasableLocalBytes = releasableLocalBytes,
                    )
                }
                .sortedWith(
                    compareBy<AlbumSummary> { if (it.bucketName.equals("Camera", ignoreCase = true)) 0 else 1 }
                        .thenByDescending { it.totalCount }
                        .thenBy { it.bucketName.lowercase() },
                )
        }
            .conflate()
            .flowOn(Dispatchers.Default)

    override fun observeAlbumItems(
        bucketName: String,
        filter: DisplayFilter,
    ): Flow<List<UnifiedMediaItem>> {
        val flow = when (filter) {
            DisplayFilter.ALL -> db.unifiedMediaDao().observeByBucket(bucketName)
            DisplayFilter.BOTH -> db.unifiedMediaDao()
                .observeByBucketAndDisplayState(bucketName, DisplayState.BOTH.name)
            DisplayFilter.LOCAL_ONLY -> db.unifiedMediaDao()
                .observeByBucketAndDisplayState(bucketName, DisplayState.LOCAL_ONLY.name)
            DisplayFilter.CLOUD_ONLY -> db.unifiedMediaDao()
                .observeByBucketAndDisplayState(bucketName, DisplayState.CLOUD_ONLY.name)
        }
        return flow
            .conflate()
            .map { list -> list.map { it.toDomain() } }
            .flowOn(Dispatchers.Default)
    }

    override fun observeExclusionList(): Flow<List<UploadExclusionEntry>> =
        db.uploadExclusionDao().observeAll().map { list -> list.map { it.toDomain() } }

    override fun observePendingOperationCount(): Flow<Int> =
        db.pendingOperationDao().observeActiveCount()

    override suspend fun getItemById(unifiedId: String): UnifiedMediaItem? =
        withContext(Dispatchers.IO) {
            db.unifiedMediaDao().getById(unifiedId)?.toDomain()
        }

    // -------------------------------------------------------------------------
    // Authentication
    // -------------------------------------------------------------------------

    override suspend fun loginWithCookies(
        userId: String,
        serviceToken: String,
        passToken: String?,
        slh: String?,
        ph: String?,
    ): Result<AccountUiState> = withContext(Dispatchers.IO) {
        val cleanUserId = userId.trim()
        val cleanServiceToken = serviceToken.trim()
        if (cleanUserId.isEmpty() || cleanServiceToken.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("userId 和 serviceToken 不能为空"))
        }

        prepareLogin(cleanUserId)
        val previousSession = cloudProvider.currentSession()
        val session = MiAuthSession(
            userId = cleanUserId,
            serviceToken = cleanServiceToken,
            passToken = passToken?.trim()?.takeIf { it.isNotEmpty() },
            deviceId = secureTokenStore.getOrCreateDeviceId(),
            deviceFingerprint = secureTokenStore.getOrCreateDeviceFingerprint(),
            slh = slh?.trim()?.takeIf { it.isNotEmpty() },
            ph = ph?.trim()?.takeIf { it.isNotEmpty() },
            serviceTokenIssuedAtMs = System.currentTimeMillis(),
        )

        cloudProvider.updateSession(session)
        try {
            val quota = cloudProvider.getQuota()
            val effectiveSession = cloudProvider.currentSession() ?: session
            secureTokenStore.saveSession(effectiveSession)
            val newState = AccountUiState(
                isLoggedIn = true,
                userId = effectiveSession.userId,
                hasLongLivedPassToken = effectiveSession.hasLongLivedToken,
                quota = quota,
                e2eeWarning = quota.e2eeEnabled,
                sessionExpired = false,
            )
            _accountState.value = newState
            Result.success(newState)
        } catch (e: CloudException.E2eeUnsupported) {
            val effectiveSession = cloudProvider.currentSession() ?: session
            secureTokenStore.saveSession(effectiveSession)
            val newState = AccountUiState(
                isLoggedIn = true,
                userId = effectiveSession.userId,
                hasLongLivedPassToken = effectiveSession.hasLongLivedToken,
                quota = null,
                e2eeWarning = true,
                sessionExpired = false,
            )
            _accountState.value = newState
            Result.success(newState)
        } catch (e: Exception) {
            cloudProvider.updateSession(previousSession)
            Result.failure(e)
        }
    }

    override suspend fun requestSmsCode(phone11: String): Result<Int> = withContext(Dispatchers.IO) {
        val cleanPhone = phone11.trim()
        if (cleanPhone.length != 11 || !cleanPhone.all { it.isDigit() }) {
            return@withContext Result.failure(IllegalArgumentException("请输入 11 位手机号码"))
        }
        runCatching {
            val deviceId = secureTokenStore.getOrCreateDeviceId()
            val fingerprint = secureTokenStore.getOrCreateDeviceFingerprint()
            val (bootstrap, challenge) = authClient.sendSmsCode(cleanPhone, deviceId, fingerprint)
            pendingSmsBootstraps[cleanPhone] = bootstrap
            val captchaUrl = challenge.captchaUrl
            if (!captchaUrl.isNullOrBlank()) {
                throw CloudException.VerificationRequired(
                    notificationUrl = captchaUrl,
                    message = "需要完成图形验证，请使用网页登录或扫码登录",
                )
            }
            challenge.cooldownSec.coerceAtLeast(60)
        }
    }

    override suspend fun verifySmsLogin(phone11: String, code: String): Result<AccountUiState> =
        withContext(Dispatchers.IO) {
            val cleanPhone = phone11.trim()
            val cleanCode = code.trim()
            val bootstrap = pendingSmsBootstraps[cleanPhone]
                ?: return@withContext Result.failure(IllegalStateException("请先获取短信验证码"))
            runCatching {
                val deviceId = secureTokenStore.getOrCreateDeviceId()
                val fingerprint = secureTokenStore.getOrCreateDeviceFingerprint()
                val session = authClient.verifySmsCode(
                    cleanPhone,
                    cleanCode,
                    bootstrap,
                    deviceId,
                    fingerprint,
                )
                pendingSmsBootstraps.remove(cleanPhone)
                finalizeAuthenticatedSession(session)
            }
        }

    override suspend fun startQrLogin(): Result<Pair<String, suspend () -> Result<AccountUiState>>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val deviceId = secureTokenStore.getOrCreateDeviceId()
                val fingerprint = secureTokenStore.getOrCreateDeviceFingerprint()
                val challenge: QrLoginChallenge = authClient.createQrLoginChallenge(deviceId, fingerprint)
                val awaitCompletion: suspend () -> Result<AccountUiState> = {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val session = authClient.pollQrLogin(challenge, deviceId, fingerprint)
                            finalizeAuthenticatedSession(session)
                        }
                    }
                }
                challenge.qrContentUrl to awaitCompletion
            }
        }

    private suspend fun prepareLogin(userId: String) {
        val current = cloudProvider.currentSession()
        if (current?.userId == userId) return
        if (current != null) {
            logout()
        } else {
            // Also recover a cleanup interrupted by process death after credentials were cleared.
            safeDeleteCoordinator.clearPendingBatchesForSessionChange()
            refreshMutex.withLock {
                settingsStore.resetAccountSettings()
                db.cloudMediaDao().deleteAll()
                db.pendingOperationDao().deleteAll()
                settingsStore.clearCloudSyncCache()
                clearThumbnailCache()
                reconciler.reconcile()
            }
        }
    }

    private suspend fun finalizeAuthenticatedSession(session: MiAuthSession): AccountUiState {
        prepareLogin(session.userId)
        secureTokenStore.saveSession(session)
        cloudProvider.updateSession(session)
        var quota: CloudQuota? = null
        var e2eeWarning = false
        try {
            quota = cloudProvider.getQuota()
            e2eeWarning = quota.e2eeEnabled
        } catch (_: CloudException.E2eeUnsupported) {
            e2eeWarning = true
        } catch (_: Exception) {
            // Keep login successful even if quota fetch transiently fails.
        }
        val latest = cloudProvider.currentSession() ?: session
        secureTokenStore.saveSession(latest)
        val uiState = AccountUiState(
            isLoggedIn = true,
            userId = latest.userId,
            hasLongLivedPassToken = latest.hasLongLivedToken,
            quota = quota,
            e2eeWarning = e2eeWarning,
            sessionExpired = false,
        )
        _accountState.value = uiState
        return uiState
    }

    override suspend fun refreshQuota(): Result<CloudQuota> = withContext(Dispatchers.IO) {
        if (cloudProvider.currentSession() == null) {
            return@withContext Result.failure(CloudException.Unauthorized())
        }
        try {
            val quota = cloudProvider.getQuota()
            _accountState.update {
                it.copy(
                    quota = quota,
                    e2eeWarning = quota.e2eeEnabled,
                    sessionExpired = false,
                )
            }
            Result.success(quota)
        } catch (e: CloudException.Unauthorized) {
            _accountState.update { it.copy(sessionExpired = true) }
            Result.failure(e)
        } catch (e: CloudException.E2eeUnsupported) {
            _accountState.update { it.copy(e2eeWarning = true) }
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun cancelAndJoinBackfillJob() {
        val jobToStop = synchronized(hashingJobLock) {
            backfillJob.also { backfillJob = null }
        }
        jobToStop?.cancel()
        runCatching { jobToStop?.join() }
    }

    private suspend fun cancelAndJoinHashingJob() {
        val jobToStop = synchronized(hashingJobLock) {
            hashingJob.also { hashingJob = null }
        }
        jobToStop?.cancel()
        runCatching { jobToStop?.join() }
    }

    override suspend fun logout() = withContext(Dispatchers.IO) {
        // Clear session immediately so in-flight network calls see logged-out state right away,
        // then serialize DB/settings wipe under refreshMutex so no concurrent refresh repopulates cloud_media.
        AutoBackupWorker.cancelAll(appContext)
        secureTokenStore.clearSession()
        cloudProvider.updateSession(null)
        settingsStore.resetAccountSettings()
        clearThumbnailCache()
        pendingSmsBootstraps.clear()
        safeDeleteCoordinator.clearPendingBatchesForSessionChange()
        cancelAndJoinBackfillJob()
        cancelAndJoinHashingJob()
        refreshMutex.withLock {
            cancelAndJoinBackfillJob()
            runCatching {
                val cm = android.webkit.CookieManager.getInstance()
                cm.removeAllCookies(null)
                cm.flush()
            }
            runCatching {
                android.webkit.WebStorage.getInstance().deleteAllData()
            }
            db.cloudMediaDao().deleteAll()
            db.pendingOperationDao().deleteAll()
            settingsStore.clearCloudSyncCache()
            reconciler.reconcile()
            _accountState.value = AccountUiState()
            _syncProgress.update {
                it.copy(
                    isSyncingCloudIndex = false,
                    isBackfillingCloud = false,
                    syncedCloudCount = 0,
                    cloudBackfillTotalEstimate = 0,
                    isUploading = false,
                    currentUploadFileName = null,
                    currentUploadProgress = 0f,
                    pendingUploadCount = 0,
                    lastSyncTimeMs = null,
                    lastError = null,
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // Dual Engine Switching
    // -------------------------------------------------------------------------

    override suspend fun switchCloudEngine(mode: CloudEngineMode) = withContext(Dispatchers.IO) {
        if (settingsStore.current().cloudEngineMode == mode) {
            return@withContext
        }
        safeDeleteCoordinator.clearPendingBatchesForSessionChange()
        refreshMutex.withLock {
            if (settingsStore.current().cloudEngineMode == mode) {
                return@withLock
            }
            // Cancel backfill INSIDE refreshMutex so no in-flight refresh can respawn backfill before clearAll.
            cancelAndJoinBackfillJob()
            // A new destination requires fresh consent before any automatic uploads.
            AutoBackupWorker.cancelAll(appContext)
            settingsStore.update { it.copy(cloudEngineMode = mode, autoBackupEnabled = false) }
            settingsStore.clearCloudSyncCache(mode)
            db.cloudMediaDao().clearAll()
            db.pendingOperationDao().deleteAll()
            reconciler.reconcile()
            _syncProgress.update {
                it.copy(
                    isBackfillingCloud = false,
                    syncedCloudCount = 0,
                    cloudBackfillTotalEstimate = 0,
                    lastSyncTimeMs = null,
                    lastError = null,
                )
            }
        }
        if (cloudProvider.currentSession() != null) {
            triggerFullRefresh(includeCloud = true, forceCloudSync = true)
        }
    }

    // -------------------------------------------------------------------------
    // Scan / Sync / Backup / Download
    // -------------------------------------------------------------------------

    override suspend fun triggerFullRefresh(
        includeCloud: Boolean,
        forceCloudSync: Boolean,
    ) = withContext(Dispatchers.IO) {
        var localScanSucceeded = false
        refreshMutex.withLock {
            // Step 1: Local MediaStore scan FIRST so local photos pop onto screen immediately.
            _syncProgress.update { it.copy(isScanningLocal = true, lastError = null) }
            try {
                val needsSlimMetadataRescan = settingsStore.getSlimScanSchemaVersion() < SLIM_SCAN_SCHEMA_VERSION
                val scanResult = mediaStoreScanner.scan(
                    onFirstBatchReady = { reconciler.reconcile() },
                    forceRescanSlimMetadata = needsSlimMetadataRescan,
                )
                if (!scanResult.permissionMissing && needsSlimMetadataRescan) {
                    settingsStore.setSlimScanSchemaVersion(SLIM_SCAN_SCHEMA_VERSION)
                }
                _syncProgress.update { it.copy(scannedLocalCount = scanResult.scannedCount) }
                reconciler.reconcile()
                localScanSucceeded = !scanResult.permissionMissing
            } catch (e: Exception) {
                _syncProgress.update { it.copy(lastError = "扫描本地相册失败：${e.message}") }
            } finally {
                _syncProgress.update { it.copy(isScanningLocal = false) }
            }

            // Step 2: Cloud index sync (skip on cold start if local cloud cache is already fresh!).
            if (includeCloud && cloudProvider.currentSession() != null) {
                val activeEngine = cloudProvider.engineMode
                val lastSyncedMs = settingsStore.getLastCloudSyncTimeMs(activeEngine)
                val hasCachedCloud = db.cloudMediaDao().countActive() > 0
                val isCacheFresh = hasCachedCloud &&
                    lastSyncedMs > 0L &&
                    (System.currentTimeMillis() - lastSyncedMs) < STARTUP_CLOUD_FRESHNESS_MS

                if (forceCloudSync || !isCacheFresh) {
                    syncCloudIndexInternal()
                }
            }

            // Refresh pending upload estimate immediately.
            updatePendingUploadCount()
        }

        // Step 3: Launch incremental SHA-1 hashing quietly in background without blocking refresh.
        if (localScanSucceeded) {
            scheduleBackgroundHashing()
        }
    }

    private fun scheduleBackgroundHashing() {
        synchronized(hashingJobLock) {
            if (hashingJob?.isActive == true) {
                return
            }
            hashingJob = repositoryScope.launch {
                try {
                    runIncrementalHashingInternal()
                    updatePendingUploadCount()
                } catch (_: CancellationException) {
                    // Normal cancellation.
                } catch (_: Exception) {
                    // Background hashing is best-effort; never fail foreground refresh.
                }
            }
        }
    }

    internal suspend fun scanLocalAndHashForAutoBackup() = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            _syncProgress.update { it.copy(isScanningLocal = true) }
            try {
                val needsSlimMetadataRescan = settingsStore.getSlimScanSchemaVersion() < SLIM_SCAN_SCHEMA_VERSION
                val scanResult = mediaStoreScanner.scan(
                    forceRescanSlimMetadata = needsSlimMetadataRescan,
                )
                if (!scanResult.permissionMissing && needsSlimMetadataRescan) {
                    settingsStore.setSlimScanSchemaVersion(SLIM_SCAN_SCHEMA_VERSION)
                }
                reconciler.reconcile()
            } finally {
                _syncProgress.update { it.copy(isScanningLocal = false) }
            }
            runIncrementalHashingInternal()
            updatePendingUploadCount()
        }
    }

    private suspend fun syncCloudIndexInternal() {
        val expectedUserId = cloudProvider.currentSession()?.userId ?: return
        val activeEngine = cloudProvider.engineMode
        fun isSameSessionAndEngine(): Boolean =
            cloudProvider.currentSession()?.userId == expectedUserId &&
                cloudProvider.engineMode == activeEngine

        _syncProgress.update { it.copy(isSyncingCloudIndex = true) }
        try {
            // Replay any previously interrupted cloud deletions before scanning.
            safeDeleteCoordinator.retryPendingCloudDeletes()
            if (!isSameSessionAndEngine()) return

            val syncGeneration = nextCloudSyncGeneration()
            when (activeEngine) {
                CloudEngineMode.XIAOMI_GALLERY -> {
                    syncXiaomiGalleryIndex(syncGeneration, expectedUserId)
                }
                CloudEngineMode.XIAOMI_DRIVE -> {
                    val rootFolderName = settingsStore.current().backupRootFolderName
                    val (scannedItems, thumbMap) = scanCloudBackupRoot(rootFolderName, syncGeneration)
                    if (!isSameSessionAndEngine()) return
                    reconciler.applyCloudScanAndReconcile(
                        scannedCloudItems = scannedItems,
                        cloudThumbBySha1 = thumbMap,
                        syncGeneration = syncGeneration,
                    )
                }
            }
            if (!isSameSessionAndEngine()) return

            // Refresh quota best-effort.
            runCatching {
                val quota = cloudProvider.getQuota()
                if (isSameSessionAndEngine()) {
                    _accountState.update {
                        it.copy(
                            quota = quota,
                            e2eeWarning = quota.e2eeEnabled,
                            sessionExpired = false,
                        )
                    }
                }
            }

            if (!isSameSessionAndEngine()) return
            val syncedAtMs = System.currentTimeMillis()
            settingsStore.setLastCloudSyncTimeMs(activeEngine, syncedAtMs)
            _syncProgress.update {
                it.copy(
                    lastSyncTimeMs = syncedAtMs,
                    lastError = null,
                )
            }
        } catch (e: EmptyCloudCircuitBreakerException) {
            _syncProgress.update { it.copy(lastError = e.message) }
        } catch (e: CloudException.Unauthorized) {
            if (cloudProvider.currentSession()?.userId == expectedUserId) {
                _accountState.update { it.copy(sessionExpired = true) }
            }
            _syncProgress.update { it.copy(lastError = e.message) }
        } catch (e: CloudException.E2eeUnsupported) {
            if (cloudProvider.currentSession()?.userId == expectedUserId) {
                _accountState.update { it.copy(e2eeWarning = true) }
            }
            _syncProgress.update { it.copy(lastError = e.message) }
        } catch (e: Exception) {
            _syncProgress.update { it.copy(lastError = "同步云端索引失败：${e.message ?: "网络异常"}") }
        } finally {
            _syncProgress.update { it.copy(isSyncingCloudIndex = false) }
        }
    }

    private suspend fun resolveGalleryAlbumMap(): Map<String, String> {
        val albumMap = HashMap<String, String>()
        albumMap[GALLERY_CAMERA_ALBUM_ID] = "Camera"
        albumMap["2"] = "Screenshots"

        val nowMs = System.currentTimeMillis()
        val cachedAlbums = settingsStore.getGalleryAlbumMapCache()
        val isAlbumCacheFresh = cachedAlbums.isNotEmpty() &&
            (nowMs - settingsStore.getGalleryAlbumCacheTimeMs()) < ALBUM_CACHE_TTL_MS

        if (isAlbumCacheFresh) {
            albumMap.putAll(cachedAlbums)
            albumMap[GALLERY_CAMERA_ALBUM_ID] = "Camera"
            albumMap["2"] = "Screenshots"
            return albumMap
        }

        try {
            // P1-1: Paginate ALL album pages (not just page 1).
            for (albumPageNo in 1..GALLERY_ALBUM_MAX_PAGES) {
                currentCoroutineContext().ensureActive()
                val albumPage = cloudProvider.listChildren(
                    parentId = CloudStorageProvider.ROOT_FOLDER_ID,
                    pageNo = albumPageNo,
                    limit = GALLERY_LIST_PAGE_LIMIT,
                    foldersOnly = true,
                )
                for (album in albumPage.items) {
                    if (album.isFolder && album.name.isNotBlank()) {
                        albumMap[album.id] = album.name
                    }
                }
                if (!albumPage.hasMore || albumPage.items.isEmpty()) break
            }
            // Force Xiaomi system Camera ("1") and Screenshots ("2", often server-named "snapshot"/"截屏")
            // to align with local Android MediaStore bucket names.
            albumMap[GALLERY_CAMERA_ALBUM_ID] = "Camera"
            albumMap["2"] = "Screenshots"
            settingsStore.saveGalleryAlbumMapCache(albumMap, nowMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudException.Unauthorized) {
            throw e
        } catch (e: CloudException.E2eeUnsupported) {
            throw e
        } catch (_: Exception) {
            albumMap.putAll(cachedAlbums)
            albumMap[GALLERY_CAMERA_ALBUM_ID] = "Camera"
            albumMap["2"] = "Screenshots"
        }
        return albumMap
    }

    private fun resolveGalleryBucketName(albumMap: Map<String, String>, parentId: String): String {
        val mapped = albumMap[parentId]?.takeIf { it.isNotBlank() }
        if (mapped != null) return mapped
        return when (parentId) {
            "", "0", GALLERY_CAMERA_ALBUM_ID -> "Camera"
            "2" -> "Screenshots"
            else -> "Album_$parentId"
        }
    }

    private suspend fun syncXiaomiGalleryIndex(syncGeneration: Long, expectedUserId: String) {
        val existingActive = db.cloudMediaDao().getAllActive()
        val previousCloudCount = existingActive.size
        val existingCloudIds = existingActive.mapTo(HashSet(existingActive.size.coerceAtLeast(16))) {
            it.cloudFileId
        }
        val isIncrementalDelta = existingCloudIds.isNotEmpty()
        val albumMap = resolveGalleryAlbumMap()

        var totalFetched = 0
        var completedFullScan = false
        var lastFetchedPage = 0
        var reachedForegroundPageCapWithMoreNew = false

        // Phase 1: Fast foreground delta sync (keeps startup & pull-to-refresh snappy!).
        for (pageNo in 1..GALLERY_FOREGROUND_DELTA_MAX_PAGES) {
            currentCoroutineContext().ensureActive()
            if (cloudProvider.engineMode != CloudEngineMode.XIAOMI_GALLERY ||
                cloudProvider.currentSession()?.userId != expectedUserId
            ) {
                return
            }
            val page = cloudProvider.listChildren(
                parentId = CloudStorageProvider.ROOT_FOLDER_ID,
                pageNo = pageNo,
                limit = GALLERY_LIST_PAGE_LIMIT,
                foldersOnly = false,
            )
            if (cloudProvider.engineMode != CloudEngineMode.XIAOMI_GALLERY ||
                cloudProvider.currentSession()?.userId != expectedUserId
            ) {
                return
            }
            lastFetchedPage = pageNo

            val pageEntities = page.items
                .filter { !it.isFolder && it.isMedia }
                .map { item ->
                    val bucketName = resolveGalleryBucketName(albumMap, item.parentId)
                    toCloudMediaEntity(
                        item = item,
                        bucketName = bucketName,
                        cloudPath = "/XiaomiGallery/$bucketName/${item.name}",
                        thumbMap = emptyMap(),
                        syncGeneration = syncGeneration,
                    )
                }

            var newItemsOnPage = 0
            if (pageEntities.isNotEmpty()) {
                for (entity in pageEntities) {
                    if (entity.cloudFileId !in existingCloudIds) {
                        newItemsOnPage++
                    }
                }
                totalFetched += pageEntities.size
                // Immediate reconcile on page 1 for instant UI; batch-upsert pages 2..N to avoid 20K churn!
                if (pageNo == 1) {
                    reconciler.upsertCloudPageAndReconcile(pageEntities)
                } else {
                    reconciler.upsertCloudPagesOnly(pageEntities)
                }
                val currentCount = maxOf(previousCloudCount, db.cloudMediaDao().countActive())
                val estTotal = page.totalCount.toInt().takeIf { it > 0 } ?: 0
                _syncProgress.update {
                    it.copy(
                        syncedCloudCount = currentCount,
                        cloudBackfillTotalEstimate = maxOf(it.cloudBackfillTotalEstimate, estTotal),
                    )
                }
            }

            if (!page.hasMore || page.items.isEmpty()) {
                completedFullScan = !page.hasMore
                break
            }

            if (isIncrementalDelta && newItemsOnPage == 0) {
                completedFullScan = false
                break
            }

            if (pageNo == GALLERY_FOREGROUND_DELTA_MAX_PAGES && newItemsOnPage > 0 && page.hasMore) {
                reachedForegroundPageCapWithMoreNew = true
            }
        }

        if (cloudProvider.engineMode != CloudEngineMode.XIAOMI_GALLERY ||
            cloudProvider.currentSession()?.userId != expectedUserId
        ) {
            return
        }

        // Stop any older background backfill BEFORE pruning stale rows or resetting checkpoints.
        if (completedFullScan) {
            cancelAndJoinBackfillJob()
        }

        reconciler.finalizeCloudSyncAndReconcile(
            syncGeneration = syncGeneration,
            fetchedCount = totalFetched,
            previousCloudCount = previousCloudCount,
            completedFullScan = completedFullScan,
        )

        val nowMs = System.currentTimeMillis()
        if (completedFullScan) {
            settingsStore.setGalleryBackfillNextPage(0)
            settingsStore.setGalleryFullReconcileSyncGen(0L)
            settingsStore.setGalleryBackfillFetchedCount(0)
            settingsStore.setGalleryLastFullReconcileMs(nowMs)
            _syncProgress.update {
                it.copy(
                    isBackfillingCloud = false,
                    syncedCloudCount = db.cloudMediaDao().countActive(),
                    cloudBackfillTotalEstimate = 0,
                )
            }
            return
        }

        // Phase 2: Resumable background full-library backfill (no 2,000-item ceiling — indexes all 20K–200K items!)
        // If a backfill coroutine is already actively running, do NOT overwrite its persisted SettingsStore checkpoints!
        val backfillAlreadyActive = synchronized(hashingJobLock) { backfillJob?.isActive == true }
        if (backfillAlreadyActive) return

        val savedNextPage = settingsStore.getGalleryBackfillNextPage()
        val persistedReconcileGen = settingsStore.getGalleryFullReconcileSyncGen().takeIf { it > 0L }
        val needsPeriodicFullReconcile = savedNextPage == 0 &&
            (nowMs - settingsStore.getGalleryLastFullReconcileMs()) >= FULL_RECONCILE_INTERVAL_MS

        val resumeStartPage = when {
            needsPeriodicFullReconcile -> lastFetchedPage + 1
            reachedForegroundPageCapWithMoreNew -> lastFetchedPage + 1
            savedNextPage > 0 -> maxOf(savedNextPage, lastFetchedPage + 1)
            else -> 0
        }

        if (resumeStartPage > 0) {
            val effectiveFullReconcileGen = when {
                needsPeriodicFullReconcile -> {
                    settingsStore.setGalleryFullReconcileSyncGen(syncGeneration)
                    settingsStore.setGalleryBackfillFetchedCount(totalFetched)
                    syncGeneration
                }
                reachedForegroundPageCapWithMoreNew -> null
                else -> persistedReconcileGen
            }
            val initialFetchedCount = if (needsPeriodicFullReconcile || reachedForegroundPageCapWithMoreNew) {
                totalFetched
            } else {
                settingsStore.getGalleryBackfillFetchedCount()
            }
            settingsStore.setGalleryBackfillNextPage(resumeStartPage)
            launchGalleryBackfillIfNeeded(
                albumMap = albumMap,
                startPage = resumeStartPage,
                fullReconcileSyncGen = effectiveFullReconcileGen,
                initialFetchedCount = initialFetchedCount,
            )
        }
    }

    private fun launchGalleryBackfillIfNeeded(
        albumMap: Map<String, String>,
        startPage: Int,
        fullReconcileSyncGen: Long?,
        initialFetchedCount: Int = 0,
    ) {
        synchronized(hashingJobLock) {
            if (backfillJob?.isActive == true) return
            backfillJob = repositoryScope.launch {
                runGalleryBackfillInternal(
                    albumMap = albumMap,
                    startPage = startPage,
                    fullReconcileSyncGen = fullReconcileSyncGen,
                    initialFetchedCount = initialFetchedCount,
                )
            }
        }
    }

    private suspend fun runGalleryBackfillInternal(
        albumMap: Map<String, String>,
        startPage: Int,
        fullReconcileSyncGen: Long?,
        initialFetchedCount: Int = 0,
    ) = backfillMutex.withLock {
        if (cloudProvider.engineMode != CloudEngineMode.XIAOMI_GALLERY) return@withLock
        val expectedUserId = cloudProvider.currentSession()?.userId ?: return@withLock

        _syncProgress.update { it.copy(isBackfillingCloud = true) }
        val backfillGen = fullReconcileSyncGen ?: System.currentTimeMillis()
        val previousCloudCount = db.cloudMediaDao().countActive()
        var totalFetched = initialFetchedCount.coerceAtLeast(0)
        var pagesSinceReconcile = 0
        var reachedEnd = false
        var bestTotalEstimate = _syncProgress.value.cloudBackfillTotalEstimate

        try {
            for (pageNo in startPage..GALLERY_HARD_MAX_PAGES) {
                currentCoroutineContext().ensureActive()
                if (cloudProvider.engineMode != CloudEngineMode.XIAOMI_GALLERY ||
                    cloudProvider.currentSession()?.userId != expectedUserId
                ) {
                    return@withLock
                }
                // Cooperatively pause backfill while user is executing a foreground batch release.
                while (safeDeleteCoordinator.isDeleteActive) {
                    currentCoroutineContext().ensureActive()
                    kotlinx.coroutines.delay(250L)
                }

                val page = cloudProvider.listChildren(
                    parentId = CloudStorageProvider.ROOT_FOLDER_ID,
                    pageNo = pageNo,
                    limit = GALLERY_LIST_PAGE_LIMIT,
                    foldersOnly = false,
                )
                // Re-verify active coroutine, engine mode, and userId AFTER network await before DB write!
                currentCoroutineContext().ensureActive()
                if (cloudProvider.engineMode != CloudEngineMode.XIAOMI_GALLERY ||
                    cloudProvider.currentSession()?.userId != expectedUserId
                ) {
                    return@withLock
                }
                val pageTotalEst = page.totalCount.toInt().takeIf { it > 0 } ?: 0
                if (pageTotalEst > bestTotalEstimate) {
                    bestTotalEstimate = pageTotalEst
                }

                val pageEntities = page.items
                    .filter { !it.isFolder && it.isMedia }
                    .map { item ->
                        val bucketName = resolveGalleryBucketName(albumMap, item.parentId)
                        toCloudMediaEntity(
                            item = item,
                            bucketName = bucketName,
                            cloudPath = "/XiaomiGallery/$bucketName/${item.name}",
                            thumbMap = emptyMap(),
                            syncGeneration = backfillGen,
                        )
                    }

                if (pageEntities.isNotEmpty()) {
                    reconciler.upsertCloudPagesOnly(pageEntities)
                    totalFetched += pageEntities.size
                    settingsStore.setGalleryBackfillFetchedCount(totalFetched)
                    pagesSinceReconcile++
                }

                if (!page.hasMore || page.items.isEmpty()) {
                    reachedEnd = !page.hasMore
                    break
                } else {
                    settingsStore.setGalleryBackfillNextPage(pageNo + 1)
                }

                if (pagesSinceReconcile >= GALLERY_BACKFILL_RECONCILE_STRIDE) {
                    pagesSinceReconcile = 0
                    reconciler.reconcile()
                    val activeCount = db.cloudMediaDao().countActive()
                    _syncProgress.update {
                        it.copy(
                            syncedCloudCount = activeCount,
                            cloudBackfillTotalEstimate = bestTotalEstimate,
                        )
                    }
                    syncNotificationManager.showBackfillProgress(
                        engineMode = cloudProvider.engineMode,
                        syncedCount = activeCount,
                        estimatedTotal = bestTotalEstimate,
                    )
                }
            }

            val shouldPruneStale = reachedEnd && fullReconcileSyncGen != null
            reconciler.finalizeCloudSyncAndReconcile(
                syncGeneration = backfillGen,
                fetchedCount = totalFetched,
                previousCloudCount = previousCloudCount,
                completedFullScan = shouldPruneStale,
            )
            // P1-4: Advance persisted completion checkpoints ONLY AFTER finalizeCloudSyncAndReconcile succeeds!
            if (reachedEnd) {
                settingsStore.setGalleryBackfillNextPage(0)
                settingsStore.setGalleryFullReconcileSyncGen(0L)
                settingsStore.setGalleryBackfillFetchedCount(0)
                settingsStore.setGalleryLastFullReconcileMs(System.currentTimeMillis())
            }
            _syncProgress.update {
                it.copy(
                    syncedCloudCount = db.cloudMediaDao().countActive(),
                    cloudBackfillTotalEstimate = 0,
                    lastSyncTimeMs = System.currentTimeMillis(),
                )
            }
            scheduleBackgroundHashing()
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudException.Unauthorized) {
            _accountState.update { it.copy(sessionExpired = true) }
        } catch (_: Exception) {
            // Checkpoint page, syncGen & fetchedCount are already saved in SettingsStore; next refresh resumes cleanly!
        } finally {
            _syncProgress.update { it.copy(isBackfillingCloud = false) }
            syncNotificationManager.cancelBackfillNotification()
        }
    }

    private suspend fun scanCloudBackupRoot(
        rootFolderName: String,
        syncGeneration: Long,
    ): Pair<List<CloudMediaEntity>, Map<String, String>> {
        val rootChildren = listAllChildren(
            parentId = CloudStorageProvider.ROOT_FOLDER_ID,
            foldersOnly = true,
        )
        val backupRoot = rootChildren.firstOrNull { it.isFolder && it.name == rootFolderName }
            ?: rootChildren.firstOrNull { it.isFolder && it.name.equals(rootFolderName, ignoreCase = true) }
            ?: return emptyList<CloudMediaEntity>() to emptyMap()

        val collectedMedia = mutableListOf<CloudMediaEntity>()
        val thumbMap = HashMap<String, String>()

        val topLevelItems = listAllChildren(backupRoot.id, foldersOnly = false)
        val thumbsFolder = topLevelItems.firstOrNull { it.isFolder && it.name == THUMBS_FOLDER_NAME }

        if (thumbsFolder != null) {
            val thumbFiles = listAllChildren(thumbsFolder.id, foldersOnly = false)
            for (thumb in thumbFiles) {
                if (thumb.isFolder) continue
                val lowerName = thumb.name.lowercase()
                if (lowerName.endsWith(".webp")) {
                    val stem = lowerName.removeSuffix(".webp")
                    if (stem.isNotBlank()) {
                        thumbMap[stem] = thumb.id
                    }
                }
            }
        }

        // Direct media files under /<rootFolderName>
        for (item in topLevelItems) {
            if (!item.isFolder && item.isMedia) {
                collectedMedia.add(
                    toCloudMediaEntity(
                        item = item,
                        bucketName = rootFolderName,
                        cloudPath = "/$rootFolderName/${item.name}",
                        thumbMap = thumbMap,
                        syncGeneration = syncGeneration,
                    ),
                )
            }
        }

        // Bucket subfolders under /<rootFolderName>/<BucketName>
        for (folder in topLevelItems) {
            if (!folder.isFolder) continue
            if (folder.name == THUMBS_FOLDER_NAME || folder.name.startsWith(".")) continue
            scanBucketFolderRecursive(
                folderId = folder.id,
                bucketName = folder.name,
                currentPath = "/$rootFolderName/${folder.name}",
                depth = 1,
                thumbMap = thumbMap,
                syncGeneration = syncGeneration,
                output = collectedMedia,
            )
        }

        return collectedMedia to thumbMap
    }

    private suspend fun scanBucketFolderRecursive(
        folderId: String,
        bucketName: String,
        currentPath: String,
        depth: Int,
        thumbMap: Map<String, String>,
        syncGeneration: Long,
        output: MutableList<CloudMediaEntity>,
    ) {
        if (depth > MAX_CLOUD_SCAN_DEPTH) return
        val children = listAllChildren(folderId, foldersOnly = false)
        for (child in children) {
            currentCoroutineContext().ensureActive()
            if (child.isFolder) {
                if (child.name == THUMBS_FOLDER_NAME || child.name.startsWith(".")) continue
                scanBucketFolderRecursive(
                    folderId = child.id,
                    bucketName = bucketName,
                    currentPath = "$currentPath/${child.name}",
                    depth = depth + 1,
                    thumbMap = thumbMap,
                    syncGeneration = syncGeneration,
                    output = output,
                )
            } else if (child.isMedia) {
                output.add(
                    toCloudMediaEntity(
                        item = child,
                        bucketName = bucketName,
                        cloudPath = "$currentPath/${child.name}",
                        thumbMap = thumbMap,
                        syncGeneration = syncGeneration,
                    ),
                )
            }
        }
    }

    private suspend fun listAllChildren(
        parentId: String,
        foldersOnly: Boolean,
    ): List<CloudItem> {
        val all = mutableListOf<CloudItem>()
        var pageNo = 1
        while (pageNo <= MAX_CLOUD_PAGES_PER_FOLDER) {
            currentCoroutineContext().ensureActive()
            val page = cloudProvider.listChildren(
                parentId = parentId,
                pageNo = pageNo,
                limit = CLOUD_LIST_PAGE_LIMIT,
                foldersOnly = foldersOnly,
            )
            if (page.items.isEmpty()) break
            all.addAll(page.items)
            if (!page.hasMore) break
            pageNo++
        }
        return all
    }

    private fun toCloudMediaEntity(
        item: CloudItem,
        bucketName: String,
        cloudPath: String,
        thumbMap: Map<String, String>,
        syncGeneration: Long,
    ): CloudMediaEntity {
        val normalizedSha1 = item.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val mediaKind = if (item.type == CloudRecordType.VIDEO) MediaKind.VIDEO else MediaKind.PHOTO
        val mimeType = item.mimeType?.takeIf { it.isNotBlank() }
            ?: inferMimeType(item.name, item.extension, mediaKind)
        val takenTimeMs = resolveCloudTakenTimeMs(item)

        return CloudMediaEntity(
            cloudFileId = item.id,
            parentFolderId = item.parentId,
            bucketName = bucketName,
            cloudPath = cloudPath,
            fileName = item.name,
            mimeType = mimeType,
            mediaKind = mediaKind.name,
            sizeBytes = item.sizeBytes,
            sha1 = normalizedSha1,
            createTimeMs = item.createTimeMs,
            modifyTimeMs = item.modifyTimeMs,
            takenTimeMs = takenTimeMs,
            cloudThumbFileId = normalizedSha1?.let { thumbMap[it] },
            cloudThumbUrl = item.thumbnailUrl?.takeIf { it.isNotBlank() },
            isInTrash = false,
            syncGeneration = syncGeneration,
        )
    }

    private fun resolveCloudTakenTimeMs(item: CloudItem): Long {
        item.localCreateTimeMs?.takeIf { it > 0L }?.let { localCreate ->
            return DateTakenParser.resolveDateTakenMs(
                rawDateTakenMs = localCreate,
                displayName = item.name,
                dateModifiedSec = item.modifyTimeMs / 1000L,
            )
        }
        DateTakenParser.parseFromFileName(item.name)?.let { return it }
        val fallback = item.localModifyTimeMs?.takeIf { it > 0L }
            ?: item.createTimeMs.takeIf { it > 0L }
            ?: item.modifyTimeMs
        return DateTakenParser.resolveDateTakenMs(
            rawDateTakenMs = fallback,
            displayName = item.name,
            dateModifiedSec = item.modifyTimeMs / 1000L,
        )
    }

    private suspend fun runIncrementalHashingInternal() = hashingMutex.withLock {
        _syncProgress.update { it.copy(isHashing = true) }
        try {
            sha1Hasher.hashUnhashedItems(
                reconcileBatchSize = 250,
                isPaused = { safeDeleteCoordinator.isDeleteActive },
                onProgress = { hashed, total ->
                    _syncProgress.update {
                        it.copy(
                            isHashing = total > 0 && hashed < total,
                            hashedCount = hashed,
                            totalLocalToHash = total,
                        )
                    }
                    if (total >= 10 && hashed < total) {
                        syncNotificationManager.showHashingProgress(hashed, total)
                    }
                },
                onBatchHashed = {
                    reconciler.reconcile()
                },
            )
        } finally {
            _syncProgress.update { it.copy(isHashing = false) }
            syncNotificationManager.cancelHashingNotification()
        }
    }

    internal fun isGalleryCloudIndexComplete(): Boolean =
        settingsStore.getLastCloudSyncTimeMs(CloudEngineMode.XIAOMI_GALLERY) > 0L &&
            settingsStore.getGalleryBackfillNextPage() == 0 &&
            !_syncProgress.value.isBackfillingCloud

    internal suspend fun ensureCloudIndexReadyForAutoBackup(): Boolean = withContext(Dispatchers.IO) {
        if (cloudProvider.currentSession() == null) return@withContext false
        when (cloudProvider.engineMode) {
            CloudEngineMode.XIAOMI_GALLERY -> isGalleryCloudIndexComplete()
            CloudEngineMode.XIAOMI_DRIVE -> {
                val lastSync = settingsStore.getLastCloudSyncTimeMs(CloudEngineMode.XIAOMI_DRIVE)
                val isStale = lastSync <= 0L ||
                    (System.currentTimeMillis() - lastSync) >= STARTUP_CLOUD_FRESHNESS_MS
                if (isStale) {
                    refreshMutex.withLock {
                        val recheck = settingsStore.getLastCloudSyncTimeMs(CloudEngineMode.XIAOMI_DRIVE)
                        val stillStale = recheck <= 0L ||
                            (System.currentTimeMillis() - recheck) >= STARTUP_CLOUD_FRESHNESS_MS
                        if (stillStale && cloudProvider.engineMode == CloudEngineMode.XIAOMI_DRIVE) {
                            syncCloudIndexInternal()
                        }
                    }
                }
                settingsStore.getLastCloudSyncTimeMs(CloudEngineMode.XIAOMI_DRIVE) > 0L
            }
        }
    }

    override suspend fun backupPendingCandidatesNow(): Result<Int> = withContext(Dispatchers.IO) {
        if (cloudProvider.currentSession() == null) {
            return@withContext Result.failure(CloudException.Unauthorized())
        }
        if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY && !isGalleryCloudIndexComplete()) {
            return@withContext Result.failure(
                IllegalStateException("小米云相册全量索引仍在同步中，请等待索引完成后再备份，以防重复上传或顶包"),
            )
        }
        if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_DRIVE && !ensureCloudIndexReadyForAutoBackup()) {
            return@withContext Result.failure(
                IllegalStateException("小米云盘索引尚未同步完成，请先刷新云端索引后再备份"),
            )
        }
        val candidates = getAutoBackupCandidates()
        if (candidates.isEmpty()) {
            updatePendingUploadCount()
            return@withContext Result.success(0)
        }
        // Respect upload_exclusion_list for auto-candidate batch backup!
        backupSelectedItemsInternal(
            unifiedIds = candidates.map { it.unifiedId },
            respectExclusionList = true,
        )
    }

    internal fun tryBeginExternalUploadSession(): Boolean {
        if (uploadMutex.isLocked) return false
        return externalUploadActive.compareAndSet(false, true)
    }

    internal suspend fun finishExternalUploadSession(
        uploadedCount: Int,
        engineMode: CloudEngineMode,
        notifyCompletion: Boolean,
    ) {
        try {
            endUploadSession()
            if (notifyCompletion && uploadedCount > 0) {
                syncNotificationManager.showUploadComplete(
                    engineMode = engineMode,
                    uploadedCount = uploadedCount,
                    skippedSlimCount = 0,
                    errorMessage = null,
                )
            }
        } finally {
            externalUploadActive.set(false)
        }
    }

    internal fun reportExternalUploadBatchState(
        completedInBatch: Int,
        totalInBatch: Int,
        currentFileName: String?,
        totalBytes: Long,
    ) {
        if (!externalUploadActive.get() || uploadMutex.isLocked) return
        _syncProgress.update {
            it.copy(
                isUploading = true,
                uploadCompletedInBatch = completedInBatch,
                uploadTotalInBatch = totalInBatch,
                pendingUploadCount = (totalInBatch - completedInBatch).coerceAtLeast(0),
                currentUploadFileName = currentFileName,
                currentUploadBytes = 0L,
                currentUploadTotalBytes = totalBytes.coerceAtLeast(0L),
                currentUploadProgress = 0f,
            )
        }
    }

    override suspend fun backupSelectedItems(unifiedIds: List<String>): Result<Int> =
        backupSelectedItemsInternal(unifiedIds = unifiedIds, respectExclusionList = false)

    private suspend fun backupSelectedItemsInternal(
        unifiedIds: List<String>,
        respectExclusionList: Boolean,
    ): Result<Int> =
        withContext(Dispatchers.IO) {
            val scope = backupScope() ?: return@withContext Result.failure(CloudException.Unauthorized())
            if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY && !isGalleryCloudIndexComplete()) {
                return@withContext Result.failure(
                    IllegalStateException("小米云相册全量索引仍在同步中，请等待云端索引完成后再上传，以防重复上传或顶包"),
                )
            }
            if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_DRIVE &&
                settingsStore.getLastCloudSyncTimeMs(CloudEngineMode.XIAOMI_DRIVE) <= 0L &&
                !ensureCloudIndexReadyForAutoBackup()
            ) {
                return@withContext Result.failure(
                    IllegalStateException("小米云盘索引尚未同步完成，请先刷新云端索引后再上传，以防重复上传或顶包"),
                )
            }
            val uniqueIds = unifiedIds.distinct()
            if (uniqueIds.isEmpty()) {
                return@withContext Result.success(0)
            }

            // HARD SAFETY INVARIANT: Never upload slim/official thumbnails!
            val fetchedItems = uniqueIds.chunked(SQL_IN_CHUNK_SIZE).flatMap { chunk ->
                db.unifiedMediaDao().getByIds(chunk)
            }
            val localCandidates = fetchedItems.filter {
                it.localContentUri != null && it.displayState == DisplayState.LOCAL_ONLY.name
            }
            var skippedSlimCount = localCandidates.count { it.isSlimThumbnail }
            val targets = localCandidates.filter { !it.isSlimThumbnail }

            if (targets.isEmpty()) {
                return@withContext if (skippedSlimCount > 0) {
                    Result.failure(
                        IllegalStateException("所选文件为小米云端官方缩略图，已拦截上传防止重复"),
                    )
                } else {
                    Result.success(0)
                }
            }

            var uploadedCount = 0
            var firstError: Throwable? = null
            val folderCache = HashMap<String, String>()
            val processedIds = HashSet<String>()
            val activeEngine = cloudProvider.engineMode

            uploadMutex.withLock {
                targets.map { it.unifiedId }.chunked(SQL_IN_CHUNK_SIZE).forEach { chunk ->
                    db.unifiedMediaDao().updateSyncStatusBatch(chunk, SyncStatus.QUEUED_UPLOAD.name, null)
                }
                _syncProgress.update {
                    it.copy(
                        isUploading = true,
                        uploadCompletedInBatch = 0,
                        uploadTotalInBatch = targets.size,
                        pendingUploadCount = targets.size,
                        currentUploadFileName = targets.firstOrNull()?.displayName,
                        currentUploadBytes = 0L,
                        currentUploadTotalBytes = targets.firstOrNull()?.sizeBytes ?: 0L,
                        currentUploadProgress = 0f,
                        lastError = null,
                    )
                }
                syncNotificationManager.showUploadProgress(
                    engineMode = activeEngine,
                    completedInBatch = 0,
                    totalInBatch = targets.size,
                    currentFileName = targets.firstOrNull()?.displayName,
                    currentFileProgress = 0f,
                    currentBytes = 0L,
                    totalBytes = targets.firstOrNull()?.sizeBytes ?: 0L,
                    force = true,
                )

                try {
                    for ((index, item) in targets.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        _syncProgress.update {
                            it.copy(
                                uploadCompletedInBatch = index,
                                uploadTotalInBatch = targets.size,
                                pendingUploadCount = (targets.size - index).coerceAtLeast(0),
                                currentUploadFileName = item.displayName,
                                currentUploadBytes = 0L,
                                currentUploadTotalBytes = item.sizeBytes,
                                currentUploadProgress = 0f,
                            )
                        }
                        syncNotificationManager.showUploadProgress(
                            engineMode = activeEngine,
                            completedInBatch = index,
                            totalInBatch = targets.size,
                            currentFileName = item.displayName,
                            currentFileProgress = 0f,
                            currentBytes = 0L,
                            totalBytes = item.sizeBytes,
                            force = index == 0,
                        )
                        processedIds.add(item.unifiedId)
                        try {
                            val outcome = uploadLocalUnifiedItem(
                                scope = scope,
                                item = item,
                                respectExclusionList = respectExclusionList,
                                folderIdCache = folderCache,
                            )
                            when (outcome) {
                                UploadItemOutcome.UPLOADED,
                                UploadItemOutcome.ALREADY_BACKED_UP -> uploadedCount++
                                UploadItemOutcome.SKIPPED_OFFICIAL_THUMBNAIL -> skippedSlimCount++
                                else -> Unit
                            }
                            _syncProgress.update {
                                it.copy(uploadCompletedInBatch = index + 1)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: CloudException.Unauthorized) {
                            _accountState.update { it.copy(sessionExpired = true) }
                            firstError = e
                            break
                        } catch (e: Exception) {
                            if (firstError == null) firstError = e
                        }
                    }
                } finally {
                    withContext(NonCancellable) {
                        val unprocessed = targets.map { it.unifiedId }.filterNot { it in processedIds }
                        if (unprocessed.isNotEmpty()) {
                            unprocessed.chunked(SQL_IN_CHUNK_SIZE).forEach { chunk ->
                                runCatching {
                                    db.unifiedMediaDao().updateSyncStatusBatch(chunk, SyncStatus.IDLE.name, null)
                                }
                            }
                        }
                        endUploadSession()
                    }
                }
            }

            val err = firstError
            syncNotificationManager.showUploadComplete(
                engineMode = activeEngine,
                uploadedCount = uploadedCount,
                skippedSlimCount = skippedSlimCount,
                errorMessage = err?.message,
            )
            when {
                uploadedCount == 0 && err != null -> Result.failure(err)
                uploadedCount == 0 && skippedSlimCount > 0 -> Result.failure(
                    IllegalStateException("检测到所选文件为小米云端已有更大原图的官方缩略图，已拦截上传防止重复"),
                )
                else -> Result.success(uploadedCount)
            }
        }

    internal suspend fun endUploadSession() {
        syncNotificationManager.cancelUploadProgressNotification()
        _syncProgress.update {
            it.copy(
                isUploading = false,
                currentUploadFileName = null,
                currentUploadProgress = 0f,
                currentUploadBytes = 0L,
                currentUploadTotalBytes = 0L,
                uploadCompletedInBatch = 0,
                uploadTotalInBatch = 0,
            )
        }
        updatePendingUploadCount()
    }

    internal suspend fun getAutoBackupCandidates(): List<UnifiedMediaEntity> =
        withContext(Dispatchers.IO) {
            val currentSettings = settingsStore.current()
            val buckets = currentSettings.selectedBackupBuckets.toList()
            if (buckets.isEmpty()) return@withContext emptyList()

            val excludedSha1s = db.uploadExclusionDao().getAllSha1s()
                .map { it.trim().lowercase() }
                .toHashSet()

            buckets.chunked(SQL_IN_CHUNK_SIZE)
                .flatMap { chunk -> db.unifiedMediaDao().getLocalOnlyByBuckets(chunk) }
                .filter { entity ->
                    if (entity.isSlimThumbnail) return@filter false
                    val sha = entity.sha1?.trim()?.lowercase()
                    val notExcluded = sha == null || sha !in excludedSha1s
                    val validSize = entity.sizeBytes in 1L..CloudStorageProvider.MAX_SINGLE_FILE_BYTES
                    notExcluded && validSize && !entity.localContentUri.isNullOrBlank()
                }
        }

    internal suspend fun uploadLocalUnifiedItemSerialized(
        scope: String,
        item: UnifiedMediaEntity,
        respectExclusionList: Boolean,
        folderIdCache: MutableMap<String, String>,
        suppressProgressNotification: Boolean = false,
    ): UploadItemOutcome = uploadMutex.withLock {
        uploadLocalUnifiedItem(scope, item, respectExclusionList, folderIdCache, suppressProgressNotification)
    }

    private suspend fun uploadLocalUnifiedItem(
        scope: String,
        item: UnifiedMediaEntity,
        respectExclusionList: Boolean,
        folderIdCache: MutableMap<String, String>,
        suppressProgressNotification: Boolean = false,
    ): UploadItemOutcome = withContext(Dispatchers.IO) {
        fun checkUploadScope() {
            if (scope != backupScope()) throw kotlinx.coroutines.CancellationException("备份账号或引擎已切换")
        }
        checkUploadScope()
        if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY && !isGalleryCloudIndexComplete()) {
            db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.IDLE.name, null)
            throw IllegalStateException("小米云相册全量索引仍在同步中，请等待云端索引完成后再上传，以防重复上传或顶包")
        }
        if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_DRIVE &&
            settingsStore.getLastCloudSyncTimeMs(CloudEngineMode.XIAOMI_DRIVE) <= 0L
        ) {
            db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.IDLE.name, null)
            throw IllegalStateException("小米云盘索引尚未同步完成，请先刷新云端索引后再上传，以防重复上传或顶包")
        }
        // HARD SAFETY INVARIANT: NEVER upload slim/official thumbnails as new cloud originals!
        if (item.isSlimThumbnail) {
            db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.IDLE.name, null)
            return@withContext UploadItemOutcome.SKIPPED_OFFICIAL_THUMBNAIL
        }

        val localEntity = item.primaryLocalId?.let { db.localMediaDao().getById(it) }
        if (localEntity?.isSlimThumbnail == true) {
            db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.IDLE.name, null)
            return@withContext UploadItemOutcome.SKIPPED_OFFICIAL_THUMBNAIL
        }

        if (item.sizeBytes <= 0L || item.sizeBytes > CloudStorageProvider.MAX_SINGLE_FILE_BYTES) {
            db.unifiedMediaDao().updateSyncStatus(
                unifiedId = item.unifiedId,
                syncStatus = SyncStatus.FAILED.name,
                lastError = "超过小米云 4 GB 单文件限制",
            )
            return@withContext UploadItemOutcome.SKIPPED
        }

        val uriStr = item.localContentUri ?: return@withContext UploadItemOutcome.SKIPPED
        val uri = Uri.parse(uriStr)

        // Pre-upload slim-thumbnail verification guard (unconditional, NO size cap, catches all EXIF/MP4 slim files).
        val isVideoItem = item.mediaKind == MediaKind.VIDEO.name
        val liveSlimSha1 = if (
            (!isVideoItem && LocalSlimmer.isExifReadableImage(item.displayName, item.mimeType, item.mediaKind)) ||
            (isVideoItem && LocalSlimmer.isSlimDetectableVideo(item.displayName, item.mimeType, item.mediaKind))
        ) {
            LocalSlimmer.detectSlimSha1(appContext, uri, isVideo = isVideoItem)
        } else {
            null
        }
        if (liveSlimSha1 != null) {
            if (localEntity != null) {
                db.localMediaDao().markSlimmed(
                    mediaStoreId = localEntity.mediaStoreId,
                    sizeBytes = localEntity.sizeBytes,
                    dateModifiedSec = localEntity.dateModifiedSec,
                    originalSha1 = liveSlimSha1,
                )
                reconciler.reconcile()
            }
            return@withContext UploadItemOutcome.SKIPPED_OFFICIAL_THUMBNAIL
        }

        // P1-1 + P1-4: Never upload GPS-redacted photos OR videos on API 29+ when neither
        // MANAGE_EXTERNAL_STORAGE nor ACCESS_MEDIA_LOCATION is granted.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
            val hasMediaLocation = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_MEDIA_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasAllFiles && !hasMediaLocation) {
                val msg = "缺少「读取媒体位置 (ACCESS_MEDIA_LOCATION)」或「所有文件访问」权限，系统会剥离照片/视频位置信息导致指纹不一致，请授予权限后再上传"
                db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.FAILED.name, msg)
                throw IllegalStateException(msg)
            }
        }

        // P1-4 self-healing unredacted SHA-1 verification:
        // Always compute live SHA-1 from the unredacted original source before pinning/uploading.
        // If cached `item.sha1` was computed earlier under GPS redaction (or missing), atomically
        // heal `local_media` with the true unredacted SHA-1 and re-check `cloud_media` so already-
        // backed-up originals skip cleanly as ALREADY_BACKED_UP instead of failing pinning.
        val cachedSha1 = item.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (cachedSha1 == null) {
            db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.HASHING.name, null)
        }
        val sha1 = sha1Hasher.computeUnredactedSha1ForUri(uri)
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.length == 40 }
            ?: run {
                db.unifiedMediaDao().updateSyncStatus(
                    item.unifiedId,
                    SyncStatus.FAILED.name,
                    "无法读取未脱敏本地原文件计算校验值，请确认已授予「读取媒体位置」或「所有文件访问」权限",
                )
                return@withContext UploadItemOutcome.FAILED
            }
        if (localEntity != null && sha1 != cachedSha1) {
            db.localMediaDao().updateSha1IfUnchangedExact(
                mediaStoreId = localEntity.mediaStoreId,
                sizeBytes = localEntity.sizeBytes,
                dateModifiedSec = localEntity.dateModifiedSec,
                sha1Lower = sha1,
            )
        }

        if (respectExclusionList) {
            if (db.uploadExclusionDao().contains(sha1)) {
                db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.IDLE.name, null)
                return@withContext UploadItemOutcome.SKIPPED
            }
        } else {
            // Manual backup explicitly overrides prior exclusion.
            db.uploadExclusionDao().deleteBySha1(sha1)
        }

        // Skip upload if an active cloud copy with identical (sha1, sizeBytes) already exists.
        val existingCloud = db.cloudMediaDao().getActiveBySha1(sha1)
            .firstOrNull { it.sizeBytes == item.sizeBytes }
        if (existingCloud != null) {
            reconciler.reconcile()
            return@withContext UploadItemOutcome.ALREADY_BACKED_UP
        }

        val activeEngine = cloudProvider.engineMode
        val localCanonicalBucket = ReconcilerEngine.canonicalBucketKey(item.bucketName)
        val highEntropyName = LocalSlimmer.hasHighEntropyTimestampedName(item.displayName)

        // P0-5 + P2-7 Anti-"顶包" filename-collision guard (BOTH Gallery and Drive modes):
        // Never overwrite or shadow an existing active cloud original with a different (or unknown/null) SHA-1!
        val conflictingCloud = db.cloudMediaDao()
            .getActiveByFileNameIgnoreCase(item.displayName)
            .sortedByDescending { it.sizeBytes }
            .firstOrNull { cloud ->
                val sameCanonicalBucket = ReconcilerEngine.canonicalBucketKey(cloud.bucketName) == localCanonicalBucket
                val cloudSha1 = cloud.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (cloudSha1 == null) {
                    return@firstOrNull sameCanonicalBucket
                }
                if (cloudSha1 == sha1) return@firstOrNull false
                sameCanonicalBucket || (activeEngine == CloudEngineMode.XIAOMI_GALLERY && highEntropyName)
            }
        if (conflictingCloud != null) {
            val isSmallerCompatGalleryThumb = activeEngine == CloudEngineMode.XIAOMI_GALLERY &&
                item.sizeBytes < conflictingCloud.sizeBytes &&
                (
                    (!isVideoItem && conflictingCloud.mediaKind == MediaKind.VIDEO.name &&
                        ReconcilerEngine.normalizeExtensionFamily(item.displayName) == "jpg") ||
                        (item.mediaKind == conflictingCloud.mediaKind &&
                            ReconcilerEngine.sameExtensionFamily(item.displayName, conflictingCloud.fileName))
                    )
            if (isSmallerCompatGalleryThumb) {
                db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.IDLE.name, null)
                reconciler.reconcile()
                return@withContext UploadItemOutcome.SKIPPED_OFFICIAL_THUMBNAIL
            }
            db.unifiedMediaDao().updateSyncStatus(
                unifiedId = item.unifiedId,
                syncStatus = SyncStatus.CONFLICT.name,
                lastError = "云端已存在同名不同内容原件，已拦截上传以防覆盖或顶包",
            )
            return@withContext UploadItemOutcome.SKIPPED
        }

        // P1-4 hardened pre-upload guard: in Xiaomi Cloud Gallery mode, block uploading an EXIF-less
        // official thumbnail when a strictly larger cloud original (CLOUD_ONLY or BOTH) with identical
        // stem AND compatible extension family exists (no 32 MiB video cap; canonical bucket aliases or
        // cross-bucket for high-entropy timestamped names; never blocks RAW+JPEG companion .jpg!).
        if (activeEngine == CloudEngineMode.XIAOMI_GALLERY) {
            val stemLower = ReconcilerEngine.fileNameStemLower(item.displayName)
            val withinSizeScope = isVideoItem || item.sizeBytes <= ReconcilerEngine.HEURISTIC_THUMB_MAX_PHOTO_BYTES
            if (stemLower.isNotEmpty() && withinSizeScope) {
                val largerCloudOriginal = db.cloudMediaDao()
                    .getActiveLargerWithStemPrefix(stemPrefix = stemLower, minSizeBytes = item.sizeBytes)
                    .firstOrNull { cloud ->
                        val sameStem = ReconcilerEngine.fileNameStemLower(cloud.fileName) == stemLower
                        val kindAndExtCompatible = if (!isVideoItem && cloud.mediaKind == MediaKind.VIDEO.name) {
                            ReconcilerEngine.normalizeExtensionFamily(item.displayName) == "jpg"
                        } else {
                            item.mediaKind == cloud.mediaKind &&
                                ReconcilerEngine.sameExtensionFamily(item.displayName, cloud.fileName)
                        }
                        val sizeCompatible = ReconcilerEngine.isOfficialThumbnailSizeCompatible(
                            localSizeBytes = item.sizeBytes,
                            cloudSizeBytes = cloud.sizeBytes,
                        )
                        val sameBucket = ReconcilerEngine.canonicalBucketKey(cloud.bucketName) == localCanonicalBucket
                        val identityMatches = highEntropyName ||
                            (sameBucket && ReconcilerEngine.isCompatibleTimestamp(item.takenTimeMs, cloud.takenTimeMs))
                        sameStem && kindAndExtCompatible && sizeCompatible && identityMatches
                    }
                if (largerCloudOriginal != null) {
                    db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.IDLE.name, null)
                    reconciler.reconcile()
                    return@withContext UploadItemOutcome.SKIPPED_OFFICIAL_THUMBNAIL
                }
            }
        }

        val currentSettings = settingsStore.current()
        val backupRoot = currentSettings.backupRootFolderName
        val bucketFolder = sanitizeFolderSegment(item.bucketName)

        db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.UPLOADING.name, null)
        _syncProgress.update {
            it.copy(
                isUploading = true,
                currentUploadFileName = item.displayName,
                currentUploadBytes = 0L,
                currentUploadTotalBytes = item.sizeBytes,
                currentUploadProgress = 0f,
            )
        }

        checkUploadScope()
        val reportFileProgress: (com.midrive.core.micloud.model.CloudUploadProgress) -> Unit = { progress ->
            val totalB = progress.totalBytes.takeIf { it > 0L } ?: item.sizeBytes
            val uploadedB = progress.bytesUploaded.coerceIn(0L, totalB)
            _syncProgress.update { cur ->
                cur.copy(
                    currentUploadProgress = progress.fraction,
                    currentUploadBytes = uploadedB,
                    currentUploadTotalBytes = totalB,
                )
            }
            if (!suppressProgressNotification) {
                val snap = _syncProgress.value
                syncNotificationManager.showUploadProgress(
                    engineMode = activeEngine,
                    completedInBatch = snap.uploadCompletedInBatch,
                    totalInBatch = snap.uploadTotalInBatch.coerceAtLeast(1),
                    currentFileName = item.displayName,
                    currentFileProgress = progress.fraction,
                    currentBytes = uploadedB,
                    totalBytes = totalB,
                )
            }
        }

        try {
            val targetFolderId: String
            val cloudPath: String
            val effectiveBucketName: String

            when (activeEngine) {
                CloudEngineMode.XIAOMI_GALLERY -> {
                    val albumName = item.bucketName.ifBlank { "Camera" }
                    targetFolderId = folderIdCache.getOrPut("gallery_album:$albumName") {
                        cloudProvider.createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, albumName)
                    }
                    effectiveBucketName = albumName
                    cloudPath = "/XiaomiGallery/$albumName/${item.displayName}"
                }
                CloudEngineMode.XIAOMI_DRIVE -> {
                    targetFolderId = folderIdCache.getOrPut("bucket:$backupRoot/$bucketFolder") {
                        cloudProvider.ensureFolderPath(listOf(backupRoot, bucketFolder))
                    }
                    effectiveBucketName = item.bucketName.ifBlank { bucketFolder }
                    cloudPath = "/$backupRoot/$bucketFolder/${item.displayName}"
                }
            }

            val localModifyMs = localEntity?.dateModifiedSec?.times(1000L)?.takeIf { it > 0L }
                ?: item.takenTimeMs

            // P0-9: Prefer zero-copy Rust FD upload (`pread64`, 0 staging disk) for <= 8 MiB files;
            // larger photos/videos (> 8 MiB) stream via OkHttp KSS uploader (0 staging disk + live per-chunk byte progress).
            checkUploadScope()
            val activeRawProvider = (cloudProvider as? RoutingCloudProvider)?.activeProvider() ?: cloudProvider
            val rustProvider = activeRawProvider as? RustCloudStorageProvider
            val uploadResult = if (rustProvider != null &&
                com.midrive.gallery.rust.AetherNative.isAvailable &&
                item.sizeBytes <= 8L * 1024L * 1024L
            ) {
                val pfd = openUnredactedUploadPfd(uri)
                if (pfd != null) {
                    pfd.use { fd ->
                        rustProvider.uploadParcelFileDescriptor(
                            parentId = targetFolderId,
                            fileName = item.displayName,
                            mimeType = item.mimeType,
                            sizeBytes = item.sizeBytes,
                            localCreateTimeMs = item.takenTimeMs,
                            localModifyTimeMs = localModifyMs,
                            pfd = fd,
                            precomputedSha1 = sha1,
                            onProgress = reportFileProgress,
                        )
                    }
                } else {
                    cloudProvider.uploadFile(
                        parentId = targetFolderId,
                        fileName = item.displayName,
                        mimeType = item.mimeType,
                        sizeBytes = item.sizeBytes,
                        localCreateTimeMs = item.takenTimeMs,
                        localModifyTimeMs = localModifyMs,
                        openStream = {
                            sha1Hasher.openUnredactedOriginalStream(uri)
                                ?: throw IOException("无法以未脱敏原件模式打开本地文件流：${item.displayName}")
                        },
                        precomputedSha1 = sha1,
                        onProgress = reportFileProgress,
                    )
                }
            } else {
                cloudProvider.uploadFile(
                    parentId = targetFolderId,
                    fileName = item.displayName,
                    mimeType = item.mimeType,
                    sizeBytes = item.sizeBytes,
                    localCreateTimeMs = item.takenTimeMs,
                    localModifyTimeMs = localModifyMs,
                    openStream = {
                        sha1Hasher.openUnredactedOriginalStream(uri)
                            ?: throw IOException("无法以未脱敏原件模式打开本地文件流：${item.displayName}")
                    },
                    precomputedSha1 = sha1,
                    onProgress = reportFileProgress,
                )
            }

            checkUploadScope()
            val uploadedSha1 = uploadResult.sha1.ifBlank { sha1 }.lowercase()
            val uploadedSize = uploadResult.sizeBytes.takeIf { it > 0L } ?: item.sizeBytes

            // Guard against overwriting an existing cloud_media row whose SHA-1 differs from uploadedSha1!
            val existingByReturnedId = db.cloudMediaDao().getById(uploadResult.fileId)
            val existingReturnedSha1 = existingByReturnedId?.sha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (existingReturnedSha1 != null && existingReturnedSha1 != uploadedSha1) {
                db.unifiedMediaDao().updateSyncStatus(
                    unifiedId = item.unifiedId,
                    syncStatus = SyncStatus.CONFLICT.name,
                    lastError = "云端返回文件 ID(${uploadResult.fileId})与本地原件指纹冲突，已保留原有云端索引",
                )
                return@withContext UploadItemOutcome.SKIPPED
            }

            if (localEntity != null && (uploadedSha1 != localEntity.sha1 || uploadedSize != localEntity.sizeBytes)) {
                db.localMediaDao().updateFileDigestAndSize(
                    mediaStoreId = localEntity.mediaStoreId,
                    sizeBytes = uploadedSize,
                    dateModifiedSec = localEntity.dateModifiedSec,
                    sha1 = uploadedSha1,
                )
            }

            // Xiaomi Cloud Gallery generates native 20-30 KB thumbnails server-side;
            // only upload compact .thumbs/<sha1>.webp sidecars in Xiaomi Drive mode.
            val thumbFileId = if (activeEngine == CloudEngineMode.XIAOMI_DRIVE) {
                runCatching {
                    val thumbBytes = thumbnailGenerator.generateWebpThumbnail(
                        uri = uri,
                        isVideo = item.mediaKind == MediaKind.VIDEO.name,
                    )
                    if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                        val thumbsFolderId = folderIdCache.getOrPut("thumbs:$backupRoot") {
                            cloudProvider.ensureFolderPath(listOf(backupRoot, THUMBS_FOLDER_NAME))
                        }
                        checkUploadScope()
                        cloudProvider.uploadBytes(
                            parentId = thumbsFolderId,
                            fileName = "$uploadedSha1.webp",
                            mimeType = "image/webp",
                            bytes = thumbBytes,
                        ).fileId
                    } else {
                        null
                    }
                }.getOrNull()
            } else {
                null
            }

            checkUploadScope()
            val now = System.currentTimeMillis()
            val cloudEntity = CloudMediaEntity(
                cloudFileId = uploadResult.fileId,
                parentFolderId = targetFolderId,
                bucketName = effectiveBucketName,
                cloudPath = cloudPath,
                fileName = item.displayName,
                mimeType = item.mimeType,
                mediaKind = item.mediaKind,
                sizeBytes = uploadedSize,
                sha1 = uploadedSha1,
                createTimeMs = now,
                modifyTimeMs = now,
                takenTimeMs = item.takenTimeMs,
                cloudThumbFileId = thumbFileId,
                cloudThumbUrl = null,
                isInTrash = false,
                syncGeneration = maxOf(lastCloudSyncGeneration.get(), now),
            )
            db.cloudMediaDao().upsert(cloudEntity)
            reconciler.reconcile(
                cloudThumbBySha1 = if (thumbFileId != null) mapOf(uploadedSha1 to thumbFileId) else emptyMap(),
            )

            _syncProgress.update {
                it.copy(
                    currentUploadProgress = 1f,
                    uploadedInSession = it.uploadedInSession + 1,
                )
            }
            UploadItemOutcome.UPLOADED
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.IDLE.name, null)
                }
            }
            throw e
        } catch (e: CloudException.Unauthorized) {
            db.unifiedMediaDao().updateSyncStatus(item.unifiedId, SyncStatus.FAILED.name, e.message)
            _accountState.update { it.copy(sessionExpired = true) }
            throw e
        } catch (e: Exception) {
            db.unifiedMediaDao().updateSyncStatus(
                unifiedId = item.unifiedId,
                syncStatus = SyncStatus.FAILED.name,
                lastError = e.message ?: "上传失败",
            )
            throw e
        }
    }

    /**
     * P1-4 fail-closed unredacted PFD opener for uploads on API 29+:
     * Tries `MediaStore.setRequireOriginal(uri)` (when `ACCESS_MEDIA_LOCATION` is granted) or
     * direct disk open (when `MANAGE_EXTERNAL_STORAGE` is granted), and returns `null` rather than
     * silently falling back to a GPS-redacted `contentResolver.openFileDescriptor(uri, "r")`!
     */
    private fun openUnredactedUploadPfd(uri: Uri): ParcelFileDescriptor? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return runCatching { contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        }
        val hasMediaLocation = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMediaLocation) {
            val originalUri = runCatching { MediaStore.setRequireOriginal(uri) }.getOrNull()
            if (originalUri != null) {
                runCatching { contentResolver.openFileDescriptor(originalUri, "r") }.getOrNull()?.let { return it }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            // Avoid Android FUSE GPS EXIF / ISO-6709 redaction when MANAGE_EXTERNAL_STORAGE is granted.
            LocalSlimmer.queryMediaStorePath(appContext, uri)?.let { path ->
                val diskFile = File(path)
                if (diskFile.exists() && diskFile.isFile && diskFile.canRead()) {
                    runCatching {
                        ParcelFileDescriptor.open(diskFile, ParcelFileDescriptor.MODE_READ_ONLY)
                    }.getOrNull()?.let { return it }
                }
            }
        }
        return null
    }

    override suspend fun downloadCloudItemToLocal(unifiedId: String): Result<String> =
        downloadMutex.withLock {
            withContext(Dispatchers.IO) {
                val entity = db.unifiedMediaDao().getById(unifiedId)
                    ?: return@withContext Result.failure(IllegalArgumentException("未找到指定的媒体项"))

                val existingLocalUriStr = entity.localContentUri?.takeIf { it.isNotBlank() }
                val isSlimmedCloudOnly = entity.displayState == DisplayState.CLOUD_ONLY.name && existingLocalUriStr != null
                if (existingLocalUriStr != null && !isSlimmedCloudOnly) {
                    return@withContext Result.success(entity.displayName)
                }

                val cloudFileId = entity.primaryCloudId
                    ?: return@withContext Result.failure(IllegalStateException("缺少云端文件 ID"))
                if (cloudProvider.currentSession() == null) {
                    return@withContext Result.failure(CloudException.Unauthorized())
                }

                db.unifiedMediaDao().updateSyncStatus(unifiedId, SyncStatus.DOWNLOADING.name, null)

                val expectedTotalBytes = entity.sizeBytes.coerceAtLeast(0L)
                _syncProgress.update {
                    it.copy(
                        isDownloading = true,
                        currentDownloadFileName = entity.displayName,
                        currentDownloadProgress = 0f,
                        currentDownloadBytes = 0L,
                        currentDownloadTotalBytes = expectedTotalBytes,
                    )
                }
                syncNotificationManager.showDownloadProgress(
                    fileName = entity.displayName,
                    progress = 0f,
                    downloadedBytes = 0L,
                    totalBytes = expectedTotalBytes,
                    force = true,
                )

                val tempDir = File(appContext.cacheDir, "downloads").apply { mkdirs() }
                val tempFile = File(tempDir, "${UUID.randomUUID()}.download")
                val downloadActive = java.util.concurrent.atomic.AtomicBoolean(true)
                val reportDownloadProgress: (Long, Long) -> Unit = { downloadedBytes, reportedTotal ->
                    if (downloadActive.get()) {
                        val effectiveTotal = reportedTotal.takeIf { it > 0L } ?: expectedTotalBytes
                        val clampedDone = if (effectiveTotal > 0L) {
                            downloadedBytes.coerceIn(0L, effectiveTotal)
                        } else {
                            downloadedBytes.coerceAtLeast(0L)
                        }
                        val fraction = if (effectiveTotal > 0L) {
                            (clampedDone.toFloat() / effectiveTotal.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        _syncProgress.update {
                            it.copy(
                                isDownloading = true,
                                currentDownloadFileName = entity.displayName,
                                currentDownloadProgress = fraction,
                                currentDownloadBytes = clampedDone,
                                currentDownloadTotalBytes = effectiveTotal,
                            )
                        }
                        syncNotificationManager.showDownloadProgress(
                            fileName = entity.displayName,
                            progress = fraction,
                            downloadedBytes = clampedDone,
                            totalBytes = effectiveTotal,
                        )
                    }
                }

                var downloadCompletedMessage: String? = null
                var downloadErrorMessage: String? = null
                var wasCancelled = false

                try {
                    // Phase 1: Cloud download (ONLY errors thrown here can indicate the cloud file is gone!)
                    val streamedSha1: String? = try {
                        val activeRawProvider = (cloudProvider as? RoutingCloudProvider)?.activeProvider() ?: cloudProvider
                        val rustProvider = activeRawProvider as? RustCloudStorageProvider
                        val fileSizePoller = if (rustProvider != null && expectedTotalBytes > 0L) {
                            repositoryScope.launch {
                                while (downloadActive.get()) {
                                    kotlinx.coroutines.delay(150L)
                                    if (!downloadActive.get()) break
                                    val written = tempFile.length()
                                    if (written > 0L) {
                                        reportDownloadProgress(written, expectedTotalBytes)
                                    }
                                }
                            }
                        } else {
                            null
                        }
                        try {
                            if (rustProvider != null) {
                                rustProvider.downloadFileWithSha1(cloudFileId, tempFile, reportDownloadProgress)
                            } else {
                                cloudProvider.downloadFile(cloudFileId, tempFile, reportDownloadProgress)
                                null
                            }
                        } finally {
                            downloadActive.set(false)
                            withContext(kotlinx.coroutines.NonCancellable) {
                                fileSizePoller?.cancel()
                                runCatching { fileSizePoller?.join() }
                            }
                        }
                    } catch (e: CancellationException) {
                        wasCancelled = true
                        throw e
                    } catch (e: CloudException.Unauthorized) {
                        _accountState.update { it.copy(sessionExpired = true) }
                        db.unifiedMediaDao().updateSyncStatus(
                            unifiedId = unifiedId,
                            syncStatus = SyncStatus.FAILED.name,
                            lastError = e.message ?: "登录态已过期",
                        )
                        downloadErrorMessage = e.message ?: "登录态已过期"
                        return@withContext Result.failure(e)
                    } catch (e: Exception) {
                        val msg = e.message.orEmpty()
                        // P1-5: Only mark cloud_media trashed on structured CloudException NotFound / 11002 / status-not-custom!
                        val isGoneInCloud = e is CloudException.NotFound ||
                            (
                                e is CloudException &&
                                    (
                                        (e is CloudException.ApiError && e.code == 11002) ||
                                            msg.contains("status is not custom", ignoreCase = true)
                                        )
                                )
                        if (isGoneInCloud) {
                            db.cloudMediaDao().markTrashedByIds(listOf(cloudFileId))
                            reconciler.reconcile()
                        } else {
                            db.unifiedMediaDao().updateSyncStatus(
                                unifiedId = unifiedId,
                                syncStatus = SyncStatus.FAILED.name,
                                lastError = e.message ?: "下载失败",
                            )
                        }
                        downloadErrorMessage = e.message ?: "下载失败"
                        return@withContext Result.failure(e)
                    }

                    // Phase 2: Integrity check + local storage write (local disk errors NEVER mark cloud file trashed!)
                    if (!tempFile.exists() || tempFile.length() <= 0L) {
                        throw IOException("下载文件为空")
                    }
                    if (entity.sizeBytes > 0L && tempFile.length() != entity.sizeBytes) {
                        throw IOException("文件大小校验失败（期望 ${entity.sizeBytes} 字节，实际 ${tempFile.length()} 字节）")
                    }

                    val actualSha1 = streamedSha1?.trim()?.lowercase()?.takeIf { it.length == 40 }
                        ?: sha1Hasher.computeSha1ForFile(tempFile)
                    val expectedSha1 = entity.sha1?.trim()?.lowercase()
                    if (!expectedSha1.isNullOrEmpty() && actualSha1 != expectedSha1) {
                        throw IOException("下载完整性校验失败：SHA-1 不匹配")
                    }

                    val isVideo = entity.mediaKind == MediaKind.VIDEO.name
                    val now = System.currentTimeMillis()

                    // P0-3 + R2-NEW-6 hardened: Only restore IN-PLACE when the existing local row is a
                    // positively verified slim thumbnail (outside 云翼本地保留) carrying the EXACT
                    // matching original SHA-1, whose LIVE on-disk size matches Room and is strictly
                    // smaller than the downloaded original, with matching mediaKind + extension family!
                    if (isSlimmedCloudOnly && !expectedSha1.isNullOrEmpty()) {
                        val existingRow = entity.primaryLocalId?.let { db.localMediaDao().getById(it) }
                        val existingUri = Uri.parse(existingLocalUriStr)
                        val existingDiskFile = LocalSlimmer.queryMediaStorePath(appContext, existingUri)?.let { File(it) }
                        val liveExistingSize = existingDiskFile?.takeIf { it.exists() && it.isFile }?.length()
                            ?: runCatching {
                                contentResolver.openAssetFileDescriptor(existingUri, "r")?.use { it.length }
                            }.getOrNull()
                            ?: -1L
                        val strictSlimHeaderMatches = if (!isVideo) {
                            LocalSlimmer.hasStrictExtSlimSha1(
                                context = appContext,
                                uri = existingUri,
                                expectedSha1 = expectedSha1,
                            )
                        } else {
                            LocalSlimmer.detectSlimSha1(
                                context = appContext,
                                uri = existingUri,
                                isVideo = true,
                            ) == expectedSha1
                        }
                        val canOverwriteInPlace = existingRow != null &&
                            existingRow.isSlimThumbnail &&
                            !SafeDeleteCoordinator.isPreservedLocalLocation(existingRow.relativePath, existingRow.bucketName) &&
                            liveExistingSize in 1L until tempFile.length() &&
                            liveExistingSize == existingRow.sizeBytes &&
                            existingRow.mediaKind == entity.mediaKind &&
                            sameExtensionFamily(existingRow.displayName, entity.displayName) &&
                            strictSlimHeaderMatches
                        if (canOverwriteInPlace) {
                            val restoredInPlace = LocalSlimmer.restoreOriginalInPlace(
                                context = appContext,
                                uri = existingUri,
                                downloadedOriginalFile = tempFile,
                                mimeType = entity.mimeType,
                            )
                            if (restoredInPlace) {
                                val updatedMtimeSec = existingDiskFile
                                    ?.takeIf { it.exists() && it.lastModified() > 0L }
                                    ?.let { it.lastModified() / 1000L }
                                    ?: queryMediaStoreDateModifiedSec(existingUri)
                                    ?: (now / 1000L)
                                db.localMediaDao().upsert(
                                    existingRow.copy(
                                        sizeBytes = tempFile.length(),
                                        dateModifiedSec = updatedMtimeSec,
                                        sha1 = actualSha1,
                                        isSlimThumbnail = false,
                                        scanGeneration = now,
                                    ),
                                )
                                reconciler.reconcile()
                                downloadCompletedMessage = entity.displayName
                                return@withContext Result.success(entity.displayName)
                            }
                        }
                    }

                    val collectionUri = if (isVideo) {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    }
                    val baseDir = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                    val cleanBucket = sanitizeFolderSegment(entity.bucketName)
                    val relativePath = if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY) {
                        when (entity.bucketName.trim().lowercase()) {
                            "camera" -> "${Environment.DIRECTORY_DCIM}/Camera/"
                            "screenshots", "snapshot", "截屏" -> "${Environment.DIRECTORY_DCIM}/Screenshots/"
                            "screenrecorder", "录屏" -> "${Environment.DIRECTORY_DCIM}/screenrecorder/"
                            "creative" -> "${Environment.DIRECTORY_DCIM}/Creative/"
                            "raw" -> "${Environment.DIRECTORY_DCIM}/Camera/Raw/"
                            else -> "$baseDir/$cleanBucket/"
                        }
                    } else {
                        "$baseDir/MiDriveGallery/$cleanBucket/"
                    }

                    // P2-9: Only overwrite an existing canonical file IN-PLACE if it is NOT in a preserved
                    // local folder AND we positively verify it is an official slim thumbnail carrying the
                    // exact matching original SHA-1! Wait for MediaScanner completion (bounded 3s) before
                    // rescanning MediaStore so SIZE isn't read stale.
                    if (cloudProvider.engineMode == CloudEngineMode.XIAOMI_GALLERY &&
                        !expectedSha1.isNullOrEmpty() &&
                        !SafeDeleteCoordinator.isPreservedLocalLocation(relativePath, entity.bucketName)
                    ) {
                        val existingThumbFile = File(
                            Environment.getExternalStorageDirectory(),
                            "$relativePath${entity.displayName}",
                        )
                        val strictCanonicalSlimMatches = if (!isVideo) {
                            LocalSlimmer.hasStrictExtSlimSha1(
                                context = appContext,
                                uri = Uri.fromFile(existingThumbFile),
                                expectedSha1 = expectedSha1,
                            )
                        } else {
                            com.midrive.gallery.rust.AetherNative.detectSlimSha1Path(existingThumbFile.absolutePath) == expectedSha1
                        }
                        val verifiedMatchingSlimThumb = existingThumbFile.exists() &&
                            existingThumbFile.isFile &&
                            existingThumbFile.length() < tempFile.length() &&
                            strictCanonicalSlimMatches
                        if (verifiedMatchingSlimThumb &&
                            LocalSlimmer.restoreOriginalAtDiskPath(
                                context = appContext,
                                targetFile = existingThumbFile,
                                downloadedOriginalFile = tempFile,
                                mimeType = entity.mimeType,
                                notifyMediaScanner = false,
                            )
                        ) {
                            awaitMediaScannerScan(existingThumbFile.absolutePath, entity.mimeType)
                            mediaStoreScanner.scan()
                            reconciler.reconcile()
                            downloadCompletedMessage = entity.displayName
                            return@withContext Result.success("$relativePath${entity.displayName}")
                        }
                    }

                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, entity.displayName)
                        put(MediaStore.MediaColumns.MIME_TYPE, entity.mimeType)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                        put(MediaStore.MediaColumns.DATE_TAKEN, entity.takenTimeMs)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }

                    val insertedUri = contentResolver.insert(collectionUri, values)
                        ?: throw IOException("无法写入系统 MediaStore 相册")

                    try {
                        val expectedBytes = tempFile.length()
                        val pfd = contentResolver.openFileDescriptor(insertedUri, "w")
                            ?: throw IOException("无法打开 MediaStore 写入描述符")
                        val copiedBytes = pfd.use { descriptor ->
                            FileOutputStream(descriptor.fileDescriptor).use { out ->
                                val n = FileInputStream(tempFile).use { input ->
                                    input.copyTo(out, DOWNLOAD_COPY_BUFFER_BYTES)
                                }
                                out.flush()
                                runCatching { descriptor.fileDescriptor.sync() }
                                n
                            }
                        }
                        if (copiedBytes != expectedBytes) {
                            throw IOException("保存本地原文件字节数不完整（已写入 $copiedBytes / $expectedBytes 字节）")
                        }

                        val doneValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        val cleared = contentResolver.update(insertedUri, doneValues, null, null)
                        if (cleared <= 0) {
                            throw IOException("无法解除 MediaStore 待写入锁定状态(IS_PENDING)")
                        }
                    } catch (writeErr: Exception) {
                        runCatching { contentResolver.delete(insertedUri, null, null) }
                        throw writeErr
                    }

                    val mediaStoreId = ContentUris.parseId(insertedUri)
                    val motionMeta = if (!isVideo) {
                        MotionPhotoParser.parse(contentResolver, insertedUri, tempFile.length(), entity.mimeType)
                    } else {
                        MotionPhotoParser.NOT_MOTION_PHOTO
                    }
                    val savedMtimeSec = queryMediaStoreDateModifiedSec(insertedUri) ?: (now / 1000L)

                    db.localMediaDao().upsert(
                        LocalMediaEntity(
                            mediaStoreId = mediaStoreId,
                            contentUri = insertedUri.toString(),
                            bucketId = cleanBucket.hashCode().toString(),
                            bucketName = entity.bucketName.ifBlank { cleanBucket },
                            relativePath = relativePath,
                            displayName = entity.displayName,
                            mimeType = entity.mimeType,
                            mediaKind = entity.mediaKind,
                            sizeBytes = tempFile.length(),
                            dateTakenMs = entity.takenTimeMs,
                            dateModifiedSec = savedMtimeSec,
                            width = entity.width,
                            height = entity.height,
                            durationMs = entity.durationMs,
                            sha1 = actualSha1,
                            isMotionPhoto = motionMeta.isMotionPhoto,
                            microVideoOffset = motionMeta.microVideoOffset,
                            isTrashed = false,
                            scanGeneration = now,
                            isSlimThumbnail = false,
                        ),
                    )
                    reconciler.reconcile()

                    downloadCompletedMessage = entity.displayName
                    Result.success("$relativePath${entity.displayName}")
                } catch (e: CancellationException) {
                    wasCancelled = true
                    throw e
                } catch (e: Exception) {
                    db.unifiedMediaDao().updateSyncStatus(
                        unifiedId = unifiedId,
                        syncStatus = SyncStatus.FAILED.name,
                        lastError = e.message ?: "保存原图到本地失败",
                    )
                    downloadErrorMessage = e.message ?: "保存原图到本地失败"
                    Result.failure(e)
                } finally {
                    downloadActive.set(false)
                    runCatching { tempFile.delete() }
                    withContext(NonCancellable) {
                        _syncProgress.update {
                            it.copy(
                                isDownloading = false,
                                currentDownloadFileName = null,
                                currentDownloadProgress = 0f,
                                currentDownloadBytes = 0L,
                                currentDownloadTotalBytes = 0L,
                            )
                        }
                        if (wasCancelled) {
                            syncNotificationManager.cancelDownloadProgressNotification()
                            runCatching {
                                db.unifiedMediaDao().updateSyncStatus(unifiedId, SyncStatus.IDLE.name, null)
                            }
                        } else {
                            syncNotificationManager.showDownloadComplete(
                                fileName = downloadCompletedMessage ?: entity.displayName,
                                errorMessage = downloadErrorMessage,
                            )
                        }
                    }
                }
            }
        }

    private suspend fun awaitMediaScannerScan(
        path: String,
        mimeType: String,
        timeoutMs: Long = 3_000L,
    ) {
        val deferred = kotlinx.coroutines.CompletableDeferred<Unit>()
        runCatching {
            android.media.MediaScannerConnection.scanFile(
                appContext,
                arrayOf(path),
                arrayOf(mimeType.ifBlank { "image/jpeg" }),
            ) { _, _ ->
                deferred.complete(Unit)
            }
        }.onFailure {
            deferred.complete(Unit)
        }
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }
    }

    private fun queryMediaStoreDateModifiedSec(uri: Uri): Long? = runCatching {
        contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DATE_MODIFIED),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0).takeIf { it > 0L } else null
        }
    }.getOrNull()

    internal fun backupScope(): String? = cloudProvider.currentSession()?.let {
        "${settingsStore.sessionScope(it.userId)}_${cloudProvider.engineMode.name}"
    }

    override fun enqueueAutoBackupNow() {
        val current = settingsStore.current()
        AutoBackupWorker.enqueueOneTime(appContext, wifiOnly = current.wifiOnlyBackup, scope = backupScope() ?: return)
    }

    // -------------------------------------------------------------------------
    // Safe 3-Way Delete / Smart Space Reclaim / Exclusion / Trash / Streaming
    // -------------------------------------------------------------------------

    override fun buildDeletePlan(items: List<UnifiedMediaItem>): DeletePlan =
        safeDeleteCoordinator.buildDeletePlan(items)

    override suspend fun executeDelete(
        items: List<UnifiedMediaItem>,
        mode: DeleteMode,
        directReleaseConfirmed: Boolean,
    ): DeleteExecutionResult = try {
        val result = safeDeleteCoordinator.executeDelete(items, mode, directReleaseConfirmed)
        notifyDeleteResult(result)
        result
    } catch (e: Throwable) {
        syncNotificationManager.cancelReleaseNotification()
        throw e
    }

    override fun cancelActiveDelete() {
        safeDeleteCoordinator.cancelActiveDelete()
    }

    override suspend fun continueAfterLocalApproval(
        pendingBatchId: String,
        approved: Boolean,
    ): DeleteExecutionResult = try {
        val result = safeDeleteCoordinator.continueAfterLocalApproval(pendingBatchId, approved)
        notifyDeleteResult(result)
        result
    } catch (e: Throwable) {
        syncNotificationManager.cancelReleaseNotification()
        throw e
    }

    override suspend fun clearPendingCloudDeletes() {
        safeDeleteCoordinator.clearPendingCloudDeletes()
    }

    private fun notifyDeleteResult(result: DeleteExecutionResult) {
        when (result) {
            is DeleteExecutionResult.Completed -> syncNotificationManager.showReleaseComplete(result)
            else -> syncNotificationManager.cancelReleaseNotification()
        }
    }

    override suspend fun queryReclaimableItems(
        videosOnly: Boolean,
        olderThanDays: Int?,
        bucketName: String?,
        limit: Int,
    ): List<UnifiedMediaItem> = withContext(Dispatchers.IO) {
        val safeLimit = limit.coerceIn(1, 2000)
        val cleanBucket = bucketName?.takeIf { it.isNotBlank() }
        // P1-1: Honor bucketName scope across ALL Smart Space Reclaim options!
        val entities = when {
            videosOnly && cleanBucket != null ->
                db.unifiedMediaDao().getReleasableVideosByBucket(cleanBucket, safeLimit)
            videosOnly ->
                db.unifiedMediaDao().getReleasableVideos(safeLimit)
            olderThanDays != null && olderThanDays > 0 -> {
                val cutoffMs = System.currentTimeMillis() - olderThanDays.toLong() * 24L * 60L * 60L * 1000L
                if (cleanBucket != null) {
                    db.unifiedMediaDao().getReleasableOlderThanByBucket(cleanBucket, cutoffMs, safeLimit)
                } else {
                    db.unifiedMediaDao().getReleasableOlderThan(cutoffMs, safeLimit)
                }
            }
            cleanBucket != null -> db.unifiedMediaDao().getReleasableByBucket(cleanBucket, safeLimit)
            else -> db.unifiedMediaDao().getReleasableLargest(safeLimit)
        }
        entities.map { it.toDomain() }
    }

    override suspend fun removeFromExclusionList(sha1: String) = withContext(Dispatchers.IO) {
        db.uploadExclusionDao().deleteBySha1(sha1.trim().lowercase())
        updatePendingUploadCount()
    }

    override suspend fun listCloudTrash(
        cursor: String?,
    ): Result<Pair<List<CloudTrashItem>, String?>> = withContext(Dispatchers.IO) {
        if (cloudProvider.currentSession() == null) {
            return@withContext Result.failure(CloudException.Unauthorized())
        }
        runCatching {
            val page = cloudProvider.listTrash(cursor)
            val next = if (page.hasMore) page.nextCursor else null
            page.items to next
        }
    }

    override suspend fun restoreCloudTrash(trashItemId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (cloudProvider.currentSession() == null) {
                return@withContext Result.failure(CloudException.Unauthorized())
            }
            runCatching {
                cloudProvider.restoreFromTrash(trashItemId)
                // Re-sync cloud index serialized under refreshMutex so restored item appears immediately.
                runCatching {
                    refreshMutex.withLock {
                        syncCloudIndexInternal()
                    }
                }
                Unit
            }
        }

    override suspend fun purgeCloudTrash(trashItemId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (cloudProvider.currentSession() == null) {
                return@withContext Result.failure(CloudException.Unauthorized())
            }
            runCatching {
                cloudProvider.purgeFromTrash(trashItemId)
            }
        }

    override suspend fun resolveCloudVideoUrl(cloudFileId: String): Result<CloudDownloadSpec> =
        withContext(Dispatchers.IO) {
            if (cloudProvider.currentSession() == null) {
                return@withContext Result.failure(CloudException.Unauthorized())
            }
            runCatching {
                cloudProvider.resolveDownloadSpec(cloudFileId)
            }
        }

    override suspend fun clearThumbnailCache(): Long = withContext(Dispatchers.IO) {
        val freed = CloudThumbnailFetcher.clearCache(appContext)
        onClearCoilCaches()
        freed
    }

    override suspend fun updateSettings(transform: (AppSettings) -> AppSettings) =
        withContext(Dispatchers.IO) {
            val updated = settingsStore.update(transform)
            AutoBackupWorker.syncPeriodicSchedule(
                context = appContext,
                scope = backupScope(),
                enabled = updated.autoBackupEnabled,
                wifiOnly = updated.wifiOnlyBackup,
            )
            updatePendingUploadCount()
        }

    internal suspend fun updatePendingUploadCount() {
        if (_syncProgress.value.isUploading) return
        val count = runCatching { getAutoBackupCandidates().size }.getOrDefault(0)
        _syncProgress.update { cur ->
            if (cur.isUploading) cur else cur.copy(pendingUploadCount = count)
        }
    }

    private fun nextCloudSyncGeneration(): Long {
        while (true) {
            val prev = lastCloudSyncGeneration.get()
            val next = maxOf(System.currentTimeMillis(), prev + 1L)
            if (lastCloudSyncGeneration.compareAndSet(prev, next)) {
                return next
            }
        }
    }

    private fun sanitizeFolderSegment(raw: String): String =
        raw.trim()
            .replace(Regex("[/\\\\:*?\"<>|]"), "_")
            .trim('.')
            .ifBlank { "Camera" }

    private fun sameExtensionFamily(existingName: String, targetName: String): Boolean {
        fun normalize(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg", "jpe" -> "jpg"
            "heic", "heif" -> "heic"
            "mp4", "m4v" -> "mp4"
            else -> name.substringAfterLast('.', "").lowercase()
        }
        val a = normalize(existingName)
        val b = normalize(targetName)
        return a.isNotEmpty() && a == b
    }

    private fun inferMimeType(fileName: String, extension: String?, kind: MediaKind): String {
        val ext = (extension?.takeIf { it.isNotBlank() } ?: fileName.substringAfterLast('.', ""))
            .trimStart('.')
            .lowercase()
        return when (ext) {
            "jpg", "jpeg", "jpe" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "dng" -> "image/x-adobe-dng"
            "bmp" -> "image/bmp"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "avi" -> "video/x-msvideo"
            else -> if (kind == MediaKind.VIDEO) "video/mp4" else "image/jpeg"
        }
    }

    companion object {
        private const val THUMBS_FOLDER_NAME = ".thumbs"
        private const val GALLERY_CAMERA_ALBUM_ID = "1"
        private const val GALLERY_LIST_PAGE_LIMIT = 100
        private const val GALLERY_ALBUM_MAX_PAGES = 20
        private const val GALLERY_FOREGROUND_DELTA_MAX_PAGES = 10
        private const val GALLERY_HARD_MAX_PAGES = 2000
        private const val GALLERY_BACKFILL_RECONCILE_STRIDE = 10
        private const val FULL_RECONCILE_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L
        private const val STARTUP_CLOUD_FRESHNESS_MS = 15L * 60L * 1000L // 15 min: skip cold-start cloud sync when fresh
        private const val ALBUM_CACHE_TTL_MS = 6L * 60L * 60L * 1000L    // 6 hours: reuse cached album names
        private const val CLOUD_LIST_PAGE_LIMIT = 1000
        private const val MAX_CLOUD_PAGES_PER_FOLDER = 200
        private const val MAX_CLOUD_SCAN_DEPTH = 4
        private const val SQL_IN_CHUNK_SIZE = 500
        private const val DOWNLOAD_COPY_BUFFER_BYTES = 256 * 1024
        private const val SLIM_SCAN_SCHEMA_VERSION = 3
    }
}
