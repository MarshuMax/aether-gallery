package com.midrive.gallery.rust

import android.content.Context
import android.os.ParcelFileDescriptor
import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.auth.MiAuthClient
import com.midrive.core.micloud.model.CloudBatchFailure
import com.midrive.core.micloud.model.CloudBatchOpResult
import com.midrive.core.micloud.model.CloudDeleteTarget
import com.midrive.core.micloud.model.CloudDownloadSpec
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudException
import com.midrive.core.micloud.model.CloudItem
import com.midrive.core.micloud.model.CloudListPage
import com.midrive.core.micloud.model.CloudQuota
import com.midrive.core.micloud.model.CloudRecordType
import com.midrive.core.micloud.model.CloudTrashItem
import com.midrive.core.micloud.model.CloudTrashPage
import com.midrive.core.micloud.model.CloudUploadProgress
import com.midrive.core.micloud.model.CloudUploadResult
import com.midrive.core.micloud.model.MiAuthSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

/**
 * [CloudStorageProvider] powered natively by Aether's Rust v2.1.0 HTTP/TLS 1.3/KSS core (`libaether_core.so`).
 *
 * v2.1.0 Hardening:
 * - Zero-copy FD uploads via [uploadParcelFileDescriptor] (`pread64`) & streaming fallback for >64 MiB streams.
 * - Cleans up any stale `rust_upload_stage/` temp files left by prior crashes on startup.
 * - Cookie-preserving & 401-refreshable thumbnail/file downloads via native file streaming.
 * - Same-user token rotation preserves Rust rate-limiting window & E2EE state.
 * - Transparently delegates HTTP calls to OkHttp [fallbackProvider] if Android system HTTP proxy is configured.
 * - Invokes `onSessionUpdated` outside [sessionMutex] to prevent lock contention on disk I/O.
 */
class RustCloudStorageProvider(
    private val context: Context,
    override val engineMode: CloudEngineMode,
    private val authClient: MiAuthClient,
    private val fallbackProvider: CloudStorageProvider,
    private val iMiBaseUrl: String = "https://i.mi.com",
    private val listGapMs: Long = 3200L,
    private val onSessionUpdated: ((MiAuthSession) -> Unit)? = null,
) : CloudStorageProvider {

    private val isGallery: Boolean = engineMode == CloudEngineMode.XIAOMI_GALLERY
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    @Volatile
    private var activeSession: MiAuthSession? = null
    private val sessionMutex = Mutex()

    init {
        // Sweep any orphaned upload staging files left by a prior process kill.
        runCatching {
            val stageDir = File(context.cacheDir, UPLOAD_STAGE_DIR)
            if (stageDir.isDirectory) {
                stageDir.listFiles()?.forEach { file ->
                    if (file.isFile) runCatching { file.delete() }
                }
            }
            val thumbTmpDir = File(context.cacheDir, NATIVE_DL_TMP_DIR)
            if (thumbTmpDir.isDirectory) {
                thumbTmpDir.listFiles()?.forEach { file ->
                    if (file.isFile) runCatching { file.delete() }
                }
            }
        }
    }

    @Serializable
    private data class RustSessionPayload(
        val userId: String,
        val serviceToken: String,
        val iMiBaseUrl: String,
        val listGapMs: Long,
    ) {
        override fun toString(): String = "RustSessionPayload(<redacted>)"
    }

    @Serializable
    private data class RustRefreshedCookies(
        val serviceToken: String? = null,
        val slh: String? = null,
        val ph: String? = null,
    ) {
        override fun toString(): String = "RustRefreshedCookies(<redacted>)"
    }

    @Serializable
    private data class RustEnvelope<T>(
        val ok: Boolean = false,
        val data: T? = null,
        val refreshedCookies: RustRefreshedCookies? = null,
        val kind: String? = null,
        val code: Int? = null,
        val message: String? = null,
    )

    @Serializable
    private data class RustQuotaDto(
        val totalBytes: Long = 0L,
        val usedBytes: Long = 0L,
        val driveUsedBytes: Long = 0L,
        val galleryUsedBytes: Long = 0L,
        val e2eeEnabled: Boolean = false,
    )

    @Serializable
    private data class RustCloudItemDto(
        val id: String = "",
        val parentId: String = "0",
        val name: String = "",
        val wireType: String = "other",
        val sizeBytes: Long = 0L,
        val sha1: String? = null,
        val extension: String? = null,
        val createTimeMs: Long = 0L,
        val modifyTimeMs: Long = 0L,
        val localCreateTimeMs: Long? = null,
        val localModifyTimeMs: Long? = null,
        val revision: String? = null,
        val thumbnailUrl: String? = null,
        val mimeType: String? = null,
    ) {
        fun toModel(): CloudItem = CloudItem(
            id = id,
            parentId = parentId,
            name = name,
            type = CloudRecordType.fromWire(wireType),
            sizeBytes = sizeBytes,
            sha1 = sha1,
            extension = extension,
            createTimeMs = createTimeMs,
            modifyTimeMs = modifyTimeMs,
            localCreateTimeMs = localCreateTimeMs,
            localModifyTimeMs = localModifyTimeMs,
            revision = revision,
            thumbnailUrl = thumbnailUrl,
            mimeType = mimeType,
        )
    }

    @Serializable
    private data class RustListPageDto(
        val items: List<RustCloudItemDto> = emptyList(),
        val hasMore: Boolean = false,
        val totalCount: Long = 0L,
    )

    @Serializable
    private data class RustDownloadSpecDto(
        val url: String = "",
        val postFormMeta: String? = null,
        val expireAtMs: Long? = null,
    ) {
        override fun toString(): String = "RustDownloadSpecDto(<redacted>)"

        fun toModel(): CloudDownloadSpec = CloudDownloadSpec(
            url = url,
            postFormMeta = postFormMeta,
            expireAtMs = expireAtMs,
        )
    }

    @Serializable
    private data class RustFileDetailDto(
        val item: RustCloudItemDto,
        val spec: RustDownloadSpecDto,
    )

    @Serializable
    private data class RustDownloadFileDto(
        val bytesWritten: Long = 0L,
        val sha1: String = "",
    )

    @Serializable
    private data class RustUploadResultDto(
        val fileId: String = "",
        val rapidUploaded: Boolean = false,
        val sha1: String = "",
        val sizeBytes: Long = 0L,
    )

    @Serializable
    private data class RustDeleteTargetDto(
        val id: String,
        val wireType: String,
    )

    @Serializable
    private data class RustBatchFailureDto(
        val recordId: String = "",
        val errCode: Int = -1,
        val message: String? = null,
    )

    @Serializable
    private data class RustBatchOpResultDto(
        val succeededIds: List<String> = emptyList(),
        val failures: List<RustBatchFailureDto> = emptyList(),
    )

    @Serializable
    private data class RustTrashItemDto(
        val id: String = "",
        val name: String = "",
        val sizeBytes: Long = 0L,
        val wireType: String = "other",
        val extension: String? = null,
        val modifyTimeMs: Long = 0L,
    )

    @Serializable
    private data class RustTrashPageDto(
        val items: List<RustTrashItemDto> = emptyList(),
        val hasMore: Boolean = false,
        val nextCursor: String? = null,
    )

    private val sessionEpoch = java.util.concurrent.atomic.AtomicLong(1L)

    private fun shouldUseRustHttp(): Boolean {
        if (!AetherNative.isAvailable) return false
        // If user configured an Android Wi-Fi HTTP/SOCKS/PAC proxy, delegate HTTP to OkHttp (which honors system proxy).
        val httpProxy = System.getProperty("http.proxyHost")?.trim()
        val httpsProxy = System.getProperty("https.proxyHost")?.trim()
        val socksProxy = System.getProperty("socksProxyHost")?.trim()
        if (!httpProxy.isNullOrEmpty() || !httpsProxy.isNullOrEmpty() || !socksProxy.isNullOrEmpty()) {
            return false
        }
        val hasPacOrSystemProxy = runCatching {
            val proxies = java.net.ProxySelector.getDefault()?.select(java.net.URI.create(iMiBaseUrl))
            proxies?.any { it.type() != java.net.Proxy.Type.DIRECT } == true
        }.getOrDefault(false)
        if (hasPacOrSystemProxy) {
            return false
        }
        return true
    }

    override fun currentSession(): MiAuthSession? = activeSession ?: fallbackProvider.currentSession()

    override fun updateSession(session: MiAuthSession?) {
        val prev = activeSession
        if (session == null || prev == null || session.userId != prev.userId) {
            sessionEpoch.incrementAndGet()
        }
        activeSession = session
        fallbackProvider.updateSession(session)
        if (!isGallery) return
        when {
            session == null || prev == null || session.userId != prev.userId -> {
                AetherNative.resetGallerySessionState()
            }
            session.serviceToken != prev.serviceToken -> {
                // External session update (e.g. fallback STS re-login) must re-run /prepare while keeping rate limit.
                AetherNative.invalidateGalleryPrepareKeepRateLimit()
            }
        }
    }

    override suspend fun ensureValidSession(): MiAuthSession {
        var sessionToNotify: MiAuthSession? = null
        val result = sessionMutex.withLock {
            val epochBefore = sessionEpoch.get()
            val current = activeSession ?: throw CloudException.Unauthorized()
            val ageMs = System.currentTimeMillis() - current.serviceTokenIssuedAtMs
            if (ageMs < KEEP_ALIVE_INTERVAL_MS) {
                return@withLock current
            }
            val (updated, isFullSts) = try {
                authClient.keepAliveServiceToken(current) to false
            } catch (unauth: CloudException.Unauthorized) {
                if (!current.hasLongLivedToken) throw unauth
                authClient.refreshSessionWithPassToken(current) to true
            }
            if (sessionEpoch.get() != epochBefore || activeSession == null || activeSession?.userId != current.userId) {
                throw CloudException.Unauthorized()
            }
            activeSession = updated
            fallbackProvider.updateSession(updated)
            if (isGallery) {
                if (isFullSts) {
                    AetherNative.invalidateGalleryPrepareKeepRateLimit()
                } else {
                    AetherNative.updateGallerySessionToken(updated.userId, updated.serviceToken)
                }
            }
            sessionToNotify = updated
            updated
        }
        sessionToNotify?.let { onSessionUpdated?.invoke(it) }
        return result
    }

    private fun isRustTransportFallbackError(e: CloudException, allowConnectionAbort: Boolean): Boolean {
        if (e !is CloudException.NetworkError) return false
        val msg = e.message.orEmpty()
        val isDns = msg.contains("DNS 解析失败") ||
            msg.contains("Dns Failed", ignoreCase = true) ||
            msg.contains("failed to lookup address", ignoreCase = true) ||
            msg.contains("No address associated with hostname", ignoreCase = true) ||
            msg.contains("Temporary failure in name resolution", ignoreCase = true)
        if (isDns) return true
        if (!allowConnectionAbort) return false
        return msg.contains("os error 103", ignoreCase = true) ||
            msg.contains("os error 104", ignoreCase = true) ||
            msg.contains("connection abort", ignoreCase = true) ||
            msg.contains("connection reset", ignoreCase = true) ||
            msg.contains("Connection Failed", ignoreCase = true) ||
            msg.contains("broken pipe", ignoreCase = true)
    }

    private suspend fun <T> withDnsFallback(
        allowConnectionAbort: Boolean = true,
        rustBlock: suspend () -> T,
        okHttpFallback: suspend () -> T,
    ): T {
        return try {
            rustBlock()
        } catch (e: CloudException) {
            if (!isRustTransportFallbackError(e, allowConnectionAbort)) throw e
            // Rust bionic DNS or standby socket teardown occasionally flakes on HyperOS handoff;
            // retry once via OkHttp which uses Android's ConnectivityManager DNS + retry stack.
            activeSession?.let { fallbackProvider.updateSession(it) }
            okHttpFallback()
        }
    }

    private fun openSeekableStreamFromPfd(pfd: ParcelFileDescriptor): InputStream {
        val dup = pfd.dup()
        val fis = ParcelFileDescriptor.AutoCloseInputStream(dup)
        runCatching { fis.channel.position(0L) }
        return fis
    }

    override suspend fun getQuota(): CloudQuota {
        if (!shouldUseRustHttp()) return fallbackProvider.getQuota()
        return withDnsFallback(
            rustBlock = {
                val dto = executeRust(
                    serializer = RustQuotaDto.serializer(),
                    allowKeepAliveCheck = false,
                ) { sessionJson ->
                    AetherNative.nativeGetQuota(sessionJson)
                }
                CloudQuota(
                    totalBytes = dto.totalBytes,
                    usedBytes = dto.usedBytes,
                    driveUsedBytes = dto.driveUsedBytes,
                    galleryUsedBytes = dto.galleryUsedBytes,
                    e2eeEnabled = dto.e2eeEnabled,
                )
            },
            okHttpFallback = { fallbackProvider.getQuota() },
        )
    }

    override suspend fun listChildren(
        parentId: String,
        pageNo: Int,
        limit: Int,
        foldersOnly: Boolean,
    ): CloudListPage {
        if (!shouldUseRustHttp()) {
            return fallbackProvider.listChildren(parentId, pageNo, limit, foldersOnly)
        }
        return withDnsFallback(
            rustBlock = {
                val dto = executeRust(serializer = RustListPageDto.serializer()) { sessionJson ->
                    AetherNative.nativeListChildren(
                        sessionJson = sessionJson,
                        isGalleryMode = isGallery,
                        parentId = parentId,
                        pageNo = pageNo,
                        limit = limit,
                        foldersOnly = foldersOnly,
                    )
                }
                CloudListPage(
                    items = dto.items.map { it.toModel() },
                    hasMore = dto.hasMore,
                    totalCount = dto.totalCount,
                )
            },
            okHttpFallback = { fallbackProvider.listChildren(parentId, pageNo, limit, foldersOnly) },
        )
    }

    override suspend fun createOrGetFolder(parentId: String, name: String): String {
        if (!shouldUseRustHttp()) return fallbackProvider.createOrGetFolder(parentId, name)
        return withDnsFallback(
            rustBlock = {
                executeRust(serializer = String.serializer()) { sessionJson ->
                    AetherNative.nativeCreateOrGetFolder(sessionJson, isGallery, parentId, name)
                }
            },
            okHttpFallback = { fallbackProvider.createOrGetFolder(parentId, name) },
        )
    }

    override suspend fun ensureFolderPath(pathSegments: List<String>): String {
        if (!shouldUseRustHttp()) return fallbackProvider.ensureFolderPath(pathSegments)
        if (isGallery) {
            val leaf = pathSegments.lastOrNull { it.isNotBlank() } ?: return "1"
            return createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, leaf)
        }
        var currentParentId = CloudStorageProvider.ROOT_FOLDER_ID
        for (segment in pathSegments) {
            if (segment.isBlank()) continue
            currentParentId = createOrGetFolder(currentParentId, segment)
        }
        return currentParentId
    }

    override suspend fun getFileDetail(fileId: String): Pair<CloudItem, CloudDownloadSpec>? {
        if (!shouldUseRustHttp()) return fallbackProvider.getFileDetail(fileId)
        return withDnsFallback(
            rustBlock = {
                val dto = executeRust(serializer = RustFileDetailDto.serializer().nullable) { sessionJson ->
                    AetherNative.nativeGetFileDetail(sessionJson, isGallery, fileId)
                } ?: return@withDnsFallback null
                dto.item.toModel() to dto.spec.toModel()
            },
            okHttpFallback = { fallbackProvider.getFileDetail(fileId) },
        )
    }

    override suspend fun resolveDownloadSpec(
        fileId: String,
        preferPostFallback: Boolean,
    ): CloudDownloadSpec {
        if (!shouldUseRustHttp()) {
            return fallbackProvider.resolveDownloadSpec(fileId, preferPostFallback)
        }
        return withDnsFallback(
            rustBlock = {
                val dto = executeRust(serializer = RustDownloadSpecDto.serializer()) { sessionJson ->
                    AetherNative.nativeResolveDownloadSpec(sessionJson, isGallery, fileId, preferPostFallback)
                }
                dto.toModel()
            },
            okHttpFallback = { fallbackProvider.resolveDownloadSpec(fileId, preferPostFallback) },
        )
    }

    override suspend fun downloadFile(
        fileId: String,
        destFile: File,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?,
    ) {
        downloadFileWithSha1(fileId, destFile, onProgress)
    }

    /**
     * Downloads [fileId] into [destFile] and returns the streaming SHA-1 computed during download
     * (or `null` if fallback was used), avoiding a second full disk read after download!
     */
    suspend fun downloadFileWithSha1(
        fileId: String,
        destFile: File,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): String? {
        if (!shouldUseRustHttp()) {
            fallbackProvider.downloadFile(fileId, destFile, onProgress)
            return null
        }
        return withDnsFallback(
            rustBlock = {
                val dto = executeRust(serializer = RustDownloadFileDto.serializer()) { sessionJson ->
                    AetherNative.nativeDownloadFile(sessionJson, isGallery, fileId, destFile.absolutePath)
                }
                onProgress?.invoke(dto.bytesWritten, dto.bytesWritten)
                dto.sha1.takeIf { it.length == 40 }
            },
            okHttpFallback = {
                fallbackProvider.downloadFile(fileId, destFile, onProgress)
                null
            },
        )
    }

    override suspend fun downloadBytes(fileId: String): ByteArray {
        if (!shouldUseRustHttp()) return fallbackProvider.downloadBytes(fileId)
        return withDnsFallback(
            rustBlock = {
                val tmpDir = File(context.cacheDir, NATIVE_DL_TMP_DIR).apply { mkdirs() }
                val tmpFile = File(tmpDir, "dl_${UUID.randomUUID()}.bin")
                try {
                    executeRust(serializer = RustDownloadFileDto.serializer()) { sessionJson ->
                        AetherNative.nativeDownloadFile(sessionJson, isGallery, fileId, tmpFile.absolutePath)
                    }
                    val actualLen = tmpFile.length()
                    if (actualLen > 64L * 1024L * 1024L) {
                        throw CloudException.StorageError("云端文件超过内存加载安全上限 (64 MiB)，请使用下载原图功能")
                    }
                    withContext(Dispatchers.IO) { tmpFile.readBytes() }
                } finally {
                    runCatching { tmpFile.delete() }
                }
            },
            okHttpFallback = { fallbackProvider.downloadBytes(fileId) },
        )
    }

    override suspend fun downloadThumbnailUrl(url: String): ByteArray {
        if (!shouldUseRustHttp()) return fallbackProvider.downloadThumbnailUrl(url)
        val trimmed = url.trim()
        return withDnsFallback(
            rustBlock = {
                val tmpDir = File(context.cacheDir, NATIVE_DL_TMP_DIR).apply { mkdirs() }
                val tmpFile = File(tmpDir, "thumb_${UUID.randomUUID()}.bin")
                try {
                    // Use standard executeRust when logged in so rolling Set-Cookie renewals & 401 refresh work!
                    if (activeSession != null) {
                        executeRust(
                            serializer = RustDownloadFileDto.serializer(),
                            allowKeepAliveCheck = true,
                        ) { sessionJson ->
                            AetherNative.nativeDownloadThumbnailToFile(sessionJson, trimmed, tmpFile.absolutePath)
                        }
                        withContext(Dispatchers.IO) { tmpFile.readBytes() }
                    } else {
                        // Signed external CDN or data URI without an active session.
                        val emptySession = MiAuthSession(
                            userId = "",
                            serviceToken = "",
                            deviceId = "",
                            deviceFingerprint = "",
                        )
                        val raw = withContext(Dispatchers.IO) {
                            AetherNative.nativeDownloadThumbnailToFile(
                                encodeSession(emptySession),
                                trimmed,
                                tmpFile.absolutePath,
                            )
                        } ?: throw CloudException.ApiError(-1, "原生引擎下载缩略图返回为空")
                        val env = json.decodeFromString(
                            RustEnvelope.serializer(RustDownloadFileDto.serializer()),
                            raw,
                        )
                        if (!env.ok) {
                            throw toCloudException(env.kind, env.code, env.message)
                        }
                        withContext(Dispatchers.IO) { tmpFile.readBytes() }
                    }
                } finally {
                    runCatching { tmpFile.delete() }
                }
            },
            okHttpFallback = { fallbackProvider.downloadThumbnailUrl(trimmed) },
        )
    }

    /**
     * Zero-copy native Rust upload directly from a [ParcelFileDescriptor] using `pread64`
     * (0 bytes staged to `cacheDir`, safe for multi-GB videos).
     */
    suspend fun uploadParcelFileDescriptor(
        parentId: String,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        localCreateTimeMs: Long,
        localModifyTimeMs: Long,
        pfd: ParcelFileDescriptor,
        precomputedSha1: String? = null,
        onProgress: ((CloudUploadProgress) -> Unit)? = null,
    ): CloudUploadResult {
        val statSize = pfd.statSize
        if (statSize >= 0L && statSize != sizeBytes) {
            throw CloudException.StorageError(
                "待上传文件大小已变动（预期 $sizeBytes 字节，实际 $statSize 字节），已中止上传",
            )
        }
        val expectedSha1Norm = precomputedSha1?.trim()?.lowercase().orEmpty()
        val okHttpUpload: suspend () -> CloudUploadResult = {
            fallbackProvider.uploadFile(
                parentId = parentId,
                fileName = fileName,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                localCreateTimeMs = localCreateTimeMs,
                localModifyTimeMs = localModifyTimeMs,
                openStream = { openSeekableStreamFromPfd(pfd) },
                precomputedSha1 = precomputedSha1,
                onProgress = onProgress,
            )
        }
        if (!shouldUseRustHttp()) {
            return okHttpUpload()
        }
        return withDnsFallback(
            allowConnectionAbort = false,
            rustBlock = {
                onProgress?.invoke(CloudUploadProgress(0L, sizeBytes, 0, 1))
                val dto = executeRust(serializer = RustUploadResultDto.serializer()) { sessionJson ->
                    AetherNative.nativeUploadFd(
                        sessionJson = sessionJson,
                        isGalleryMode = isGallery,
                        parentId = parentId,
                        fileName = fileName,
                        mimeType = mimeType,
                        localCreateTimeMs = localCreateTimeMs,
                        localModifyTimeMs = localModifyTimeMs,
                        rawFd = pfd.fd,
                        expectedSizeBytes = sizeBytes,
                        expectedSha1 = expectedSha1Norm,
                    )
                }
                if (dto.sizeBytes != sizeBytes) {
                    throw CloudException.StorageError(
                        "上传字节数不一致（预期 $sizeBytes 字节，实际 ${dto.sizeBytes} 字节），已拒绝确认",
                    )
                }
                if (expectedSha1Norm.isNotEmpty() && !dto.sha1.equals(expectedSha1Norm, ignoreCase = true)) {
                    throw CloudException.StorageError(
                        "上传文件指纹不一致（预期 $expectedSha1Norm，实际 ${dto.sha1}），已拒绝确认",
                    )
                }
                onProgress?.invoke(CloudUploadProgress(dto.sizeBytes, dto.sizeBytes, 1, 1))
                CloudUploadResult(
                    fileId = dto.fileId,
                    rapidUploaded = dto.rapidUploaded,
                    sha1 = dto.sha1,
                    sizeBytes = dto.sizeBytes,
                )
            },
            okHttpFallback = okHttpUpload,
        )
    }

    override suspend fun uploadFile(
        parentId: String,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        localCreateTimeMs: Long,
        localModifyTimeMs: Long,
        openStream: () -> InputStream,
        precomputedSha1: String?,
        onProgress: ((CloudUploadProgress) -> Unit)?,
    ): CloudUploadResult {
        val okHttpUpload: suspend () -> CloudUploadResult = {
            fallbackProvider.uploadFile(
                parentId,
                fileName,
                mimeType,
                sizeBytes,
                localCreateTimeMs,
                localModifyTimeMs,
                openStream,
                precomputedSha1,
                onProgress,
            )
        }
        // For large files (>8 MiB) via generic InputStream, use streaming fallbackProvider (0 staging disk,
        // live per-block progress, cancellable, and independent commit 401 refresh) to avoid ENOSPC!
        if (!shouldUseRustHttp() || sizeBytes > MAX_RUST_STAGE_UPLOAD_BYTES) {
            return okHttpUpload()
        }
        val stageDir = File(context.cacheDir, UPLOAD_STAGE_DIR).apply { mkdirs() }
        val stagedFile = File(stageDir, "${UUID.randomUUID()}.upload")
        try {
            val copiedBytes = withContext(Dispatchers.IO) {
                var total = 0L
                val maxRead = sizeBytes + 1L
                val buf = ByteArray(256 * 1024)
                openStream().use { input ->
                    FileOutputStream(stagedFile).use { out ->
                        while (total < maxRead) {
                            val toRead = minOf(buf.size.toLong(), maxRead - total).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n)
                            total += n
                        }
                        out.flush()
                    }
                }
                total
            }
            if (copiedBytes != sizeBytes || stagedFile.length() != sizeBytes) {
                throw CloudException.StorageError(
                    "待上传文件暂存长度不一致（预期 $sizeBytes 字节，实际 $copiedBytes 字节）",
                )
            }
            val expectedSha1Norm = precomputedSha1?.trim()?.lowercase().orEmpty()
            return withDnsFallback(
                allowConnectionAbort = false,
                rustBlock = {
                    onProgress?.invoke(CloudUploadProgress(0L, sizeBytes, 0, 1))
                    val dto = executeRust(serializer = RustUploadResultDto.serializer()) { sessionJson ->
                        AetherNative.nativeUploadFile(
                            sessionJson = sessionJson,
                            isGalleryMode = isGallery,
                            parentId = parentId,
                            fileName = fileName,
                            mimeType = mimeType,
                            localCreateTimeMs = localCreateTimeMs,
                            localModifyTimeMs = localModifyTimeMs,
                            sourcePath = stagedFile.absolutePath,
                            expectedSizeBytes = sizeBytes,
                            expectedSha1 = expectedSha1Norm,
                        )
                    }
                    if (dto.sizeBytes != sizeBytes) {
                        throw CloudException.StorageError(
                            "上传字节数不一致（预期 $sizeBytes 字节，实际 ${dto.sizeBytes} 字节），已拒绝确认",
                        )
                    }
                    if (expectedSha1Norm.isNotEmpty() && !dto.sha1.equals(expectedSha1Norm, ignoreCase = true)) {
                        throw CloudException.StorageError(
                            "上传文件指纹不一致（预期 $expectedSha1Norm，实际 ${dto.sha1}），已拒绝确认",
                        )
                    }
                    onProgress?.invoke(CloudUploadProgress(dto.sizeBytes, dto.sizeBytes, 1, 1))
                    CloudUploadResult(
                        fileId = dto.fileId,
                        rapidUploaded = dto.rapidUploaded,
                        sha1 = dto.sha1,
                        sizeBytes = dto.sizeBytes,
                    )
                },
                okHttpFallback = okHttpUpload,
            )
        } finally {
            runCatching { stagedFile.delete() }
        }
    }

    override suspend fun uploadBytes(
        parentId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): CloudUploadResult {
        if (!shouldUseRustHttp() || isGallery) {
            return fallbackProvider.uploadBytes(parentId, fileName, mimeType, bytes)
        }
        return withDnsFallback(
            allowConnectionAbort = false,
            rustBlock = {
                val dto = executeRust(serializer = RustUploadResultDto.serializer()) { sessionJson ->
                    AetherNative.nativeDriveUploadBytes(sessionJson, parentId, fileName, mimeType, bytes)
                }
                CloudUploadResult(
                    fileId = dto.fileId,
                    rapidUploaded = dto.rapidUploaded,
                    sha1 = dto.sha1,
                    sizeBytes = dto.sizeBytes,
                )
            },
            okHttpFallback = { fallbackProvider.uploadBytes(parentId, fileName, mimeType, bytes) },
        )
    }

    override suspend fun rename(recordId: String, newName: String) {
        if (!shouldUseRustHttp() || isGallery) {
            fallbackProvider.rename(recordId, newName)
            return
        }
        withDnsFallback(
            allowConnectionAbort = false,
            rustBlock = {
                executeRust(serializer = Boolean.serializer()) { sessionJson ->
                    AetherNative.nativeDriveRename(sessionJson, recordId, newName)
                }
            },
            okHttpFallback = { fallbackProvider.rename(recordId, newName) },
        )
    }

    override suspend fun moveToTrash(targets: List<CloudDeleteTarget>): CloudBatchOpResult {
        if (targets.isEmpty()) return CloudBatchOpResult(emptyList(), emptyList())
        if (!shouldUseRustHttp()) return fallbackProvider.moveToTrash(targets)
        return withDnsFallback(
            allowConnectionAbort = false,
            rustBlock = {
                val targetsJson = json.encodeToString(
                    ListSerializer(RustDeleteTargetDto.serializer()),
                    targets.map { RustDeleteTargetDto(id = it.id, wireType = it.type.wireValue) },
                )
                val dto = executeRust(serializer = RustBatchOpResultDto.serializer()) { sessionJson ->
                    AetherNative.nativeMoveToTrash(sessionJson, isGallery, targetsJson)
                }
                CloudBatchOpResult(
                    succeededIds = dto.succeededIds,
                    failures = dto.failures.map { f ->
                        CloudBatchFailure(
                            recordId = f.recordId,
                            errCode = f.errCode,
                            message = f.message,
                        )
                    },
                )
            },
            okHttpFallback = { fallbackProvider.moveToTrash(targets) },
        )
    }

    override suspend fun listTrash(cursor: String?): CloudTrashPage {
        if (isGallery) return CloudTrashPage(emptyList(), hasMore = false, nextCursor = null)
        if (!shouldUseRustHttp()) return fallbackProvider.listTrash(cursor)
        return withDnsFallback(
            rustBlock = {
                val dto = executeRust(serializer = RustTrashPageDto.serializer()) { sessionJson ->
                    AetherNative.nativeDriveListTrash(sessionJson, cursor.orEmpty())
                }
                CloudTrashPage(
                    items = dto.items.map {
                        CloudTrashItem(
                            id = it.id,
                            name = it.name,
                            sizeBytes = it.sizeBytes,
                            type = CloudRecordType.fromWire(it.wireType),
                            extension = it.extension,
                            modifyTimeMs = it.modifyTimeMs,
                        )
                    },
                    hasMore = dto.hasMore,
                    nextCursor = dto.nextCursor,
                )
            },
            okHttpFallback = { fallbackProvider.listTrash(cursor) },
        )
    }

    override suspend fun restoreFromTrash(trashItemId: String) {
        if (isGallery || !shouldUseRustHttp()) {
            fallbackProvider.restoreFromTrash(trashItemId)
            return
        }
        withDnsFallback(
            allowConnectionAbort = false,
            rustBlock = {
                executeRust(serializer = Boolean.serializer()) { sessionJson ->
                    AetherNative.nativeDriveTrashAction(sessionJson, trashItemId, isPurge = false)
                }
            },
            okHttpFallback = { fallbackProvider.restoreFromTrash(trashItemId) },
        )
    }

    override suspend fun purgeFromTrash(trashItemId: String) {
        if (isGallery || !shouldUseRustHttp()) {
            fallbackProvider.purgeFromTrash(trashItemId)
            return
        }
        withDnsFallback(
            allowConnectionAbort = false,
            rustBlock = {
                executeRust(serializer = Boolean.serializer()) { sessionJson ->
                    AetherNative.nativeDriveTrashAction(sessionJson, trashItemId, isPurge = true)
                }
            },
            okHttpFallback = { fallbackProvider.purgeFromTrash(trashItemId) },
        )
    }

    // --- Single-flight session coordination & envelope decoding ---

    private suspend fun <T> executeRust(
        serializer: kotlinx.serialization.KSerializer<T>,
        allowKeepAliveCheck: Boolean = true,
        call: (sessionJson: String) -> String?,
    ): T {
        val firstSession = acquireSessionForRequest(allowKeepAliveCheck)
        val firstRaw = withContext(Dispatchers.IO) { call(encodeSession(firstSession)) }
            ?: throw CloudException.ApiError(-1, "Rust 原生引擎返回空响应")
        val firstEnv = json.decodeFromString(RustEnvelope.serializer(serializer), firstRaw)

        if (firstEnv.ok) {
            applyRefreshedCookies(firstSession.userId, firstSession.serviceToken, firstEnv.refreshedCookies)
            @Suppress("UNCHECKED_CAST")
            return firstEnv.data as T
        }
        // Apply any Set-Cookie renewals even when a later step returned an error.
        applyRefreshedCookies(firstSession.userId, firstSession.serviceToken, firstEnv.refreshedCookies)

        if (firstEnv.kind == "UNAUTHORIZED") {
            val recovered = recoverAfterUnauthorized(firstSession.userId, firstSession.serviceToken)
            val retryRaw = withContext(Dispatchers.IO) { call(encodeSession(recovered)) }
                ?: throw CloudException.ApiError(-1, "Rust 原生引擎重试返回空响应")
            val retryEnv = json.decodeFromString(RustEnvelope.serializer(serializer), retryRaw)
            applyRefreshedCookies(recovered.userId, recovered.serviceToken, retryEnv.refreshedCookies)
            if (retryEnv.ok) {
                @Suppress("UNCHECKED_CAST")
                return retryEnv.data as T
            }
            throw toCloudException(retryEnv.kind, retryEnv.code, retryEnv.message)
        }

        throw toCloudException(firstEnv.kind, firstEnv.code, firstEnv.message)
    }

    private fun encodeSession(session: MiAuthSession): String = json.encodeToString(
        RustSessionPayload.serializer(),
        RustSessionPayload(
            userId = session.userId,
            serviceToken = session.serviceToken,
            iMiBaseUrl = iMiBaseUrl,
            listGapMs = listGapMs,
        ),
    )

    private suspend fun acquireSessionForRequest(allowKeepAliveCheck: Boolean): MiAuthSession {
        val current = activeSession ?: throw CloudException.Unauthorized()
        if (!allowKeepAliveCheck) return current
        val ageMs = System.currentTimeMillis() - current.serviceTokenIssuedAtMs
        return if (ageMs >= KEEP_ALIVE_INTERVAL_MS) ensureValidSession() else current
    }

    private suspend fun recoverAfterUnauthorized(
        failedUserId: String,
        failedToken: String,
    ): MiAuthSession {
        var sessionToNotify: MiAuthSession? = null
        val recovered = sessionMutex.withLock {
            val epochBefore = sessionEpoch.get()
            val current = activeSession ?: throw CloudException.Unauthorized()
            if (current.userId != failedUserId) throw CloudException.Unauthorized()
            if (current.serviceToken != failedToken) return@withLock current
            if (!current.hasLongLivedToken) throw CloudException.Unauthorized()
            val refreshed = authClient.refreshSessionWithPassToken(current)
            if (sessionEpoch.get() != epochBefore || activeSession == null || activeSession?.userId != failedUserId) {
                throw CloudException.Unauthorized()
            }
            activeSession = refreshed
            fallbackProvider.updateSession(refreshed)
            if (isGallery) {
                // Full STS re-login requires /prepare to re-run while preserving the rate-limit window.
                AetherNative.invalidateGalleryPrepareKeepRateLimit()
            }
            sessionToNotify = refreshed
            refreshed
        }
        sessionToNotify?.let { onSessionUpdated?.invoke(it) }
        return recovered
    }

    private suspend fun applyRefreshedCookies(
        usedUserId: String,
        usedServiceToken: String,
        cookies: RustRefreshedCookies?,
    ) {
        if (cookies == null) return
        if (cookies.serviceToken == null && cookies.slh == null && cookies.ph == null) return
        var sessionToNotify: MiAuthSession? = null
        sessionMutex.withLock {
            val current = activeSession ?: return@withLock
            if (current.userId != usedUserId || current.serviceToken != usedServiceToken) {
                return@withLock
            }
            val updated = current.copy(
                serviceToken = cookies.serviceToken ?: current.serviceToken,
                slh = cookies.slh ?: current.slh,
                ph = cookies.ph ?: current.ph,
                serviceTokenIssuedAtMs = if (cookies.serviceToken != null) {
                    System.currentTimeMillis()
                } else {
                    current.serviceTokenIssuedAtMs
                },
            )
            if (updated != current) {
                activeSession = updated
                fallbackProvider.updateSession(updated)
                if (isGallery && cookies.serviceToken != null) {
                    AetherNative.updateGallerySessionToken(updated.userId, updated.serviceToken)
                }
                sessionToNotify = updated
            }
        }
        sessionToNotify?.let { onSessionUpdated?.invoke(it) }
    }

    private fun toCloudException(kind: String?, code: Int?, message: String?): CloudException {
        val msg = message?.takeIf { it.isNotBlank() } ?: "小米云原生请求失败"
        val errCode = code ?: -1
        return when (kind) {
            "UNAUTHORIZED" -> CloudException.Unauthorized(msg)
            "E2EE_UNSUPPORTED" -> CloudException.E2eeUnsupported(msg)
            "NOT_FOUND" -> CloudException.NotFound(msg)
            "INVALID_NAME" -> CloudException.InvalidName(msg)
            "INVALID_PARAMS" -> CloudException.InvalidParams(msg, errCode)
            "NAME_CONFLICT" -> CloudException.NameConflict(msg)
            "FILE_TOO_LARGE" -> CloudException.FileTooLarge(msg)
            "STORAGE_ERROR" -> CloudException.StorageError(msg, errCode)
            "NETWORK_ERROR" -> CloudException.NetworkError(msg)
            else -> CloudException.ApiError(errCode, msg)
        }
    }

    companion object {
        private const val KEEP_ALIVE_INTERVAL_MS = 5L * 60L * 1000L
        private const val MAX_RUST_STAGE_UPLOAD_BYTES = 8L * 1024L * 1024L
        private const val UPLOAD_STAGE_DIR = "rust_upload_stage"
        private const val NATIVE_DL_TMP_DIR = "rust_dl_tmp"
    }
}
