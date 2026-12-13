package com.midrive.gallery.data.update

import com.midrive.gallery.domain.AppUpdateInfo
import com.midrive.gallery.domain.AppUpdateManagerApi
import com.midrive.gallery.domain.AppUpdateUiState
import com.midrive.gallery.domain.ManualCheckFeedback
import com.midrive.gallery.domain.ReleaseApkAsset
import com.midrive.gallery.domain.SemVer
import com.midrive.gallery.domain.UpdateDownloadProgress
import com.midrive.gallery.domain.UpdatePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Serializable
internal data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    @SerialName("name") val name: String? = null,
    @SerialName("body") val body: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    @SerialName("draft") val draft: Boolean = false,
    @SerialName("prerelease") val prerelease: Boolean = false,
    @SerialName("assets") val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
internal data class GitHubAssetDto(
    @SerialName("name") val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    @SerialName("size") val size: Long = 0L,
    @SerialName("content_type") val contentType: String? = null,
)

/**
 * Pure-JVM GitHub Releases update checker, streaming APK downloader, SHA-256 integrity verifier,
 * and install coordinator implementing [AppUpdateManagerApi].
 */
class AppUpdateManager(
    private val okHttpClient: OkHttpClient,
    private val updatesDir: File,
    private val currentVersionName: String,
    private val supportedAbisProvider: () -> List<String>,
    private val isAutoCheckEnabled: () -> Boolean,
    private val latestReleaseUrl: String = DEFAULT_LATEST_RELEASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val launchDelayMs: Long = 1_500L,
) : AppUpdateManagerApi {

    private val metadataClient: OkHttpClient = okHttpClient.newBuilder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val downloadClient: OkHttpClient = okHttpClient.newBuilder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val userAgent: String = "Aether-Android/$currentVersionName"

    private val _uiState = MutableStateFlow(
        AppUpdateUiState(currentVersionName = currentVersionName),
    )
    override val uiState: StateFlow<AppUpdateUiState> = _uiState.asStateFlow()

    private val _installRequests = Channel<File>(capacity = Channel.BUFFERED)
    override val installRequests: Flow<File> = _installRequests.receiveAsFlow()

    private val launchCheckStarted = AtomicBoolean(false)

    private val checkLock = Any()
    private var activeCheckJob: Job? = null
    private var activeCheckWakeUp: CompletableDeferred<Unit>? = null
    private var activeCheckPromotedToManual: Boolean = false

    private val downloadLock = Any()
    private val downloadSeq = AtomicLong(0L)
    private var activeDownload: ActiveDownload? = null

    private class ActiveDownload(
        val id: Long,
        val cancelFlag: AtomicBoolean = AtomicBoolean(false),
        @Volatile var call: Call? = null,
        @Volatile var job: Job? = null,
    )

    private sealed interface ReleaseCheckOutcome {
        data class UpdateAvailable(val info: AppUpdateInfo) : ReleaseCheckOutcome
        data object UpToDate : ReleaseCheckOutcome
        data class Failure(val message: String) : ReleaseCheckOutcome
    }

    override fun checkForUpdateOnLaunch() {
        if (!launchCheckStarted.compareAndSet(false, true)) return
        if (!isAutoCheckEnabled()) return

        synchronized(checkLock) {
            if (activeCheckJob?.isActive == true) return
            val wakeUp = CompletableDeferred<Unit>()
            activeCheckWakeUp = wakeUp
            activeCheckPromotedToManual = false
            activeCheckJob = scope.launch {
                try {
                    if (launchDelayMs > 0L) {
                        withTimeoutOrNull(launchDelayMs) {
                            wakeUp.await()
                        }
                    }
                    val promoted = synchronized(checkLock) { activeCheckPromotedToManual }
                    if (!promoted && !isAutoCheckEnabled()) {
                        return@launch
                    }
                    executeReleaseCheck()
                } finally {
                    synchronized(checkLock) {
                        if (activeCheckWakeUp === wakeUp) {
                            activeCheckJob = null
                            activeCheckWakeUp = null
                            activeCheckPromotedToManual = false
                        }
                    }
                }
            }
        }
    }

    override fun checkForUpdateManually() {
        val currentPhase = _uiState.value.phase
        if (isBusyDownloadOrInstallPhase(currentPhase)) {
            _uiState.update { it.copy(showDialog = true) }
            return
        }

        synchronized(checkLock) {
            if (activeCheckJob?.isActive == true) {
                activeCheckPromotedToManual = true
                _uiState.update { it.copy(manualFeedback = ManualCheckFeedback.Checking) }
                activeCheckWakeUp?.complete(Unit)
                return
            }

            val wakeUp = CompletableDeferred<Unit>().apply { complete(Unit) }
            activeCheckWakeUp = wakeUp
            activeCheckPromotedToManual = true
            _uiState.update { it.copy(manualFeedback = ManualCheckFeedback.Checking) }
            activeCheckJob = scope.launch {
                try {
                    executeReleaseCheck()
                } finally {
                    synchronized(checkLock) {
                        if (activeCheckWakeUp === wakeUp) {
                            activeCheckJob = null
                            activeCheckWakeUp = null
                            activeCheckPromotedToManual = false
                        }
                    }
                }
            }
        }
    }

    override fun openDialogIfAvailable() {
        _uiState.update { state ->
            if (state.phase != UpdatePhase.Idle) state.copy(showDialog = true) else state
        }
    }

    override fun dismissDialog() {
        _uiState.update { it.copy(showDialog = false) }
    }

    override fun startDownload() {
        val info = _uiState.value.availableUpdateInfo ?: return
        val apkAsset = info.apkAsset
        if (apkAsset == null || apkAsset.isUnsigned) {
            val message = if (apkAsset?.isUnsigned == true) {
                "当前版本仅提供未签名 APK，系统无法直接覆盖安装，请前往浏览器下载"
            } else {
                "当前版本未提供可直接下载的 APK 安装包，请前往浏览器下载"
            }
            _uiState.update {
                it.copy(
                    phase = UpdatePhase.Error(
                        info = info,
                        message = message,
                        canRetryDownload = false,
                    ),
                    showDialog = true,
                )
            }
            return
        }

        val previousJob: Job?
        val session: ActiveDownload
        synchronized(downloadLock) {
            val existing = activeDownload
            if (existing != null && !existing.cancelFlag.get() && existing.job?.isActive == true) {
                _uiState.update { it.copy(showDialog = true) }
                return
            }
            previousJob = existing?.job
            session = ActiveDownload(id = downloadSeq.incrementAndGet())
            activeDownload = session
            _uiState.update {
                it.copy(
                    phase = UpdatePhase.PreparingDownload(info),
                    showDialog = true,
                )
            }
            session.job = scope.launch(ioDispatcher) {
                previousJob?.join()
                runDownloadPipeline(session, info, apkAsset)
            }
        }
    }

    override fun cancelDownload() {
        val info = _uiState.value.availableUpdateInfo
        val sessionToCancel: ActiveDownload?
        synchronized(downloadLock) {
            sessionToCancel = activeDownload
            sessionToCancel?.cancelFlag?.set(true)
        }
        sessionToCancel?.call?.cancel()
        sessionToCancel?.job?.cancel()
        if (info != null) {
            _uiState.update { state ->
                if (state.phase is UpdatePhase.PreparingDownload ||
                    state.phase is UpdatePhase.Downloading ||
                    state.phase is UpdatePhase.Verifying
                ) {
                    state.copy(phase = UpdatePhase.Available(info))
                } else {
                    state
                }
            }
        }
    }

    override fun onInstallPermissionRequired(
        info: AppUpdateInfo,
        apkFile: File,
        sha256Verified: Boolean,
    ) {
        _uiState.update {
            it.copy(
                phase = UpdatePhase.AwaitingInstallPermission(
                    info = info,
                    apkFile = apkFile,
                    sha256Verified = sha256Verified,
                    permissionDenied = false,
                ),
                showDialog = true,
            )
        }
    }

    override fun onInstallPermissionResult(granted: Boolean) {
        val current = _uiState.value.phase
        if (current !is UpdatePhase.AwaitingInstallPermission) return
        if (granted) {
            if (current.apkFile.isFile && current.apkFile.length() > 0L) {
                _uiState.update {
                    it.copy(
                        phase = UpdatePhase.ReadyToInstall(
                            info = current.info,
                            apkFile = current.apkFile,
                            sha256Verified = current.sha256Verified,
                        ),
                        showDialog = true,
                    )
                }
                _installRequests.trySend(current.apkFile)
            } else {
                _uiState.update {
                    it.copy(
                        phase = UpdatePhase.Error(
                            info = current.info,
                            message = "安装包缓存已被清理，请重新下载",
                            canRetryDownload = current.info.apkAsset?.let { asset -> !asset.isUnsigned } == true,
                        ),
                        showDialog = true,
                    )
                }
            }
        } else {
            _uiState.update {
                it.copy(
                    phase = current.copy(permissionDenied = true),
                    showDialog = true,
                )
            }
        }
    }

    override fun reportInstallError(message: String) {
        val currentInfo = _uiState.value.availableUpdateInfo
        val canRetry = currentInfo?.apkAsset?.let { !it.isUnsigned } == true
        _uiState.update {
            it.copy(
                phase = UpdatePhase.Error(
                    info = currentInfo,
                    message = message.ifBlank { "拉起系统安装器失败，请尝试在浏览器下载安装" },
                    canRetryDownload = canRetry,
                ),
                showDialog = true,
            )
        }
    }

    private suspend fun executeReleaseCheck() {
        val outcome = withContext(ioDispatcher) {
            fetchAndEvaluateLatestRelease()
        }

        if (outcome is ReleaseCheckOutcome.UpToDate &&
            !isDownloadInProgress() &&
            !isBusyDownloadOrInstallPhase(_uiState.value.phase)
        ) {
            withContext(ioDispatcher) {
                cleanUpdatesDir(keepFileName = null)
            }
        }

        synchronized(checkLock) {
            val isManual = activeCheckPromotedToManual
            if (isDownloadInProgress()) {
                if (isManual) {
                    _uiState.update { state ->
                        if (state.manualFeedback is ManualCheckFeedback.Checking) {
                            state.copy(manualFeedback = ManualCheckFeedback.None)
                        } else {
                            state
                        }
                    }
                }
                return
            }

            when (outcome) {
                is ReleaseCheckOutcome.UpdateAvailable -> {
                    _uiState.update { state ->
                        if (isBusyDownloadOrInstallPhase(state.phase)) {
                            if (isManual) {
                                state.copy(manualFeedback = ManualCheckFeedback.UpdateFound(outcome.info.tagName))
                            } else {
                                state
                            }
                        } else {
                            state.copy(
                                phase = UpdatePhase.Available(outcome.info),
                                showDialog = true,
                                manualFeedback = if (isManual) {
                                    ManualCheckFeedback.UpdateFound(outcome.info.tagName)
                                } else {
                                    state.manualFeedback
                                },
                            )
                        }
                    }
                }

                ReleaseCheckOutcome.UpToDate -> {
                    _uiState.update { state ->
                        if (isBusyDownloadOrInstallPhase(state.phase)) {
                            if (isManual) {
                                state.copy(manualFeedback = ManualCheckFeedback.UpToDate(currentVersionName))
                            } else {
                                state
                            }
                        } else if (isManual) {
                            state.copy(
                                phase = UpdatePhase.Idle,
                                showDialog = false,
                                manualFeedback = ManualCheckFeedback.UpToDate(currentVersionName),
                            )
                        } else {
                            state.copy(
                                phase = UpdatePhase.Idle,
                                showDialog = false,
                            )
                        }
                    }
                }

                is ReleaseCheckOutcome.Failure -> {
                    if (isManual) {
                        _uiState.update { state ->
                            if (isBusyDownloadOrInstallPhase(state.phase)) {
                                state.copy(manualFeedback = ManualCheckFeedback.Failed(outcome.message))
                            } else if (state.showDialog &&
                                (state.phase is UpdatePhase.Error || state.phase is UpdatePhase.Available)
                            ) {
                                state.copy(
                                    phase = UpdatePhase.Error(
                                        info = state.availableUpdateInfo,
                                        message = outcome.message,
                                        canRetryDownload = state.availableUpdateInfo?.apkAsset?.let { !it.isUnsigned } == true,
                                    ),
                                    showDialog = true,
                                    manualFeedback = ManualCheckFeedback.Failed(outcome.message),
                                )
                            } else {
                                state.copy(
                                    showDialog = false,
                                    manualFeedback = ManualCheckFeedback.Failed(outcome.message),
                                )
                            }
                        }
                    }
                    // Silent launch check intentionally swallows check errors without opening a dialog.
                }
            }
        }
    }

    private fun fetchAndEvaluateLatestRelease(): ReleaseCheckOutcome {
        return try {
            val request = Request.Builder()
                .url(latestReleaseUrl)
                .header("Accept", GITHUB_ACCEPT_HEADER)
                .header("X-GitHub-Api-Version", GITHUB_API_VERSION)
                .header("User-Agent", userAgent)
                .get()
                .build()

            metadataClient.newCall(request).execute().use { response ->
                when {
                    response.code == 403 || response.code == 429 -> {
                        val remaining = response.header("X-RateLimit-Remaining")
                        val message = if (response.code == 429 || remaining == "0") {
                            "GitHub API 访问频率受限，请稍后重试或前往浏览器查看"
                        } else {
                            "GitHub API 访问受限（HTTP ${response.code}），请稍后重试或前往浏览器查看"
                        }
                        ReleaseCheckOutcome.Failure(message)
                    }

                    response.code == 404 -> {
                        ReleaseCheckOutcome.Failure("未找到正式发布版本，可前往 GitHub Releases 查看")
                    }

                    !response.isSuccessful -> {
                        ReleaseCheckOutcome.Failure("检查更新失败（HTTP ${response.code}），请稍后重试")
                    }

                    else -> {
                        val bodyString = response.body?.string().orEmpty()
                        if (bodyString.isBlank()) {
                            return ReleaseCheckOutcome.Failure("GitHub 返回了空响应，请稍后重试")
                        }
                        val release = try {
                            json.decodeFromString(GitHubReleaseDto.serializer(), bodyString)
                        } catch (_: Exception) {
                            return ReleaseCheckOutcome.Failure("解析更新信息失败，请前往 GitHub Releases 查看")
                        }

                        if (release.draft || release.prerelease) {
                            return ReleaseCheckOutcome.UpToDate
                        }

                        val tagName = release.tagName.trim()
                        if (tagName.isEmpty()) {
                            return ReleaseCheckOutcome.Failure("解析版本标签失败，请前往 GitHub Releases 查看")
                        }

                        if (!SemVer.isNewer(remoteTag = tagName, currentVersion = currentVersionName)) {
                            return ReleaseCheckOutcome.UpToDate
                        }

                        val supportedAbis = runCatching { supportedAbisProvider() }.getOrDefault(emptyList())
                        val bestApk = selectBestApkAsset(
                            tagName = tagName,
                            assets = release.assets,
                            supportedAbis = supportedAbis,
                        )
                        val checksumsUrl = release.assets.firstOrNull { asset ->
                            asset.name.trim().equals(CHECKSUMS_FILE_NAME, ignoreCase = true) &&
                                asset.browserDownloadUrl.isNotBlank()
                        }?.browserDownloadUrl?.trim()

                        val cleanVersion = tagName.removePrefix("v").removePrefix("V")
                        val title = release.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Aether $tagName"
                        val htmlUrl = release.htmlUrl?.trim()
                            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                            ?: RELEASES_PAGE_URL

                        ReleaseCheckOutcome.UpdateAvailable(
                            AppUpdateInfo(
                                tagName = tagName,
                                versionName = cleanVersion,
                                title = title,
                                changelog = extractChangelog(release.body),
                                htmlUrl = htmlUrl,
                                apkAsset = bestApk,
                                checksumsUrl = checksumsUrl,
                            ),
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            ReleaseCheckOutcome.Failure("网络连接失败，无法检查更新，请检查网络后重试")
        } catch (_: Exception) {
            ReleaseCheckOutcome.Failure("检查更新时发生异常，请稍后重试")
        }
    }

    private suspend fun runDownloadPipeline(
        session: ActiveDownload,
        info: AppUpdateInfo,
        apkAsset: ReleaseApkAsset,
    ) {
        val safeName = sanitizeApkFileName(apkAsset.name)
        val targetFile = File(updatesDir, safeName)
        val tmpFile = File(updatesDir, "$safeName.tmp")
        var deleteTmpOnExit = true

        try {
            if (!isCurrentSession(session)) return

            if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                emitDownloadError(session, info, "无法创建更新缓存目录，请检查存储空间", canRetry = true)
                return
            }

            val canonicalDir = updatesDir.canonicalFile
            if (targetFile.canonicalFile.parentFile != canonicalDir ||
                tmpFile.canonicalFile.parentFile != canonicalDir
            ) {
                emitDownloadError(session, info, "安装包文件名异常，已拒绝写入", canRetry = false)
                return
            }

            // 1. Fail-closed checksum resolution BEFORE downloading APK if SHA256SUMS.txt exists
            val expectedSha256: String? = if (!info.checksumsUrl.isNullOrBlank()) {
                val sumsResult = fetchSha256Sums(session, info.checksumsUrl)
                if (!isCurrentSession(session)) return
                val sumsMap = sumsResult.getOrElse { err ->
                    emitDownloadError(
                        session = session,
                        info = info,
                        message = err.message ?: "获取 SHA-256 校验文件失败，已停止下载，请重试",
                        canRetry = true,
                    )
                    return
                }
                val expected = findExpectedSha256(sumsMap, apkAsset.name, safeName)
                if (expected == null) {
                    emitDownloadError(
                        session = session,
                        info = info,
                        message = "校验文件中未找到 ${apkAsset.name} 的 SHA-256 摘要，已停止下载，请重试或前往浏览器下载",
                        canRetry = true,
                    )
                    return
                }
                expected
            } else {
                null
            }

            // 2. Clean stale cached files and reuse verified cached APK when valid
            cleanUpdatesDir(keepFileName = safeName)

            if (targetFile.isFile && targetFile.length() > 0L) {
                if (expectedSha256 != null) {
                    updatePhaseIfCurrent(session, UpdatePhase.Verifying(info))
                    val cachedSha256 = computeFileSha256(targetFile)
                    if (!isCurrentSession(session)) return
                    if (cachedSha256.equals(expectedSha256, ignoreCase = true)) {
                        deleteTmpOnExit = false
                        updatePhaseIfCurrent(
                            session = session,
                            phase = UpdatePhase.ReadyToInstall(
                                info = info,
                                apkFile = targetFile,
                                sha256Verified = true,
                            ),
                            forceShowDialog = true,
                        )
                        _installRequests.trySend(targetFile)
                        return
                    } else {
                        runCatching { targetFile.delete() }
                    }
                } else {
                    // Never blindly reuse an unverified APK cache without checksums.
                    runCatching { targetFile.delete() }
                }
            }

            // 3. Stream download to .tmp while hashing SHA-256 on the fly
            if (tmpFile.exists()) {
                runCatching { tmpFile.delete() }
            }

            val initialTotal = apkAsset.sizeBytes.takeIf { it > 0L } ?: -1L
            updatePhaseIfCurrent(
                session,
                UpdatePhase.Downloading(
                    info = info,
                    progress = UpdateDownloadProgress(downloadedBytes = 0L, totalBytes = initialTotal),
                ),
            )

            val request = Request.Builder()
                .url(apkAsset.downloadUrl)
                .header("User-Agent", userAgent)
                .get()
                .build()

            val call = downloadClient.newCall(request)
            synchronized(downloadLock) {
                if (session.cancelFlag.get() || activeDownload?.id != session.id) {
                    return
                }
                session.call = call
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var downloadedBytes = 0L
            var responseContentLength = -1L

            call.execute().use { response ->
                if (!response.isSuccessful) {
                    emitDownloadError(
                        session = session,
                        info = info,
                        message = "安装包下载失败（HTTP ${response.code}），请重试或前往浏览器下载",
                        canRetry = true,
                    )
                    return
                }

                val body = response.body
                if (body == null) {
                    emitDownloadError(
                        session = session,
                        info = info,
                        message = "下载响应为空，请重试",
                        canRetry = true,
                    )
                    return
                }

                responseContentLength = body.contentLength()
                val totalBytes = when {
                    responseContentLength > 0L -> responseContentLength
                    apkAsset.sizeBytes > 0L -> apkAsset.sizeBytes
                    else -> -1L
                }

                val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                var lastEmitTimeMs = 0L
                var lastEmitPercent = -1

                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        while (true) {
                            if (!currentCoroutineContext().isActive || session.cancelFlag.get()) {
                                throw CancellationException("Download cancelled by user")
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            if (read == 0) continue

                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloadedBytes += read

                            val nowMs = System.currentTimeMillis()
                            val percent = if (totalBytes > 0L) {
                                ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                -1
                            }
                            val shouldEmit = (nowMs - lastEmitTimeMs >= PROGRESS_EMIT_INTERVAL_MS) ||
                                (percent >= 0 && percent != lastEmitPercent) ||
                                (totalBytes > 0L && downloadedBytes >= totalBytes)

                            if (shouldEmit) {
                                updatePhaseIfCurrent(
                                    session,
                                    UpdatePhase.Downloading(
                                        info = info,
                                        progress = UpdateDownloadProgress(
                                            downloadedBytes = downloadedBytes,
                                            totalBytes = totalBytes,
                                        ),
                                    ),
                                )
                                lastEmitTimeMs = nowMs
                                lastEmitPercent = percent
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (!isCurrentSession(session)) return

            if (downloadedBytes <= 0L) {
                emitDownloadError(session, info, "下载的安装包为空，请重试", canRetry = true)
                return
            }

            if (responseContentLength > 0L && downloadedBytes != responseContentLength) {
                emitDownloadError(
                    session = session,
                    info = info,
                    message = "安装包下载不完整（已接收 $downloadedBytes / $responseContentLength 字节），请重试",
                    canRetry = true,
                )
                return
            }

            // 4. Verify SHA-256 and atomically promote .tmp -> .apk
            updatePhaseIfCurrent(session, UpdatePhase.Verifying(info))

            val actualSha256 = digest.digest().toHexLower()
            val sha256Verified = if (expectedSha256 != null) {
                if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    emitDownloadError(
                        session = session,
                        info = info,
                        message = "安装包 SHA-256 校验失败，已删除异常文件，请重试或前往浏览器下载",
                        canRetry = true,
                    )
                    return
                }
                true
            } else {
                false
            }

            moveAtomically(tmpFile, targetFile)
            deleteTmpOnExit = false

            if (!isCurrentSession(session)) return

            updatePhaseIfCurrent(
                session = session,
                phase = UpdatePhase.ReadyToInstall(
                    info = info,
                    apkFile = targetFile,
                    sha256Verified = sha256Verified,
                ),
                forceShowDialog = true,
            )
            _installRequests.trySend(targetFile)
        } catch (ce: CancellationException) {
            if (session.cancelFlag.get()) {
                restoreAvailableIfCancelled(session, info)
            } else {
                throw ce
            }
        } catch (ioe: IOException) {
            if (session.cancelFlag.get()) {
                restoreAvailableIfCancelled(session, info)
            } else {
                emitDownloadError(
                    session = session,
                    info = info,
                    message = "下载中断：${ioe.message?.takeIf { it.isNotBlank() } ?: "网络连接异常"}，请重试或前往浏览器下载",
                    canRetry = true,
                )
            }
        } catch (e: Exception) {
            if (session.cancelFlag.get()) {
                restoreAvailableIfCancelled(session, info)
            } else {
                emitDownloadError(
                    session = session,
                    info = info,
                    message = "下载更新失败：${e.message?.takeIf { it.isNotBlank() } ?: "未知错误"}，请重试",
                    canRetry = true,
                )
            }
        } finally {
            if (deleteTmpOnExit) {
                runCatching {
                    if (tmpFile.exists()) tmpFile.delete()
                }
            }
            synchronized(downloadLock) {
                session.call = null
                if (activeDownload?.id == session.id) {
                    activeDownload = null
                }
            }
        }
    }

    private fun fetchSha256Sums(
        session: ActiveDownload,
        checksumsUrl: String,
    ): Result<Map<String, String>> {
        return try {
            val request = Request.Builder()
                .url(checksumsUrl)
                .header("User-Agent", userAgent)
                .get()
                .build()

            val call = metadataClient.newCall(request)
            synchronized(downloadLock) {
                if (session.cancelFlag.get() || activeDownload?.id != session.id) {
                    throw CancellationException("Download cancelled")
                }
                session.call = call
            }

            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("获取 SHA-256 校验文件失败（HTTP ${response.code}），已停止下载，请重试")
                }
                val body = response.body
                    ?: throw IOException("SHA-256 校验文件为空，已停止下载，请重试")
                if (body.contentLength() > MAX_CHECKSUM_FILE_BYTES) {
                    throw IOException("SHA-256 校验文件体积异常，已拒绝下载")
                }
                val text = body.byteStream().use { input ->
                    readBoundedUtf8(input, MAX_CHECKSUM_FILE_BYTES)
                }
                val parsed = parseSha256Sums(text)
                if (parsed.isEmpty()) {
                    throw IOException("SHA-256 校验文件格式无效，已停止下载，请重试")
                }
                Result.success(parsed)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun findExpectedSha256(
        sums: Map<String, String>,
        rawAssetName: String,
        safeName: String,
    ): String? {
        val trimmedRaw = rawAssetName.trim()
        return sums[trimmedRaw]
            ?: sums[safeName]
            ?: sums.entries.firstOrNull { it.key.equals(trimmedRaw, ignoreCase = true) }?.value
            ?: sums.entries.firstOrNull { it.key.equals(safeName, ignoreCase = true) }?.value
    }

    private fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexLower()
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun cleanUpdatesDir(keepFileName: String?) {
        if (!updatesDir.isDirectory) return
        updatesDir.listFiles()?.forEach { child ->
            if (!child.isFile) return@forEach
            val name = child.name
            if (keepFileName != null && name == keepFileName) return@forEach
            if (name.endsWith(".apk", ignoreCase = true) || name.endsWith(".tmp", ignoreCase = true)) {
                runCatching { child.delete() }
            }
        }
    }

    private fun readBoundedUtf8(input: InputStream, maxBytes: Long): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("SHA-256 校验文件体积异常，已拒绝下载")
            }
            output.write(buffer, 0, read)
        }
        return String(output.toByteArray(), Charsets.UTF_8)
    }

    private fun isBusyDownloadOrInstallPhase(phase: UpdatePhase): Boolean =
        phase is UpdatePhase.PreparingDownload ||
            phase is UpdatePhase.Downloading ||
            phase is UpdatePhase.Verifying ||
            phase is UpdatePhase.ReadyToInstall ||
            phase is UpdatePhase.AwaitingInstallPermission

    private fun isDownloadInProgress(): Boolean = synchronized(downloadLock) {
        val active = activeDownload
        active != null && !active.cancelFlag.get() && active.job?.isActive == true
    }

    private fun isCurrentSession(session: ActiveDownload): Boolean = synchronized(downloadLock) {
        activeDownload?.id == session.id && !session.cancelFlag.get()
    }

    private fun updatePhaseIfCurrent(
        session: ActiveDownload,
        phase: UpdatePhase,
        forceShowDialog: Boolean = false,
    ) {
        if (!isCurrentSession(session)) return
        _uiState.update { state ->
            state.copy(
                phase = phase,
                showDialog = if (forceShowDialog) true else state.showDialog,
            )
        }
    }

    private fun restoreAvailableIfCancelled(session: ActiveDownload, info: AppUpdateInfo) {
        val stillSameSession = synchronized(downloadLock) {
            activeDownload == null || activeDownload?.id == session.id
        }
        if (!stillSameSession) return
        _uiState.update { state ->
            if (state.phase is UpdatePhase.PreparingDownload ||
                state.phase is UpdatePhase.Downloading ||
                state.phase is UpdatePhase.Verifying
            ) {
                state.copy(phase = UpdatePhase.Available(info))
            } else {
                state
            }
        }
    }

    private fun emitDownloadError(
        session: ActiveDownload,
        info: AppUpdateInfo,
        message: String,
        canRetry: Boolean,
    ) {
        if (!isCurrentSession(session)) return
        _uiState.update { state ->
            state.copy(
                phase = UpdatePhase.Error(
                    info = info,
                    message = message,
                    canRetryDownload = canRetry,
                ),
                showDialog = true,
            )
        }
    }

    companion object {
        const val DEFAULT_LATEST_RELEASE_URL =
            "https://api.github.com/repos/MarshuMax/aether-gallery/releases/latest"
        const val RELEASES_PAGE_URL =
            "https://github.com/MarshuMax/aether-gallery/releases/latest"
        const val UPDATES_DIR_NAME = "updates"

        private const val GITHUB_ACCEPT_HEADER = "application/vnd.github+json"
        private const val GITHUB_API_VERSION = "2022-11-28"
        private const val CHECKSUMS_FILE_NAME = "SHA256SUMS.txt"
        private const val DOWNLOAD_BUFFER_BYTES = 32 * 1024
        private const val MAX_CHECKSUM_FILE_BYTES = 256L * 1024L
        private const val PROGRESS_EMIT_INTERVAL_MS = 100L
        private const val MAX_CHANGELOG_LINES = 12
        private const val MAX_CHANGELOG_CHARS = 600
        internal const val DEFAULT_CHANGELOG_FALLBACK = "包含功能优化与稳定性改进，建议更新体验最新版本。"

        private val UNSIGNED_APK_REGEX = Regex("""(?i)(?:^|[-_.])unsigned\.apk$""")
        private val UNIVERSAL_APK_REGEX = Regex("""(?i)(?:^|[^a-z0-9])universal(?=$|[^a-z0-9])""")
        private val APK_EXTENSION_REGEX = Regex("""(?i)\.apk$""")

        // Ordered longest-first to prevent ABI prefix collisions (e.g. armeabi vs armeabi-v7a, x86 vs x86_64).
        private val KNOWN_ABI_PATTERNS: List<Pair<String, Regex>> = listOf(
            "arm64-v8a" to Regex("""(?i)(?:^|[^a-z0-9])arm64[-_]v8a(?=$|[^a-z0-9])"""),
            "armeabi-v7a" to Regex("""(?i)(?:^|[^a-z0-9])armeabi[-_]v7a(?=$|[^a-z0-9])"""),
            "x86_64" to Regex("""(?i)(?:^|[^a-z0-9])x86[_-]64(?=$|[^a-z0-9])"""),
            "riscv64" to Regex("""(?i)(?:^|[^a-z0-9])riscv64(?=$|[^a-z0-9])"""),
            "mips64" to Regex("""(?i)(?:^|[^a-z0-9])mips64(?=$|[^a-z0-9])"""),
            "armeabi" to Regex("""(?i)(?:^|[^a-z0-9])armeabi(?=$|[^a-z0-9])"""),
            "x86" to Regex("""(?i)(?:^|[^a-z0-9])x86(?=$|[^a-z0-9])"""),
            "mips" to Regex("""(?i)(?:^|[^a-z0-9])mips(?=$|[^a-z0-9])"""),
        )

        private val HEADING_REGEX = Regex("""^\s*#{1,6}\s+(.*)$""")
        private val CHECKSUM_HEADING_REGEX = Regex("""(?i)sha-?256|checksum""")
        private val HORIZONTAL_RULE_REGEX = Regex("""^\s*([-*_])\s*\1\s*\1[\s\-*_]*$""")
        private val FULL_CHANGELOG_REGEX = Regex("""(?i)^\s*(?:\*\*|__)?Full Changelog(?:\*\*|__)?\s*:.*$""")
        private val RAW_SHA256_LINE_REGEX = Regex("""^[0-9a-fA-F]{64}\s+.*$""")
        private val BOILERPLATE_HEADING_REGEXES = listOf(
            Regex("""(?i)^Aether\s+v?\d+.*$"""),
            Regex("""(?i)^Multi-Platform\b.*$"""),
            Regex("""(?i)^.*Multi-ABI\s+Artifacts.*$"""),
            Regex("""(?i)^What's\s+Changed$"""),
            Regex("""(?i)^New\s+Contributors$"""),
        )
        private val BULLET_PREFIX_REGEX = Regex("""^\s*[-*+]\s+""")
        private val PR_ATTRIBUTION_REGEX = Regex(
            """\s+by\s+@[\w-]+\s+in\s+https?://github\.com/[^\s)]+/pull/(\d+)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val MARKDOWN_LINK_REGEX = Regex("""\[([^\]]+)]\([^)]+\)""")
        private val BOLD_ASTERISK_REGEX = Regex("""\*\*(.+?)\*\*""")
        private val BOLD_UNDERSCORE_REGEX = Regex("""__(.+?)__""")
        private val INLINE_CODE_REGEX = Regex("""`([^`]+)`""")
        private val STRIKETHROUGH_REGEX = Regex("""~~(.+?)~~""")
        private val SHA256_SUM_LINE_REGEX = Regex("""^([0-9a-fA-F]{64})[ \t]+\*?(.+)$""")
        private val UNSAFE_FILENAME_CHARS_REGEX = Regex("""[^A-Za-z0-9._-]""")
        private val MULTI_DOT_REGEX = Regex("""\.{2,}""")

        internal fun selectBestApkAsset(
            tagName: String,
            assets: List<GitHubAssetDto>,
            supportedAbis: List<String>,
        ): ReleaseApkAsset? {
            val apkAssets = assets.filter { asset ->
                val name = asset.name.trim()
                name.endsWith(".apk", ignoreCase = true) && asset.browserDownloadUrl.isNotBlank()
            }
            if (apkAssets.isEmpty()) return null

            val signedCandidates = apkAssets.filterNot { isUnsignedApkName(it.name) }
            val pool = if (signedCandidates.isNotEmpty()) signedCandidates else apkAssets

            val normalizedTag = tagName.trim()
            val preferredPool = if (normalizedTag.isNotEmpty()) {
                pool.sortedByDescending { it.name.contains(normalizedTag, ignoreCase = true) }
            } else {
                pool
            }

            // 1. Exact device ABI priority with boundary-safe detection
            for (rawAbi in supportedAbis) {
                val abi = rawAbi.trim().lowercase(Locale.US)
                if (abi.isEmpty()) continue
                val matched = preferredPool.firstOrNull { asset -> matchesAbi(asset.name, abi) }
                if (matched != null) return matched.toReleaseApkAsset()
            }

            // 2. Universal APK fallback
            val universal = preferredPool.firstOrNull { asset -> isUniversalApkName(asset.name) }
            if (universal != null) return universal.toReleaseApkAsset()

            // 3. Non-ABI generic APK fallback
            val generic = preferredPool.firstOrNull { asset -> extractKnownAbi(asset.name) == null }
            if (generic != null) return generic.toReleaseApkAsset()

            // 4. Every remaining APK explicitly targets an incompatible known ABI -> never download
            return null
        }

        internal fun extractChangelog(rawBody: String?): String {
            if (rawBody.isNullOrBlank()) return DEFAULT_CHANGELOG_FALLBACK

            val normalized = rawBody.replace("\r\n", "\n").replace('\r', '\n')
            val cleanedLines = mutableListOf<String>()
            var inCodeFence = false
            var inChecksumSection = false

            for (rawLine in normalized.split('\n')) {
                val trimmed = rawLine.trim()

                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    inCodeFence = !inCodeFence
                    continue
                }
                if (inCodeFence) continue

                val headingMatch = HEADING_REGEX.matchEntire(rawLine)
                if (headingMatch != null) {
                    val headingText = stripInlineMarkdown(headingMatch.groupValues[1]).trim()
                    if (CHECKSUM_HEADING_REGEX.containsMatchIn(headingText)) {
                        inChecksumSection = true
                        continue
                    }
                    inChecksumSection = false
                    if (headingText.isEmpty() || BOILERPLATE_HEADING_REGEXES.any { it.matches(headingText) }) {
                        continue
                    }
                    cleanedLines += headingText
                    continue
                }

                if (HORIZONTAL_RULE_REGEX.matches(trimmed)) {
                    inChecksumSection = false
                    continue
                }

                if (inChecksumSection) continue
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("|")) continue
                if (trimmed.startsWith(">")) continue
                if (FULL_CHANGELOG_REGEX.matches(trimmed)) continue
                if (RAW_SHA256_LINE_REGEX.matches(trimmed)) continue

                var line = rawLine
                val isBullet = BULLET_PREFIX_REGEX.containsMatchIn(line)
                if (isBullet) {
                    line = BULLET_PREFIX_REGEX.replaceFirst(line, "")
                }
                line = PR_ATTRIBUTION_REGEX.replace(line, " (#$1)")
                line = stripInlineMarkdown(line).trim()
                if (line.isEmpty()) continue

                cleanedLines += if (isBullet) "• $line" else line
            }

            if (cleanedLines.isEmpty()) return DEFAULT_CHANGELOG_FALLBACK

            val joined = cleanedLines.take(MAX_CHANGELOG_LINES).joinToString("\n")
            return if (joined.length > MAX_CHANGELOG_CHARS) {
                joined.take(MAX_CHANGELOG_CHARS - 1).trimEnd() + "…"
            } else {
                joined
            }
        }

        internal fun parseSha256Sums(content: String): Map<String, String> {
            if (content.isBlank()) return emptyMap()
            val result = LinkedHashMap<String, String>()
            val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
            for (rawLine in normalized.split('\n')) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val match = SHA256_SUM_LINE_REGEX.matchEntire(line) ?: continue
                val hash = match.groupValues[1].lowercase(Locale.US)
                val rawPath = match.groupValues[2]
                    .trim()
                    .removePrefix("*")
                    .removePrefix("./")
                    .replace('\\', '/')
                val fileName = rawPath.substringAfterLast('/').trim()
                if (fileName.isNotEmpty()) {
                    result[fileName] = hash
                }
            }
            return result
        }

        internal fun sanitizeApkFileName(rawName: String): String {
            val leaf = rawName
                .replace('\\', '/')
                .substringAfterLast('/')
                .trim()
            val safe = UNSAFE_FILENAME_CHARS_REGEX.replace(leaf, "_")
                .let { MULTI_DOT_REGEX.replace(it, ".") }
                .trimStart('.')
                .trim('_')

            val withApk = when {
                safe.isEmpty() || safe.equals("apk", ignoreCase = true) -> "aether-update.apk"
                safe.endsWith(".apk", ignoreCase = true) -> {
                    val stem = safe.dropLast(4).trimEnd('.', '_')
                    if (stem.isEmpty()) "aether-update.apk" else "$stem.apk"
                }
                else -> "$safe.apk"
            }

            return if (withApk.length <= 120) {
                withApk
            } else {
                val stemMax = 116
                val truncatedStem = withApk.dropLast(4).take(stemMax).trimEnd('.', '_')
                    .ifEmpty { "aether-update" }
                "$truncatedStem.apk"
            }
        }

        private fun stripInlineMarkdown(input: String): String {
            var text = MARKDOWN_LINK_REGEX.replace(input, "$1")
            text = BOLD_ASTERISK_REGEX.replace(text, "$1")
            text = BOLD_UNDERSCORE_REGEX.replace(text, "$1")
            text = INLINE_CODE_REGEX.replace(text, "$1")
            text = STRIKETHROUGH_REGEX.replace(text, "$1")
            return text.replace(Regex("""\s{2,}"""), " ")
        }

        private fun isUnsignedApkName(fileName: String): Boolean =
            UNSIGNED_APK_REGEX.containsMatchIn(fileName.trim())

        private fun isUniversalApkName(fileName: String): Boolean {
            val stem = APK_EXTENSION_REGEX.replace(fileName.trim(), "")
            return UNIVERSAL_APK_REGEX.containsMatchIn(stem)
        }

        private fun extractKnownAbi(fileName: String): String? {
            val stem = APK_EXTENSION_REGEX.replace(fileName.trim(), "")
            for ((canonicalAbi, regex) in KNOWN_ABI_PATTERNS) {
                if (regex.containsMatchIn(stem)) {
                    return canonicalAbi
                }
            }
            return null
        }

        private fun matchesAbi(fileName: String, targetAbi: String): Boolean {
            val normalizedTarget = normalizeAbiName(targetAbi)
            val detectedKnownAbi = extractKnownAbi(fileName)
            if (detectedKnownAbi != null) {
                return detectedKnownAbi == normalizedTarget
            }
            val stem = APK_EXTENSION_REGEX.replace(fileName.trim(), "")
            val escaped = Regex.escape(normalizedTarget)
            return Regex("""(?i)(?:^|[^a-z0-9])$escaped(?=$|[^a-z0-9])""").containsMatchIn(stem)
        }

        private fun normalizeAbiName(abi: String): String = when (abi.trim().lowercase(Locale.US)) {
            "arm64_v8a" -> "arm64-v8a"
            "armeabi_v7a" -> "armeabi-v7a"
            "x86-64" -> "x86_64"
            else -> abi.trim().lowercase(Locale.US)
        }

        private fun GitHubAssetDto.toReleaseApkAsset(): ReleaseApkAsset = ReleaseApkAsset(
            name = name.trim(),
            downloadUrl = browserDownloadUrl.trim(),
            sizeBytes = size.coerceAtLeast(0L),
            isUnsigned = isUnsignedApkName(name),
        )

        private fun ByteArray.toHexLower(): String {
            val chars = CharArray(size * 2)
            val hex = "0123456789abcdef"
            for (i in indices) {
                val b = this[i].toInt() and 0xFF
                chars[i * 2] = hex[b ushr 4]
                chars[i * 2 + 1] = hex[b and 0x0F]
            }
            return String(chars)
        }
    }
}
