package com.midrive.core.micloud.gallery

import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.auth.MiAuthClient
import com.midrive.core.micloud.drive.MiKssDownloader
import com.midrive.core.micloud.drive.MiKssUploader
import com.midrive.core.micloud.internal.MiJson
import com.midrive.core.micloud.internal.arrayOrNull
import com.midrive.core.micloud.internal.booleanOrNull
import com.midrive.core.micloud.internal.executeCancellable
import com.midrive.core.micloud.internal.executeWithRetry
import com.midrive.core.micloud.internal.executeWithSafeRedirects
import com.midrive.core.micloud.internal.extractUsedDetailBytes
import com.midrive.core.micloud.internal.idOrNull
import com.midrive.core.micloud.internal.intOrNull
import com.midrive.core.micloud.internal.isE2eeStatusEnabled
import com.midrive.core.micloud.internal.longOrNull
import com.midrive.core.micloud.internal.mapMiCloudError
import com.midrive.core.micloud.internal.objectOrNull
import com.midrive.core.micloud.internal.parseSafeHttpUrl
import com.midrive.core.micloud.internal.parseValidSetCookies
import com.midrive.core.micloud.internal.shouldAttachMiCookies
import com.midrive.core.micloud.internal.stringOrNull
import com.midrive.core.micloud.internal.validateCloudId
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
import com.midrive.core.micloud.model.CloudTrashPage
import com.midrive.core.micloud.model.CloudUploadProgress
import com.midrive.core.micloud.model.CloudUploadResult
import com.midrive.core.micloud.model.MiAuthSession
import com.midrive.core.micloud.util.MiDriveNameRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Base64

/**
 * [CloudStorageProvider] implementation targeting Xiaomi Cloud Gallery (`https://i.mi.com/gallery/`).
 *
 * Key behaviors:
 * - Prepares gallery lite index once per `(userId, serviceToken)` session and performs a best-effort
 *   E2EE keybag check via `/mic/keybag/v1/getEncInfo`.
 * - Enforces a configurable minimum spacing ([listGapMs]) between consecutive album/gallery list calls
 *   and retries HTTP 503 or API 503/50002 rate-limit responses with backoff.
 * - Supports SHA-1 rapid dedup and full 3-step KSS 4 MiB plaintext upload (`/gallery/user/full` ->
 *   KSS `upload_block_chunk` -> `/gallery/user/full/<fid>/storage`).
 * - Resolves JSONP `/gallery/storage` download specs and delegates streaming to [MiKssDownloader].
 * - Never logs `serviceToken` or `passToken` and avoids leaking `i.mi.com` cookies to external CDN hosts.
 */
class MiCloudGalleryClient(
    private val authClient: MiAuthClient,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val iMiBaseUrl: String = "https://i.mi.com",
    private val listGapMs: Long = 3200L,
    private val onSessionUpdated: ((MiAuthSession) -> Unit)? = null,
) : CloudStorageProvider {

    private companion object {
        const val KEEP_ALIVE_INTERVAL_MS = 5L * 60L * 1000L
        const val CAMERA_ALBUM_ID = "1"
        const val CAMERA_ALBUM_NAME = "Camera"
        const val MAX_LIST_PAGE_SIZE = 100
        const val MAX_RATE_LIMIT_RETRIES = 3
        const val TEST_RATE_LIMIT_BACKOFF_MS = 10L
        const val CODE_RATE_LIMITED_API = 50002
    }

    override val engineMode: CloudEngineMode = CloudEngineMode.XIAOMI_GALLERY

    @Volatile
    private var activeSession: MiAuthSession? = null
    private val sessionMutex = Mutex()

    private val prepareMutex = Mutex()

    @Volatile
    internal var preparedForUserId: String? = null
        private set

    @Volatile
    private var preparedForServiceToken: String? = null

    @Volatile
    internal var e2eeEnabled: Boolean = false
        private set

    private val listRateLimitMutex = Mutex()
    private var lastListCallMs: Long = 0L

    private val uploader = MiKssUploader(httpClient = httpClient)
    private val downloader = MiKssDownloader(httpClient = httpClient)

    private data class RawCallResult(
        val unauthorized: Boolean,
        val httpCode: Int,
        val body: String,
        val setCookies: List<String>,
    )

    private class RawBinaryCallResult(
        val unauthorized: Boolean,
        val httpCode: Int,
        val bytes: ByteArray,
        val setCookies: List<String>,
    )

    private val sessionEpoch = java.util.concurrent.atomic.AtomicLong(1L)

    override fun currentSession(): MiAuthSession? = activeSession

    override fun updateSession(session: MiAuthSession?) {
        val previous = activeSession
        if (session == null || previous == null || session.userId != previous.userId) {
            sessionEpoch.incrementAndGet()
            preparedForUserId = null
            preparedForServiceToken = null
            e2eeEnabled = false
            lastListCallMs = 0L
        } else if (session.serviceToken != previous.serviceToken) {
            preparedForServiceToken = null
        }
        activeSession = session
    }

    override suspend fun ensureValidSession(): MiAuthSession {
        var notifySession: MiAuthSession? = null
        val result = sessionMutex.withLock {
            val epochBefore = sessionEpoch.get()
            val current = activeSession ?: throw CloudException.Unauthorized()
            val ageMs = System.currentTimeMillis() - current.serviceTokenIssuedAtMs
            if (ageMs < KEEP_ALIVE_INTERVAL_MS) {
                return@withLock current
            }

            val updated = try {
                val renewed = authClient.keepAliveServiceToken(current)
                if (preparedForUserId == current.userId && preparedForServiceToken == current.serviceToken) {
                    preparedForServiceToken = renewed.serviceToken
                }
                renewed
            } catch (unauth: CloudException.Unauthorized) {
                if (!current.hasLongLivedToken) {
                    throw unauth
                }
                val recovered = authClient.refreshSessionWithPassToken(current)
                preparedForServiceToken = null
                recovered
            }

            if (sessionEpoch.get() != epochBefore || activeSession == null || activeSession?.userId != current.userId) {
                throw CloudException.Unauthorized()
            }
            activeSession = updated
            notifySession = updated
            updated
        }
        notifySession?.let { onSessionUpdated?.invoke(it) }
        return result
    }

    override suspend fun getQuota(): CloudQuota {
        val root = getIMiJson(
            pathSegments = listOf("status", "alldetail"),
            queryParams = mapOf("ts" to System.currentTimeMillis().toString()),
            allowKeepAliveCheck = false,
        )
        val data = root.objectOrNull("data")
            ?: throw CloudException.ApiError(-1, "容量响应缺少 data")

        val totalBytes = data.longOrNull("totalQuota") ?: 0L
        val usedBytes = data.longOrNull("used") ?: 0L
        val usedDetail = data.objectOrNull("usedDetail")

        val driveUsedBytes = extractUsedDetailBytes(usedDetail, "Drive")
        val galleryUsedBytes = extractUsedDetailBytes(usedDetail, "GalleryImage")
            .takeIf { it > 0L }
            ?: extractUsedDetailBytes(usedDetail, "Gallery")

        val e2eeStatus = data.stringOrNull("e2eeStatus")
            ?: root.stringOrNull("e2eeStatus")
        val quotaE2ee = isE2eeStatusEnabled(e2eeStatus)
        if (quotaE2ee) {
            e2eeEnabled = true
        }

        return CloudQuota(
            totalBytes = totalBytes,
            usedBytes = usedBytes,
            driveUsedBytes = driveUsedBytes,
            galleryUsedBytes = galleryUsedBytes,
            e2eeEnabled = quotaE2ee || e2eeEnabled,
        )
    }

    override suspend fun listChildren(
        parentId: String,
        pageNo: Int,
        limit: Int,
        foldersOnly: Boolean,
    ): CloudListPage {
        if (pageNo < 1) {
            throw CloudException.InvalidParams("pageNo 必须 >= 1", 10008)
        }
        if (limit < 1) {
            throw CloudException.InvalidParams("limit 必须 >= 1", 10008)
        }

        val session = acquireSessionForRequest(allowKeepAliveCheck = true)
        ensurePrepared(session)

        val pageNum = (pageNo - 1).coerceAtLeast(0)
        val pageSize = limit.coerceIn(1, MAX_LIST_PAGE_SIZE)
        val isRoot = parentId == CloudStorageProvider.ROOT_FOLDER_ID || parentId.isBlank()

        if (foldersOnly) {
            if (!isRoot) {
                // Xiaomi Cloud Gallery albums are flat and contain no nested sub-albums.
                return CloudListPage(emptyList(), hasMore = false, totalCount = 0L)
            }

            val root = getListJsonWithRateLimitAndRetry(
                pathSegments = listOf("gallery", "user", "album", "list"),
                queryParams = linkedMapOf(
                    "pageNum" to pageNum.toString(),
                    "pageSize" to pageSize.toString(),
                    "isShared" to "false",
                    "numOfThumbnails" to "1",
                ),
            )
            val data = root.objectOrNull("data")
                ?: return CloudListPage(emptyList(), hasMore = false, totalCount = 0L)

            val albumsArray = data.arrayOrNull("albums") ?: data.arrayOrNull("list")
            val items = albumsArray?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                parseAlbumItem(obj)
            } ?: emptyList()

            val hasMore = !(data.booleanOrNull("isLastPage") ?: true)
            val totalCount = data.longOrNull("totalCount")
                ?: data.longOrNull("allCount")
                ?: items.size.toLong()

            return CloudListPage(
                items = items,
                hasMore = hasMore,
                totalCount = totalCount,
            )
        }

        val params = linkedMapOf(
            "pageNum" to pageNum.toString(),
            "pageSize" to pageSize.toString(),
            "isShared" to "false",
        )
        if (!isRoot) {
            params["albumId"] = parentId
        }

        val root = getListJsonWithRateLimitAndRetry(
            pathSegments = listOf("gallery", "user", "galleries"),
            queryParams = params,
        )
        val data = root.objectOrNull("data")
            ?: return CloudListPage(emptyList(), hasMore = false, totalCount = 0L)

        val galleriesArray = data.arrayOrNull("galleries") ?: data.arrayOrNull("list")
        val fallbackAlbumId = if (!isRoot) parentId else CAMERA_ALBUM_ID
        val items = galleriesArray?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            parseGalleryItem(obj, fallbackParentId = fallbackAlbumId)
        } ?: emptyList()

        val hasMore = !(data.booleanOrNull("isLastPage") ?: true)
        val totalCount = data.longOrNull("totalCount")
            ?: data.longOrNull("allCount")
            ?: items.size.toLong()

        return CloudListPage(
            items = items,
            hasMore = hasMore,
            totalCount = totalCount,
        )
    }

    override suspend fun createOrGetFolder(parentId: String, name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            throw CloudException.InvalidName("相册名称不能为空")
        }
        if (trimmed.equals(CAMERA_ALBUM_NAME, ignoreCase = true) || trimmed == "相机") {
            return CAMERA_ALBUM_ID
        }
        if (trimmed.equals("Screenshots", ignoreCase = true) ||
            trimmed.equals("snapshot", ignoreCase = true) ||
            trimmed == "截屏"
        ) {
            return "2"
        }

        val sanitizedName = MiDriveNameRules.sanitizeFileName(trimmed)
        val existingAlbums = listChildren(
            parentId = CloudStorageProvider.ROOT_FOLDER_ID,
            pageNo = 1,
            limit = MAX_LIST_PAGE_SIZE,
            foldersOnly = true,
        )
        existingAlbums.items.firstOrNull { album ->
            album.name.equals(trimmed, ignoreCase = true) ||
                album.name.equals(sanitizedName, ignoreCase = true)
        }?.let { return it.id }

        val createResp = postIMiForm(
            pathSegments = listOf("gallery", "album", "full"),
            params = mapOf("fileName" to sanitizedName),
        )
        val data = createResp.objectOrNull("data")
            ?: throw CloudException.ApiError(-1, "创建云相册响应缺少 data")
        return data.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: data.idOrNull("albumId")?.takeIf { it.isNotBlank() }
            ?: data.objectOrNull("content")?.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: data.objectOrNull("content")?.idOrNull("albumId")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "创建云相册响应缺少相册 ID")
    }

    override suspend fun ensureFolderPath(pathSegments: List<String>): String {
        val leafSegment = pathSegments.lastOrNull { it.isNotBlank() } ?: return CAMERA_ALBUM_ID
        return createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, leafSegment)
    }

    override suspend fun getFileDetail(fileId: String): Pair<CloudItem, CloudDownloadSpec>? {
        validateCloudId(fileId, "fileId")
        val spec = try {
            resolveDownloadSpec(fileId, preferPostFallback = false)
        } catch (_: CloudException.NotFound) {
            return null
        }

        val remoteSizeBytes = try {
            probeRemoteDownloadSize(spec)
        } catch (_: CloudException.NotFound) {
            return null
        }

        val minimalItem = CloudItem(
            id = fileId,
            parentId = CAMERA_ALBUM_ID,
            name = "media_$fileId",
            type = CloudRecordType.PIC,
            sizeBytes = remoteSizeBytes,
            sha1 = null,
            extension = null,
            createTimeMs = 0L,
            modifyTimeMs = 0L,
        )
        return minimalItem to spec
    }

    private fun extractVerifiedRangeSize(response: okhttp3.Response): Long {
        val contentRange = response.header("Content-Range")
        val rawRangeTotal = contentRange
            ?.substringAfterLast('/', "")
            ?.trim()
            ?.takeIf { it != "*" }
            ?.toLongOrNull()
        if (rawRangeTotal != null) {
            if (rawRangeTotal <= 0L) {
                throw CloudException.StorageError("云端原文件大小为 0 字节，已拦截")
            }
            return rawRangeTotal
        }
        if (response.code == 200) {
            val contentLength = response.header("Content-Length")?.trim()?.toLongOrNull()
            if (contentLength != null) {
                if (contentLength <= 0L) {
                    throw CloudException.StorageError("云端原文件大小为 0 字节，已拦截")
                }
                return contentLength
            }
        }
        throw CloudException.StorageError("无法确认云端原文件真实大小，已拦截释放本地")
    }

    private suspend fun probeRemoteDownloadSize(spec: CloudDownloadSpec): Long {
        val targetUrl = parseSafeHttpUrl(spec.url, "云端下载地址")

        val postMeta = spec.postFormMeta?.takeIf { it.isNotBlank() }
        if (postMeta != null) {
            val formBody = FormBody.Builder(Charsets.UTF_8).add("meta", postMeta).build()
            return executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("Range", "bytes=0-0")
                    .post(formBody)
                if (attempt > 0) reqBuilder.header("Connection", "close")
                httpClient.newCall(reqBuilder.build()).executeCancellable { response ->
                    when (response.code) {
                        404, 410 -> throw CloudException.NotFound("云端原文件已不存在 (HTTP ${response.code})")
                        416 -> throw CloudException.StorageError("云端原文件可能为 0 字节或已损坏 (HTTP 416)", 416)
                        in 200..299 -> extractVerifiedRangeSize(response)
                        else -> throw CloudException.StorageError(
                            "云端存储节点校验异常 (HTTP ${response.code})",
                            response.code,
                        )
                    }
                }
            }
        }

        val headSize: Long? = executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val reqBuilder = Request.Builder().url(targetUrl).head()
            if (attempt > 0) reqBuilder.header("Connection", "close")
            httpClient.newCall(reqBuilder.build()).executeCancellable { response ->
                when (response.code) {
                    in 200..299 -> {
                        val cl = response.header("Content-Length")?.trim()?.toLongOrNull()
                        if (cl != null && cl <= 0L) {
                            throw CloudException.StorageError("云端原文件大小为 0 字节，已拦截")
                        }
                        cl
                    }
                    404, 410 -> throw CloudException.NotFound("云端原文件已不存在 (HTTP ${response.code})")
                    403, 405, 501 -> null // Signed GET-only URLs: fall through to Range: bytes=0-0 GET probe
                    else -> throw CloudException.StorageError(
                        "云端存储节点校验异常 (HTTP ${response.code})",
                        response.code,
                    )
                }
            }
        }
        if (headSize != null && headSize > 0L) return headSize

        return executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val reqBuilder = Request.Builder()
                .url(targetUrl)
                .header("Range", "bytes=0-0")
                .get()
            if (attempt > 0) reqBuilder.header("Connection", "close")
            httpClient.newCall(reqBuilder.build()).executeCancellable { response ->
                when (response.code) {
                    404, 410 -> throw CloudException.NotFound("云端原文件已不存在 (HTTP ${response.code})")
                    416 -> throw CloudException.StorageError("云端原文件可能为 0 字节或已损坏 (HTTP 416)", 416)
                    in 200..299 -> extractVerifiedRangeSize(response)
                    else -> throw CloudException.StorageError(
                        "云端存储节点校验异常 (HTTP ${response.code})",
                        response.code,
                    )
                }
            }
        }
    }

    override suspend fun resolveDownloadSpec(
        fileId: String,
        preferPostFallback: Boolean,
    ): CloudDownloadSpec {
        validateCloudId(fileId, "fileId")

        val storageResp = try {
            getIMiJson(
                pathSegments = listOf("gallery", "storage"),
                queryParams = linkedMapOf(
                    "id" to fileId,
                    "callBack" to "cb",
                    "ts" to System.currentTimeMillis().toString(),
                ),
            )
        } catch (e: CloudException.ApiError) {
            if (e.code == 404) {
                throw CloudException.NotFound("云相册文件不存在: $fileId")
            }
            throw e
        }

        val data = storageResp.objectOrNull("data")
            ?: throw CloudException.NotFound("未找到云相册文件存储信息: $fileId")
        val rawStorageUrl = data.stringOrNull("url")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.NotFound("云相册存储响应缺少 url: $fileId")

        val resolvedStorageUrl = if (rawStorageUrl.startsWith("/")) {
            "${iMiBaseUrl.trimEnd('/')}$rawStorageUrl"
        } else {
            rawStorageUrl
        }
        val targetHttpUrl = resolvedStorageUrl.toHttpUrlOrNull()
            ?: throw CloudException.StorageError("云相册存储地址无效")

        val rawPayload = if (shouldAttachMiCookies(targetHttpUrl, iMiBaseUrl)) {
            val session = acquireSessionForRequest(allowKeepAliveCheck = false)
            val req = Request.Builder()
                .url(targetHttpUrl)
                .header("Cookie", iMiCookieHeader(session))
                .get()
                .build()
            httpClient.executeWithSafeRedirects(
                initialRequest = req,
                allowedCookiePredicate = { nextUrl -> shouldAttachMiCookies(nextUrl, iMiBaseUrl) },
            ) { response ->
                if (response.code == 401) {
                    throw CloudException.Unauthorized()
                }
                if (response.code == 404) {
                    throw CloudException.NotFound("云相册存储对象不存在: $fileId")
                }
                if (!response.isSuccessful) {
                    throw CloudException.StorageError(
                        "获取云相册下载地址失败 (HTTP ${response.code})",
                        response.code,
                    )
                }
                response.body?.string().orEmpty()
            }
        } else {
            val req = Request.Builder()
                .url(targetHttpUrl)
                .get()
                .build()
            httpClient.newCall(req).executeCancellable { response ->
                if (response.code == 404) {
                    throw CloudException.NotFound("云相册存储对象不存在: $fileId")
                }
                if (!response.isSuccessful) {
                    throw CloudException.StorageError(
                        "获取云相册下载地址失败 (HTTP ${response.code})",
                        response.code,
                    )
                }
                response.body?.string().orEmpty()
            }
        }

        val payload = unwrapJsonpToObject(rawPayload)
        val nestedData = payload.objectOrNull("data")
        val downloadUrl = payload.stringOrNull("url")?.takeIf { it.isNotBlank() }
            ?: nestedData?.stringOrNull("url")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("云相册下载响应缺少 url")
        val meta = payload.stringOrNull("meta")?.takeIf { it.isNotBlank() }
            ?: nestedData?.stringOrNull("meta")?.takeIf { it.isNotBlank() }
        val expireAtMs = payload.longOrNull("expireAt")
            ?: nestedData?.longOrNull("expireAt")
            ?: data.longOrNull("expireAt")

        return CloudDownloadSpec(
            url = downloadUrl,
            postFormMeta = meta,
            expireAtMs = expireAtMs,
        )
    }

    override suspend fun downloadFile(
        fileId: String,
        destFile: File,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?,
    ) {
        val spec = resolveDownloadSpec(fileId, preferPostFallback = false)
        downloader.downloadToFile(
            spec = spec,
            destFile = destFile,
            onProgress = onProgress,
        )
    }

    override suspend fun downloadBytes(fileId: String): ByteArray {
        val spec = resolveDownloadSpec(fileId, preferPostFallback = false)
        return downloader.downloadToBytes(spec)
    }

    override suspend fun downloadThumbnailUrl(url: String): ByteArray {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            throw CloudException.InvalidParams("缩略图 URL 不能为空", 10016)
        }
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            return decodeDataUriBytes(trimmed)
        }

        val resolvedUrl = if (trimmed.startsWith("/")) {
            "${iMiBaseUrl.trimEnd('/')}$trimmed"
        } else {
            trimmed
        }
        val targetHttpUrl = resolvedUrl.toHttpUrlOrNull()
            ?: throw CloudException.InvalidParams("非法缩略图 URL", 10008)

        if (shouldAttachMiCookies(targetHttpUrl, iMiBaseUrl)) {
            return executeAuthenticatedBinaryGet(targetHttpUrl)
        }

        // Signed third-party CDN URL: NEVER attach i.mi.com cookies even on HTTP 401/403!
        val plainRequest = Request.Builder()
            .url(targetHttpUrl)
            .get()
            .build()
        val plainResult = httpClient.newCall(plainRequest).executeCancellable { response ->
            val bytes = if (response.isSuccessful) {
                response.body?.bytes() ?: ByteArray(0)
            } else {
                ByteArray(0)
            }
            response.code to bytes
        }

        val (httpCode, bytes) = plainResult
        if (httpCode in 200..299) {
            return bytes
        }
        throw CloudException.ApiError(httpCode, "下载缩略图失败 (HTTP $httpCode)")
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
        if (sizeBytes <= 0L) {
            throw CloudException.InvalidParams("小米云相册不支持上传 0 字节空文件 (size=$sizeBytes)", 10008)
        }
        if (sizeBytes > CloudStorageProvider.MAX_SINGLE_FILE_BYTES) {
            throw CloudException.FileTooLarge()
        }
        if (fileName.isBlank()) {
            throw CloudException.InvalidName("文件名不能为空")
        }

        // Compute whole-file SHA-1 and 4 MiB per-block SHA-1 & MD5 in a single streaming pass
        // BEFORE making any HTTP request so size/SHA-1 drift aborts cleanly with zero network traffic.
        val hashSummary = uploader.computeHashes(openStream, sizeBytes, precomputedSha1)
        val wholeSha1 = hashSummary.wholeSha1
        val blocks = hashSummary.blocks
        val expectedSha1Norm = precomputedSha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (expectedSha1Norm != null && !wholeSha1.equals(expectedSha1Norm, ignoreCase = true)) {
            throw CloudException.StorageError(
                "待上传文件内容已变化（SHA-1 不一致：预期 $expectedSha1Norm，实际 $wholeSha1），已中止上传以防顶包",
            )
        }
        if (sizeBytes > 0L && hashSummary.totalSize != sizeBytes) {
            throw CloudException.StorageError(
                "待上传文件大小已变化（预期 $sizeBytes 字节，实际 ${hashSummary.totalSize} 字节），已中止上传以防顶包",
            )
        }

        val session = acquireSessionForRequest(allowKeepAliveCheck = true)
        ensurePrepared(session)

        val safeFileName = if (MiDriveNameRules.validateName(fileName)) {
            fileName
        } else {
            MiDriveNameRules.sanitizeFileName(fileName)
        }

        val groupId = if (parentId == CloudStorageProvider.ROOT_FOLDER_ID || parentId.isBlank()) {
            CAMERA_ALBUM_ID
        } else {
            validateCloudId(parentId, "parentId")
            parentId
        }
        val mediaType = if (mimeType.startsWith("video/", ignoreCase = true)) "video" else "image"
        val effectiveMimeType = mimeType.ifBlank {
            if (mediaType == "video") "video/mp4" else "image/jpeg"
        }
        val lastDot = safeFileName.lastIndexOf('.')
        val title = if (lastDot > 0) safeFileName.substring(0, lastDot) else safeFileName

        // Step 1: POST /gallery/user/full
        val createPayloadJson = buildJsonObject {
            putJsonObject("content") {
                put("type", mediaType)
                put("groupId", groupId)
                put("mimeType", effectiveMimeType)
                put("fileName", safeFileName)
                put("title", title)
                put("sha1", wholeSha1)
                put("size", sizeBytes)
                put("dateTaken", localCreateTimeMs)
                put("dateModified", localModifyTimeMs)
            }
            putJsonArray("block_infos") {
                for (block in blocks) {
                    addJsonObject {
                        put("sha1", block.sha1)
                        put("md5", block.md5)
                        put("size", block.size)
                    }
                }
            }
        }.toString()

        val createResp = postIMiForm(
            pathSegments = listOf("gallery", "user", "full"),
            params = linkedMapOf(
                "data" to createPayloadJson,
                "withThumbnail" to "true",
            ),
        )

        val createData = createResp.objectOrNull("data")
            ?: throw CloudException.StorageError("云相册创建上传响应缺少 data")
        val fid = createData.objectOrNull("content")?.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: createData.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: createData.idOrNull("fileId")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("云相册创建上传响应缺少文件 ID")

        val kssObj = createData.objectOrNull("kss")
        val explicitExists = createData.booleanOrNull("fileExists")
            ?: createData.booleanOrNull("existed")
            ?: createData.booleanOrNull("exists")

        if (explicitExists == true) {
            val contentObj = createData.objectOrNull("content")
            val contentStatus = contentObj?.stringOrNull("status")?.lowercase()
            if (contentStatus == "deleted" || contentStatus == "purged" || contentStatus == "trash") {
                throw CloudException.StorageError("云相册秒传返回异常状态 (status=$contentStatus)，已拦截")
            }
            val returnedSha1 = contentObj?.stringOrNull("sha1")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (returnedSha1 != null && !returnedSha1.equals(wholeSha1, ignoreCase = true)) {
                throw CloudException.StorageError(
                    "云相册秒传返回 SHA-1 不一致（本地 $wholeSha1，云端 $returnedSha1），已拦截以防顶包",
                )
            }
            val returnedSize = contentObj?.longOrNull("size")
            if (returnedSize != null && returnedSize > 0L && returnedSize != hashSummary.totalSize) {
                throw CloudException.StorageError(
                    "云相册秒传返回大小不一致（本地 ${hashSummary.totalSize}，云端 $returnedSize），已拦截以防顶包",
                )
            }
            onProgress?.invoke(
                CloudUploadProgress(
                    bytesUploaded = sizeBytes,
                    totalBytes = sizeBytes,
                    completedBlocks = blocks.size,
                    totalBlocks = blocks.size,
                ),
            )
            return CloudUploadResult(
                fileId = fid,
                rapidUploaded = true,
                sha1 = wholeSha1,
                sizeBytes = sizeBytes,
            )
        }

        if (kssObj == null) {
            throw CloudException.StorageError("云相册未返回有效上传凭证 (kss) 且未确认秒传，为防假备份已中止")
        }

        // Step 2: KSS 4 MiB block uploads (no i.mi.com cookies sent to KSS nodes)
        val kssStat = kssObj.stringOrNull("stat")
        if (kssStat != null && !kssStat.equals("OK", ignoreCase = true)) {
            throw CloudException.StorageError("云相册 KSS 初始化失败: stat=$kssStat")
        }

        val fileMeta = kssObj.stringOrNull("file_meta")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("云相册 KSS 响应缺少 file_meta")
        val nodeUrls = kssObj.arrayOrNull("node_urls")
            ?.mapNotNull { elem ->
                val prim = elem as? JsonPrimitive ?: return@mapNotNull null
                if (prim is JsonNull) return@mapNotNull null
                prim.content.takeIf { it.isNotBlank() }
            }
            ?: emptyList()
        val blockMetas = kssObj.arrayOrNull("block_metas")?.map { it.jsonObject }
            ?: throw CloudException.StorageError("云相册 KSS 响应缺少 block_metas")

        if (blockMetas.size != blocks.size) {
            throw CloudException.StorageError(
                "云相册 KSS block_metas 数量(${blockMetas.size})与本地分块数(${blocks.size})不匹配",
            )
        }

        val commitMetas = Array(blocks.size) { "" }
        uploader.uploadBlocksStreaming(
            openStream = openStream,
            blocks = blocks,
            blockMetas = blockMetas,
            nodeUrls = nodeUrls,
            fileMeta = fileMeta,
            totalSize = sizeBytes,
            commitMetas = commitMetas,
            onProgress = onProgress,
        )

        // Step 3: POST /gallery/user/full/<fid>/storage with merged commit_metas
        val commitMetasArray = buildJsonArray {
            for (cm in commitMetas) {
                addJsonObject {
                    put("commit_meta", cm)
                }
            }
        }
        val mergedKss = JsonObject(
            kssObj.toMutableMap().apply {
                put("commit_metas", commitMetasArray)
            },
        )
        val commitDataJson = buildJsonObject {
            put("kss", mergedKss)
        }.toString()

        val commitResp = postIMiForm(
            pathSegments = listOf("gallery", "user", "full", fid, "storage"),
            params = mapOf("data" to commitDataJson),
        )
        val commitData = commitResp.objectOrNull("data")
        val commitKssStat = commitData?.objectOrNull("kss")?.stringOrNull("stat")
        if (commitKssStat != null && !commitKssStat.equals("OK", ignoreCase = true)) {
            throw CloudException.StorageError("云相册提交上传失败: kss.stat=$commitKssStat")
        }
        val canonicalFid = commitData?.objectOrNull("content")?.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: commitData?.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: commitData?.idOrNull("fileId")?.takeIf { it.isNotBlank() }
            ?: fid

        return CloudUploadResult(
            fileId = canonicalFid,
            rapidUploaded = false,
            sha1 = wholeSha1,
            sizeBytes = sizeBytes,
        )
    }

    override suspend fun uploadBytes(
        parentId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): CloudUploadResult {
        val now = System.currentTimeMillis()
        return uploadFile(
            parentId = parentId,
            fileName = fileName,
            mimeType = mimeType,
            sizeBytes = bytes.size.toLong(),
            localCreateTimeMs = now,
            localModifyTimeMs = now,
            openStream = { ByteArrayInputStream(bytes) },
        )
    }

    override suspend fun rename(recordId: String, newName: String) {
        throw CloudException.ApiError(400, "小米云相册暂不支持重命名云端照片")
    }

    override suspend fun moveToTrash(targets: List<CloudDeleteTarget>): CloudBatchOpResult {
        if (targets.isEmpty()) {
            return CloudBatchOpResult(emptyList(), emptyList())
        }

        val succeededIds = mutableListOf<String>()
        val failures = mutableListOf<CloudBatchFailure>()

        for (target in targets) {
            try {
                postIMiForm(
                    pathSegments = listOf("gallery", "info", "delete"),
                    params = mapOf("id" to target.id),
                )
                succeededIds.add(target.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CloudException.Unauthorized) {
                throw e
            } catch (e: CloudException.NotFound) {
                succeededIds.add(target.id)
            } catch (e: CloudException) {
                val msgLower = e.message.orEmpty().lowercase()
                val alreadyDeleted = e.code == 404 ||
                    e.code == 11002 ||
                    msgLower.contains("status is not custom") ||
                    msgLower.contains("已移入回收站") ||
                    msgLower.contains("已被移入回收站")
                if (alreadyDeleted) {
                    succeededIds.add(target.id)
                } else {
                    failures.add(
                        CloudBatchFailure(
                            recordId = target.id,
                            errCode = e.code ?: -1,
                            message = e.message,
                        ),
                    )
                }
            }
        }

        return CloudBatchOpResult(
            succeededIds = succeededIds,
            failures = failures,
        )
    }

    override suspend fun listTrash(cursor: String?): CloudTrashPage =
        CloudTrashPage(items = emptyList(), hasMore = false, nextCursor = null)

    override suspend fun restoreFromTrash(trashItemId: String) {
        throw CloudException.ApiError(501, "小米云相册回收站请前往 i.mi.com 或系统相册回收站管理")
    }

    override suspend fun purgeFromTrash(trashItemId: String) {
        throw CloudException.ApiError(501, "小米云相册回收站请前往 i.mi.com 或系统相册回收站管理")
    }

    // --- Session prepare & rate limiting ---

    private suspend fun ensurePrepared(session: MiAuthSession) {
        if (preparedForUserId == session.userId && preparedForServiceToken == session.serviceToken) {
            return
        }
        prepareMutex.withLock {
            val latest = activeSession ?: session
            if (preparedForUserId == latest.userId && preparedForServiceToken == latest.serviceToken) {
                return@withLock
            }

            checkEncInfoBestEffort(latest)

            postIMiForm(
                pathSegments = listOf("gallery", "user", "lite", "index", "prepare"),
                params = emptyMap(),
                allowKeepAliveCheck = false,
            )

            val postPrepare = activeSession ?: latest
            preparedForUserId = postPrepare.userId
            preparedForServiceToken = postPrepare.serviceToken
        }
    }

    private suspend fun checkEncInfoBestEffort(session: MiAuthSession) {
        try {
            val url = iMiBaseUrl.trimEnd('/').toHttpUrl().newBuilder()
                .addPathSegments("mic/keybag/v1/getEncInfo")
                .addQueryParameter("hsid", "2")
                .addQueryParameter("appId", "micloud")
                .addQueryParameter("ts", System.currentTimeMillis().toString())
                .build()

            val request = Request.Builder()
                .url(url)
                .header("Cookie", iMiCookieHeader(session))
                .get()
                .build()

            val (httpCode, rawBody, setCookies) = httpClient.executeWithSafeRedirects(
                initialRequest = request,
                allowedCookiePredicate = { nextUrl -> shouldAttachMiCookies(nextUrl, iMiBaseUrl) },
            ) { response ->
                val cookies = if (shouldAttachMiCookies(response.request.url, iMiBaseUrl)) {
                    response.headers("Set-Cookie")
                } else {
                    emptyList()
                }
                Triple(
                    response.code,
                    response.body?.string().orEmpty(),
                    cookies,
                )
            }

            if (httpCode in 200..299 && rawBody.isNotBlank()) {
                captureRefreshedCookiesIfAny(session.userId, session.serviceToken, setCookies)
                val parsed = MiJson.parseObject(rawBody)
                val status = parsed.objectOrNull("data")?.stringOrNull("e2eeStatus")
                    ?: parsed.stringOrNull("e2eeStatus")
                if (isE2eeStatusEnabled(status)) {
                    e2eeEnabled = true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Best-effort check: treat 404 or network failure as unknown (false).
        }
    }

    private suspend fun acquireListRateLimitSlot() {
        if (listGapMs <= 0L) return
        listRateLimitMutex.withLock {
            val now = System.currentTimeMillis()
            if (lastListCallMs > 0L) {
                val elapsed = now - lastListCallMs
                if (elapsed < listGapMs) {
                    delay(listGapMs - elapsed)
                }
            }
            lastListCallMs = System.currentTimeMillis()
        }
    }

    private suspend fun getListJsonWithRateLimitAndRetry(
        pathSegments: List<String>,
        queryParams: Map<String, String>,
    ): JsonObject {
        var attempt = 0
        while (true) {
            acquireListRateLimitSlot()
            try {
                val paramsWithTs = LinkedHashMap<String, String>(queryParams.size + 1).apply {
                    putAll(queryParams)
                    put("ts", System.currentTimeMillis().toString())
                }
                return getIMiJson(
                    pathSegments = pathSegments,
                    queryParams = paramsWithTs,
                )
            } catch (e: CloudException.ApiError) {
                val isRateLimited = e.code == 503 || e.code == CODE_RATE_LIMITED_API
                if (!isRateLimited || attempt >= MAX_RATE_LIMIT_RETRIES) {
                    throw e
                }
                val backoffMs = if (listGapMs > 0L) {
                    listGapMs * (attempt + 1)
                } else {
                    TEST_RATE_LIMIT_BACKOFF_MS
                }
                delay(backoffMs)
                attempt++
            }
        }
    }

    // --- Internal authenticated HTTP plumbing ---

    private suspend fun getIMiJson(
        pathSegments: List<String>,
        queryParams: Map<String, String> = emptyMap(),
        allowKeepAliveCheck: Boolean = true,
    ): JsonObject {
        val urlBuilder = iMiBaseUrl.trimEnd('/').toHttpUrl().newBuilder()
        for (segment in pathSegments) {
            urlBuilder.addPathSegment(segment)
        }
        for ((k, v) in queryParams) {
            urlBuilder.addQueryParameter(k, v)
        }
        val url = urlBuilder.build()

        return executeAuthenticatedJson(allowKeepAliveCheck = allowKeepAliveCheck) { session ->
            Request.Builder()
                .url(url)
                .header("Cookie", iMiCookieHeader(session))
                .get()
                .build()
        }
    }

    private suspend fun postIMiForm(
        pathSegments: List<String>,
        params: Map<String, String>,
        allowKeepAliveCheck: Boolean = true,
    ): JsonObject {
        val urlBuilder = iMiBaseUrl.trimEnd('/').toHttpUrl().newBuilder()
        for (segment in pathSegments) {
            urlBuilder.addPathSegment(segment)
        }
        val url = urlBuilder.build()

        return executeAuthenticatedJson(allowKeepAliveCheck = allowKeepAliveCheck) { session ->
            val formBuilder = FormBody.Builder(Charsets.UTF_8)
            for ((k, v) in params) {
                formBuilder.add(k, v)
            }
            formBuilder.add("serviceToken", session.serviceToken)

            Request.Builder()
                .url(url)
                .header("Cookie", iMiCookieHeader(session))
                .post(formBuilder.build())
                .build()
        }
    }

    private suspend fun executeAuthenticatedJson(
        allowKeepAliveCheck: Boolean,
        buildRequest: (MiAuthSession) -> Request,
    ): JsonObject {
        val initialSession = acquireSessionForRequest(allowKeepAliveCheck)
        val firstAttempt = performSingleCall(initialSession, buildRequest)
        if (!firstAttempt.unauthorized) {
            return parseAndValidateResponse(firstAttempt, initialSession.userId, initialSession.serviceToken)
        }

        val recoveredSession = recoverAfterUnauthorized(initialSession.userId, initialSession.serviceToken)
        val retryAttempt = performSingleCall(recoveredSession, buildRequest)
        if (retryAttempt.unauthorized) {
            throw CloudException.Unauthorized()
        }
        return parseAndValidateResponse(retryAttempt, recoveredSession.userId, recoveredSession.serviceToken)
    }

    private suspend fun executeAuthenticatedBinaryGet(url: HttpUrl): ByteArray {
        val initialSession = acquireSessionForRequest(allowKeepAliveCheck = true)
        val firstAttempt = performBinaryGet(url, initialSession)
        if (!firstAttempt.unauthorized) {
            return validateBinaryResponse(firstAttempt, initialSession.userId, initialSession.serviceToken)
        }

        val recoveredSession = recoverAfterUnauthorized(initialSession.userId, initialSession.serviceToken)
        val retryAttempt = performBinaryGet(url, recoveredSession)
        if (retryAttempt.unauthorized) {
            throw CloudException.Unauthorized()
        }
        return validateBinaryResponse(retryAttempt, recoveredSession.userId, recoveredSession.serviceToken)
    }

    private suspend fun acquireSessionForRequest(allowKeepAliveCheck: Boolean): MiAuthSession {
        val current = activeSession ?: throw CloudException.Unauthorized()
        if (!allowKeepAliveCheck) {
            return current
        }
        val ageMs = System.currentTimeMillis() - current.serviceTokenIssuedAtMs
        return if (ageMs >= KEEP_ALIVE_INTERVAL_MS) {
            ensureValidSession()
        } else {
            current
        }
    }

    private suspend fun recoverAfterUnauthorized(
        failedUserId: String,
        failedServiceToken: String,
    ): MiAuthSession {
        var notifySession: MiAuthSession? = null
        val result = sessionMutex.withLock {
            val epochBefore = sessionEpoch.get()
            val current = activeSession ?: throw CloudException.Unauthorized()
            if (current.userId != failedUserId) {
                throw CloudException.Unauthorized()
            }
            if (current.serviceToken != failedServiceToken) {
                return@withLock current
            }
            if (!current.hasLongLivedToken) {
                throw CloudException.Unauthorized()
            }
            val recovered = authClient.refreshSessionWithPassToken(current)
            if (sessionEpoch.get() != epochBefore || activeSession == null || activeSession?.userId != failedUserId) {
                throw CloudException.Unauthorized()
            }
            preparedForServiceToken = null
            activeSession = recovered
            notifySession = recovered
            recovered
        }
        notifySession?.let { onSessionUpdated?.invoke(it) }
        return result
    }

    private suspend fun performSingleCall(
        session: MiAuthSession,
        buildRequest: (MiAuthSession) -> Request,
    ): RawCallResult {
        val request = buildRequest(session)
        return httpClient.executeWithSafeRedirects(
            initialRequest = request,
            allowedCookiePredicate = { nextUrl -> shouldAttachMiCookies(nextUrl, iMiBaseUrl) },
        ) { response ->
            val rawBody = response.body?.string().orEmpty()
            val setCookies = if (shouldAttachMiCookies(response.request.url, iMiBaseUrl)) {
                response.headers("Set-Cookie")
            } else {
                emptyList()
            }
            if (response.code == 401) {
                return@executeWithSafeRedirects RawCallResult(
                    unauthorized = true,
                    httpCode = 401,
                    body = rawBody,
                    setCookies = setCookies,
                )
            }

            val isJson401 = rawBody.isNotBlank() && runCatching {
                val parsed = MiJson.parseObject(rawBody)
                parsed.intOrNull("R") == 401 || parsed.intOrNull("code") == 401
            }.getOrDefault(false)

            RawCallResult(
                unauthorized = isJson401,
                httpCode = response.code,
                body = rawBody,
                setCookies = setCookies,
            )
        }
    }

    private suspend fun parseAndValidateResponse(
        result: RawCallResult,
        usedUserId: String,
        usedServiceToken: String,
    ): JsonObject {
        if (result.httpCode !in 200..299) {
            throw CloudException.ApiError(
                result.httpCode,
                "小米云请求失败 (HTTP ${result.httpCode})",
            )
        }

        captureRefreshedCookiesIfAny(usedUserId, usedServiceToken, result.setCookies)

        val json = MiJson.parseObject(result.body)
        val code = json.intOrNull("code")
        if (code != null && code != 0) {
            throw mapMiCloudError(code, json)
        }
        val legacyR = json.intOrNull("R")
        if (legacyR != null && legacyR != 0) {
            throw mapMiCloudError(legacyR, json)
        }
        val resultStr = json.stringOrNull("result")
        if (resultStr != null && !resultStr.equals("ok", ignoreCase = true)) {
            val errCode = code?.takeIf { it != 0 } ?: -1
            throw mapMiCloudError(errCode, json)
        }
        return json
    }

    private suspend fun performBinaryGet(
        url: HttpUrl,
        session: MiAuthSession,
    ): RawBinaryCallResult {
        val request = Request.Builder()
            .url(url)
            .header("Cookie", iMiCookieHeader(session))
            .get()
            .build()
        return httpClient.executeWithSafeRedirects(
            initialRequest = request,
            allowedCookiePredicate = { nextUrl -> shouldAttachMiCookies(nextUrl, iMiBaseUrl) },
        ) { response ->
            val setCookies = if (shouldAttachMiCookies(response.request.url, iMiBaseUrl)) {
                response.headers("Set-Cookie")
            } else {
                emptyList()
            }
            if (response.code == 401) {
                return@executeWithSafeRedirects RawBinaryCallResult(
                    unauthorized = true,
                    httpCode = 401,
                    bytes = ByteArray(0),
                    setCookies = setCookies,
                )
            }
            val bytes = if (response.isSuccessful) {
                response.body?.bytes() ?: ByteArray(0)
            } else {
                ByteArray(0)
            }
            RawBinaryCallResult(
                unauthorized = false,
                httpCode = response.code,
                bytes = bytes,
                setCookies = setCookies,
            )
        }
    }

    private suspend fun validateBinaryResponse(
        result: RawBinaryCallResult,
        usedUserId: String,
        usedServiceToken: String,
    ): ByteArray {
        if (result.httpCode !in 200..299) {
            throw CloudException.ApiError(
                result.httpCode,
                "下载缩略图失败 (HTTP ${result.httpCode})",
            )
        }
        captureRefreshedCookiesIfAny(usedUserId, usedServiceToken, result.setCookies)
        return result.bytes
    }

    private suspend fun captureRefreshedCookiesIfAny(
        usedUserId: String,
        usedServiceToken: String,
        setCookieHeaders: List<String>,
    ) {
        if (setCookieHeaders.isEmpty()) return
        val cookies = parseValidSetCookies(setCookieHeaders)
        val newServiceToken = cookies["serviceToken"]
        val newSlh = cookies["i.mi.com_slh"]
        val newPh = cookies["i.mi.com_ph"]
        if (newServiceToken == null && newSlh == null && newPh == null) return

        var notifySession: MiAuthSession? = null
        sessionMutex.withLock {
            val current = activeSession ?: return@withLock
            if (current.userId != usedUserId || current.serviceToken != usedServiceToken) {
                return@withLock
            }
            val updated = current.copy(
                serviceToken = newServiceToken ?: current.serviceToken,
                slh = newSlh ?: current.slh,
                ph = newPh ?: current.ph,
                serviceTokenIssuedAtMs = if (newServiceToken != null) {
                    System.currentTimeMillis()
                } else {
                    current.serviceTokenIssuedAtMs
                },
            )
            if (updated != current) {
                if (newServiceToken != null &&
                    preparedForUserId == current.userId &&
                    preparedForServiceToken == current.serviceToken
                ) {
                    preparedForServiceToken = newServiceToken
                }
                activeSession = updated
                notifySession = updated
            }
        }
        notifySession?.let { onSessionUpdated?.invoke(it) }
    }

    // --- Gallery response parsing helpers ---

    private fun parseAlbumItem(obj: JsonObject): CloudItem? {
        val id = obj.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: obj.idOrNull("albumId")?.takeIf { it.isNotBlank() }
            ?: return null

        val rawName = obj.stringOrNull("name")?.takeIf { it.isNotBlank() }
            ?: obj.stringOrNull("albumName")?.takeIf { it.isNotBlank() }
        val resolvedName = when {
            rawName != null -> rawName
            id == CAMERA_ALBUM_ID -> CAMERA_ALBUM_NAME
            id == "2" -> "Screenshots"
            else -> "Album_$id"
        }

        val createTimeMs = obj.longOrNull("createTime")
            ?: obj.longOrNull("dateTaken")
            ?: 0L
        val modifyTimeMs = obj.longOrNull("dateModified")
            ?: obj.longOrNull("modifyTime")
            ?: obj.longOrNull("lastUpdateTime")
            ?: createTimeMs

        return CloudItem(
            id = id,
            parentId = CloudStorageProvider.ROOT_FOLDER_ID,
            name = resolvedName,
            type = CloudRecordType.FOLDER,
            sizeBytes = 0L,
            sha1 = null,
            extension = null,
            createTimeMs = createTimeMs,
            modifyTimeMs = modifyTimeMs,
        )
    }

    private fun parseGalleryItem(obj: JsonObject, fallbackParentId: String): CloudItem? {
        val id = obj.idOrNull("id")?.takeIf { it.isNotBlank() } ?: return null
        val rawType = obj.stringOrNull("type")
        val type = if (rawType.equals("video", ignoreCase = true)) {
            CloudRecordType.VIDEO
        } else {
            CloudRecordType.PIC
        }

        val rawMime = obj.stringOrNull("mimeType")?.takeIf { it.isNotBlank() }
        val extFromMime = inferExtensionFromMime(rawMime, type)
        val rawFileName = obj.stringOrNull("fileName")?.takeIf { it.isNotBlank() }
        val rawTitle = obj.stringOrNull("title")?.takeIf { it.isNotBlank() }

        val defaultExt = extFromMime ?: if (type == CloudRecordType.VIDEO) "mp4" else "jpg"
        val name = when {
            rawFileName != null -> rawFileName
            rawTitle != null -> {
                if (rawTitle.contains('.')) rawTitle else "$rawTitle.$defaultExt"
            }
            else -> "media_$id.$defaultExt"
        }

        val extension = extractExtension(name) ?: extFromMime
        val mimeType = rawMime ?: inferMimeFromExtension(extension, type)

        val resolvedParentId = obj.idOrNull("albumId")?.takeIf { it.isNotBlank() }
            ?: obj.idOrNull("groupId")?.takeIf { it.isNotBlank() }
            ?: fallbackParentId.ifBlank { CAMERA_ALBUM_ID }

        val sizeBytes = obj.longOrNull("size") ?: 0L
        val sha1 = obj.stringOrNull("sha1")?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

        val dateTaken = obj.longOrNull("dateTaken")
        val sortTime = obj.longOrNull("sortTime")
        val createTime = obj.longOrNull("createTime")
        val dateModified = obj.longOrNull("dateModified") ?: obj.longOrNull("modifyTime")

        val createTimeMs = createTime ?: dateTaken ?: sortTime ?: 0L
        val modifyTimeMs = dateModified ?: sortTime ?: dateTaken ?: createTimeMs
        val localCreateTimeMs = dateTaken ?: sortTime ?: createTime
        val localModifyTimeMs = dateModified ?: localCreateTimeMs
        val revision = obj.idOrNull("tag")?.takeIf { it.isNotBlank() }
            ?: obj.idOrNull("revision")?.takeIf { it.isNotBlank() }

        val thumbnailUrl = extractThumbnailUrl(obj)

        return CloudItem(
            id = id,
            parentId = resolvedParentId,
            name = name,
            type = type,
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

    private fun extractThumbnailUrl(obj: JsonObject): String? {
        val thumbInfo = obj.objectOrNull("thumbnailInfo")
        val bigThumbInfo = obj.objectOrNull("bigThumbnailInfo")
        val candidates = listOfNotNull(
            thumbInfo?.stringOrNull("url"),
            thumbInfo?.stringOrNull("data"),
            bigThumbInfo?.stringOrNull("url"),
            bigThumbInfo?.stringOrNull("data"),
            obj.stringOrNull("thumbnail"),
        )
        for (candidate in candidates) {
            val normalized = normalizeThumbnailCandidate(candidate)
            if (normalized != null) {
                return normalized
            }
        }
        return null
    }

    private fun normalizeThumbnailCandidate(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("data:", ignoreCase = true) -> trimmed
            // Ignore raw JPEG Base64 blobs ("/9j/...") while accepting relative URL paths ("/gallery/...")
            trimmed.startsWith("/") &&
                !trimmed.startsWith("/9j/") &&
                trimmed.length > 1 &&
                trimmed[1].isLetter() -> "${iMiBaseUrl.trimEnd('/')}$trimmed"
            else -> null
        }
    }

    private fun unwrapJsonpToObject(raw: String): JsonObject {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw CloudException.StorageError("无法解析云相册 JSONP 下载响应格式")
        }
        return MiJson.parseObject(raw.substring(start, end + 1))
    }

    private fun decodeDataUriBytes(dataUri: String): ByteArray {
        val commaIdx = dataUri.indexOf(',')
        if (commaIdx < 0 || commaIdx >= dataUri.length - 1) {
            throw CloudException.InvalidParams("非法 data URI 缩略图", 10008)
        }
        val payload = dataUri.substring(commaIdx + 1)
        return try {
            Base64.getMimeDecoder().decode(payload)
        } catch (e: IllegalArgumentException) {
            throw CloudException.InvalidParams("解码 data URI 缩略图失败: ${e.message}", 10008)
        }
    }

    private fun extractExtension(fileName: String): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot >= fileName.length - 1) return null
        return fileName.substring(dot + 1).lowercase().takeIf { it.isNotBlank() }
    }

    private fun inferExtensionFromMime(mimeType: String?, type: CloudRecordType): String? {
        return when (mimeType?.lowercase()?.substringBefore(';')?.trim()) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            "image/bmp" -> "bmp"
            "image/x-adobe-dng", "image/dng" -> "dng"
            "video/mp4" -> "mp4"
            "video/quicktime" -> "mov"
            "video/x-matroska" -> "mkv"
            "video/webm" -> "webm"
            "video/3gpp" -> "3gp"
            else -> if (type == CloudRecordType.VIDEO) "mp4" else null
        }
    }

    private fun inferMimeFromExtension(extension: String?, type: CloudRecordType): String {
        return when (extension?.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "bmp" -> "image/bmp"
            "dng" -> "image/x-adobe-dng"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            else -> if (type == CloudRecordType.VIDEO) "video/mp4" else "image/jpeg"
        }
    }

    private fun iMiCookieHeader(session: MiAuthSession): String =
        "serviceToken=${session.serviceToken}; userId=${session.userId}"
}
