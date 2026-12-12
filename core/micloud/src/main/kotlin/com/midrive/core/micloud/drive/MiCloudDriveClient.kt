package com.midrive.core.micloud.drive

import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.auth.MiAuthClient
import com.midrive.core.micloud.internal.MiJson
import com.midrive.core.micloud.internal.arrayOrNull
import com.midrive.core.micloud.internal.booleanOrNull
import com.midrive.core.micloud.internal.executeCancellable
import com.midrive.core.micloud.internal.executeWithSafeRedirects
import com.midrive.core.micloud.internal.idOrNull
import com.midrive.core.micloud.internal.intOrNull
import com.midrive.core.micloud.internal.longOrNull
import com.midrive.core.micloud.internal.mapMiCloudError
import com.midrive.core.micloud.internal.objectOrNull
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
import com.midrive.core.micloud.model.CloudTrashItem
import com.midrive.core.micloud.model.CloudTrashPage
import com.midrive.core.micloud.model.CloudUploadProgress
import com.midrive.core.micloud.model.CloudUploadResult
import com.midrive.core.micloud.model.MiAuthSession
import com.midrive.core.micloud.util.MiDriveNameRules
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/**
 * Complete [CloudStorageProvider] implementation targeting Xiaomi Cloud Drive (`https://i.mi.com`)
 * per live-verified API spec.
 *
 * Key guarantees:
 * - Thread-safe session holder protected by a [Mutex] for single-flight 401 -> `passToken` recovery
 *   and proactive 5-minute `serviceToken` keep-alive renewal.
 * - Every `i.mi.com` request sends `Cookie: serviceToken=<ST>; userId=<UID>`;
 *   every POST form also carries `serviceToken=<ST>`.
 * - Captures refreshed `serviceToken` / `i.mi.com_slh` / `i.mi.com_ph` from `Set-Cookie` headers.
 * - Parses all JSON IDs defensively regardless of numeric (`0`) vs string (`"123..."`) encoding.
 * - Never auto-retries misleading `code == -1` or `code == 50005` errors.
 */
class MiCloudDriveClient(
    private val authClient: MiAuthClient,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val iMiBaseUrl: String = "https://i.mi.com",
    private val onSessionUpdated: ((MiAuthSession) -> Unit)? = null,
) : CloudStorageProvider {

    private companion object {
        const val KEEP_ALIVE_INTERVAL_MS = 5L * 60L * 1000L
        const val MAX_BATCH_DELETE_SIZE = 200
        const val DEFAULT_TASK_POLL_INTERVAL_MS = 200L
        const val MIN_TASK_POLL_INTERVAL_MS = 1L
        const val MAX_TASK_POLL_INTERVAL_MS = 5000L
        const val MAX_TASK_POLL_ATTEMPTS = 300
    }

    @Volatile
    private var activeSession: MiAuthSession? = null
    private val sessionMutex = Mutex()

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

    override val engineMode: CloudEngineMode = CloudEngineMode.XIAOMI_DRIVE

    override fun currentSession(): MiAuthSession? = activeSession

    override fun updateSession(session: MiAuthSession?) {
        val prev = activeSession
        if (session == null || prev == null || session.userId != prev.userId) {
            sessionEpoch.incrementAndGet()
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
                authClient.keepAliveServiceToken(current)
            } catch (unauth: CloudException.Unauthorized) {
                if (!current.hasLongLivedToken) {
                    throw unauth
                }
                authClient.refreshSessionWithPassToken(current)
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
        // /status/alldetail itself renews serviceToken via Set-Cookie, so skip pre-flight keepAlive
        val root = getIMiJson(
            pathSegments = listOf("status", "alldetail"),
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
        val e2eeEnabled = !e2eeStatus.isNullOrBlank() &&
            !e2eeStatus.equals("close", ignoreCase = true) &&
            !e2eeStatus.equals("closed", ignoreCase = true)

        return CloudQuota(
            totalBytes = totalBytes,
            usedBytes = usedBytes,
            driveUsedBytes = driveUsedBytes,
            galleryUsedBytes = galleryUsedBytes,
            e2eeEnabled = e2eeEnabled,
        )
    }

    override suspend fun listChildren(
        parentId: String,
        pageNo: Int,
        limit: Int,
        foldersOnly: Boolean,
    ): CloudListPage {
        if (parentId.isBlank()) {
            throw CloudException.InvalidParams("parentId 不能为空", 10016)
        }
        if (pageNo < 1) {
            throw CloudException.InvalidParams("pageNo 必须 >= 1", 10008)
        }
        if (limit < 1) {
            throw CloudException.InvalidParams("limit 必须 >= 1", 10008)
        }

        val root = getIMiJson(
            pathSegments = listOf("drive", "v2", "user", "folders", "children"),
            queryParams = mapOf(
                "parentId" to parentId,
                "pageNo" to pageNo.toString(),
                "limit" to limit.toString(),
                "type" to if (foldersOnly) "folder" else "",
                "order" to "SERVICE_TIME",
                "reverse" to "true",
            ),
        )
        val data = root.objectOrNull("data")
            ?: return CloudListPage(emptyList(), hasMore = false, totalCount = 0L)

        val items = data.arrayOrNull("records")
            ?.map { parseCloudItem(it.jsonObject, fallbackParentId = parentId) }
            ?: emptyList()
        val hasMore = data.booleanOrNull("hasMore") ?: false
        val totalCount = data.longOrNull("allCount") ?: items.size.toLong()

        return CloudListPage(
            items = items,
            hasMore = hasMore,
            totalCount = totalCount,
        )
    }

    override suspend fun createOrGetFolder(parentId: String, name: String): String {
        if (parentId.isBlank()) {
            throw CloudException.InvalidParams("parentId 不能为空", 10016)
        }
        if (!MiDriveNameRules.validateName(name)) {
            throw CloudException.InvalidName("非法目录名称: $name")
        }

        val root = postIMiForm(
            pathSegments = listOf("drive", "v2", "user", "folders", "create"),
            params = mapOf(
                "name" to name,
                "parentId" to parentId,
            ),
        )
        val data = root.objectOrNull("data")
            ?: throw CloudException.ApiError(-1, "创建目录响应缺少 data")
        return data.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "创建目录响应缺少目录 ID")
    }

    override suspend fun ensureFolderPath(pathSegments: List<String>): String {
        var currentParentId = CloudStorageProvider.ROOT_FOLDER_ID
        for (segment in pathSegments) {
            if (segment.isEmpty()) continue
            currentParentId = createOrGetFolder(currentParentId, segment)
        }
        return currentParentId
    }

    private fun isDriveRecordDeleted(data: JsonObject): Boolean {
        if (data.booleanOrNull("deleted") == true ||
            data.booleanOrNull("isDeleted") == true ||
            data.booleanOrNull("inTrash") == true ||
            data.booleanOrNull("trashed") == true
        ) {
            return true
        }
        val status = data.stringOrNull("status")?.trim()?.lowercase()
        return status == "deleted" || status == "trash" || status == "trashed" ||
            status == "purged" || status == "recycled"
    }

    override suspend fun getFileDetail(fileId: String): Pair<CloudItem, CloudDownloadSpec>? {
        validateCloudId(fileId, "fileId")
        val root = try {
            getIMiJson(pathSegments = listOf("drive", "v2", "user", "files", fileId))
        } catch (_: CloudException.NotFound) {
            return null
        }

        val data = root.objectOrNull("data") ?: return null
        if (data.idOrNull("id").isNullOrBlank() || isDriveRecordDeleted(data)) return null

        val item = parseCloudItem(data)
        if (!item.isFolder && item.sizeBytes <= 0L) {
            throw CloudException.StorageError("云盘文件记录异常（体积为 0 字节），已拦截")
        }
        val storage = data.objectOrNull("storage")
        val downloadUrl = storage?.stringOrNull("downloadUrl")?.takeIf { it.isNotBlank() }
        val spec = if (downloadUrl != null) {
            CloudDownloadSpec(
                url = downloadUrl,
                postFormMeta = null,
                expireAtMs = storage.longOrNull("expireAt"),
            )
        } else {
            resolveDownloadSpec(fileId, preferPostFallback = true)
        }
        return item to spec
    }

    override suspend fun resolveDownloadSpec(
        fileId: String,
        preferPostFallback: Boolean,
    ): CloudDownloadSpec {
        validateCloudId(fileId, "fileId")
        return downloader.resolveDownloadSpec(
            fileId = fileId,
            preferPostFallback = preferPostFallback,
            getIMiJson = { relativePath, queryParams ->
                getIMiJson(
                    pathSegments = relativePath.split('/').filter { it.isNotEmpty() },
                    queryParams = queryParams,
                )
            },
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
        val resolvedUrl = if (trimmed.startsWith("/")) {
            "${iMiBaseUrl.trimEnd('/')}$trimmed"
        } else {
            trimmed
        }
        val targetHttpUrl = resolvedUrl.toHttpUrlOrNull()
            ?: throw CloudException.InvalidParams("非法缩略图 URL", 10008)

        if (!shouldAttachMiCookies(targetHttpUrl, iMiBaseUrl)) {
            val request = Request.Builder()
                .url(targetHttpUrl)
                .get()
                .build()
            return httpClient.newCall(request).executeCancellable { response ->
                if (!response.isSuccessful) {
                    throw CloudException.ApiError(
                        response.code,
                        "下载缩略图失败 (HTTP ${response.code})",
                    )
                }
                response.body?.bytes()
                    ?: throw CloudException.ApiError(-1, "缩略图响应体为空")
            }
        }

        val initialSession = acquireSessionForRequest(allowKeepAliveCheck = true)
        val firstAttempt = performBinaryGet(targetHttpUrl, initialSession)
        if (!firstAttempt.unauthorized) {
            return validateBinaryResponse(firstAttempt, initialSession.userId, initialSession.serviceToken)
        }

        val recoveredSession = recoverAfterUnauthorized(initialSession.userId, initialSession.serviceToken)
        val retryAttempt = performBinaryGet(targetHttpUrl, recoveredSession)
        if (retryAttempt.unauthorized) {
            throw CloudException.Unauthorized()
        }
        return validateBinaryResponse(retryAttempt, recoveredSession.userId, recoveredSession.serviceToken)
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
    ): CloudUploadResult = uploader.upload(
        parentId = parentId,
        fileName = fileName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        localCreateTimeMs = localCreateTimeMs,
        localModifyTimeMs = localModifyTimeMs,
        openStream = openStream,
        precomputedSha1 = precomputedSha1,
        onProgress = onProgress,
        postIMiForm = { relativePath, params ->
            postIMiForm(
                pathSegments = relativePath.split('/').filter { it.isNotEmpty() },
                params = params,
            )
        },
    )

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
        validateCloudId(recordId, "recordId")
        if (!MiDriveNameRules.validateName(newName)) {
            throw CloudException.InvalidName("非法名称: $newName")
        }

        postIMiForm(
            pathSegments = listOf("drive", "v2", "user", "records", "rename"),
            params = mapOf(
                "id" to recordId,
                "newName" to newName,
                "channel" to "WEB",
            ),
        )
    }

    private fun isDriveTaskInProgress(status: String): Boolean =
        when (status.trim().uppercase()) {
            "RUNNING", "PENDING", "INIT", "WAITING", "PROCESSING" -> true
            else -> false
        }

    private fun isDriveTaskSuccessStatus(status: String): Boolean =
        when (status.trim().uppercase()) {
            "SUCCESS", "PARTIAL_SUCCESS", "PARTIAL_FAILED", "COMPLETED" -> true
            else -> false
        }

    override suspend fun moveToTrash(targets: List<CloudDeleteTarget>): CloudBatchOpResult {
        if (targets.isEmpty()) {
            return CloudBatchOpResult(emptyList(), emptyList())
        }

        val allSucceededIds = mutableListOf<String>()
        val allFailures = mutableListOf<CloudBatchFailure>()

        for (batch in targets.chunked(MAX_BATCH_DELETE_SIZE)) {
            val operateRecordsJson = buildJsonArray {
                for (target in batch) {
                    addJsonObject {
                        put("id", target.id)
                        put("type", target.type.wireValue)
                    }
                }
            }.toString()

            val taskResp = postIMiForm(
                pathSegments = listOf("drive", "v2", "user", "records", "filemanager"),
                params = mapOf(
                    "operateType" to "DELETE",
                    "operateRecords" to operateRecordsJson,
                ),
            )
            val taskData = taskResp.objectOrNull("data")
                ?: throw CloudException.ApiError(-1, "删除任务响应缺少 data")
            val taskId = taskData.idOrNull("taskId")?.takeIf { it.isNotBlank() }
                ?: throw CloudException.ApiError(-1, "删除任务响应缺少 taskId")
            val intervalMs = (taskData.longOrNull("interval") ?: DEFAULT_TASK_POLL_INTERVAL_MS)
                .coerceIn(MIN_TASK_POLL_INTERVAL_MS, MAX_TASK_POLL_INTERVAL_MS)

            val finalTaskData = pollFileManagerTask(taskId, intervalMs)
            val status = finalTaskData.stringOrNull("status") ?: "FAILED"
            val rawFailures = parseFailedRecords(finalTaskData)
            val rawFailuresEmpty = rawFailures.isEmpty()

            // Treat 11002 (NOT_FOUND / already deleted) as idempotent success for Drive DELETE
            val realFailures = rawFailures.filterNot { f ->
                f.errCode == 11002 && f.recordId.isNotBlank()
            }
            val hasUnattributedFailure = realFailures.any { it.recordId.isBlank() }
            val statusUpper = status.trim().uppercase()
            val statusAllowed = isDriveTaskSuccessStatus(statusUpper)
            val statusExplicitFailed = statusUpper == "FAILED"
            val partialFailedWithoutDetails = statusUpper == "PARTIAL_FAILED" && rawFailuresEmpty

            val topErrCode = realFailures.firstOrNull()?.errCode
                ?: finalTaskData.intOrNull("errCode")
                ?: -1
            val topErrMessage = realFailures.firstOrNull()?.message
                ?: finalTaskData.stringOrNull("errMessage")
                ?: finalTaskData.stringOrNull("message")
                ?: "云盘任务未返回明确成功状态 (status=$status)"

            // On FAILED status, NEVER mark any unlisted chunk item as succeeded!
            if (statusExplicitFailed && !hasUnattributedFailure && realFailures.isNotEmpty()) {
                val byId = realFailures.associateBy { it.recordId }
                for (target in batch) {
                    allFailures.add(
                        byId[target.id] ?: CloudBatchFailure(
                            recordId = target.id,
                            errCode = topErrCode,
                            message = topErrMessage,
                        ),
                    )
                }
                continue
            }

            val failWholeChunk = hasUnattributedFailure || !statusAllowed || partialFailedWithoutDetails

            if (failWholeChunk) {
                for (target in batch) {
                    allFailures.add(
                        CloudBatchFailure(
                            recordId = target.id,
                            errCode = topErrCode,
                            message = topErrMessage,
                        ),
                    )
                }
            } else {
                val failedIdSet = realFailures
                    .mapNotNull { it.recordId.takeIf(String::isNotBlank) }
                    .toSet()
                for (target in batch) {
                    if (target.id !in failedIdSet) {
                        allSucceededIds.add(target.id)
                    }
                }
                allFailures.addAll(realFailures)
            }
        }

        return CloudBatchOpResult(
            succeededIds = allSucceededIds,
            failures = allFailures,
        )
    }

    override suspend fun listTrash(cursor: String?): CloudTrashPage {
        val root = getIMiJson(
            pathSegments = listOf("drive", "user", "trash"),
            queryParams = mapOf("cursor" to cursor.orEmpty()),
        )
        val data = root.objectOrNull("data")
            ?: return CloudTrashPage(emptyList(), hasMore = false, nextCursor = null)

        val items = data.arrayOrNull("list")?.map { elem ->
            val obj = elem.jsonObject
            CloudTrashItem(
                id = obj.idOrNull("id").orEmpty(),
                name = obj.stringOrNull("name").orEmpty(),
                sizeBytes = obj.longOrNull("size") ?: 0L,
                type = CloudRecordType.fromWire(obj.stringOrNull("type")),
                extension = obj.stringOrNull("label")?.takeIf { it.isNotBlank() },
                modifyTimeMs = obj.longOrNull("modifyTime") ?: 0L,
            )
        } ?: emptyList()

        val hasMore = data.booleanOrNull("hasMore") ?: false
        val nextCursor = data.stringOrNull("cursor")?.takeIf { it.isNotBlank() }

        return CloudTrashPage(
            items = items,
            hasMore = hasMore,
            nextCursor = nextCursor,
        )
    }

    override suspend fun restoreFromTrash(trashItemId: String) {
        validateCloudId(trashItemId, "trashItemId")
        postIMiForm(
            pathSegments = listOf("drive", "user", "trash", trashItemId, "restore"),
            params = emptyMap(),
        )
    }

    override suspend fun purgeFromTrash(trashItemId: String) {
        validateCloudId(trashItemId, "trashItemId")
        postIMiForm(
            pathSegments = listOf("drive", "user", "trash", trashItemId, "purge"),
            params = emptyMap(),
        )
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
            // Xiaomi requires serviceToken in BOTH Cookie and POST form body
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
            // Single-flight guard: another concurrent request already refreshed the session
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

            // Also detect legacy JSON 401 payload even if status code wasn't 401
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
            // Never auto-retry code == -1 or code == 50005 even if retriable:true
            throw mapMiCloudError(code, json)
        }
        val legacyR = json.intOrNull("R")
        if (legacyR != null && legacyR != 0) {
            throw mapMiCloudError(legacyR, json)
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
                activeSession = updated
                notifySession = updated
            }
        }
        notifySession?.let { onSessionUpdated?.invoke(it) }
    }

    private suspend fun pollFileManagerTask(taskId: String, intervalMs: Long): JsonObject {
        var attempts = 0
        while (true) {
            val pollResp = getIMiJson(
                pathSegments = listOf("drive", "v2", "user", "records", "taskquery"),
                queryParams = mapOf("taskId" to taskId),
            )
            val data = pollResp.objectOrNull("data")
                ?: throw CloudException.ApiError(-1, "任务查询响应缺少 data (taskId=$taskId)")
            val status = data.stringOrNull("status") ?: "FAILED"
            if (!isDriveTaskInProgress(status)) {
                return data
            }
            if (++attempts >= MAX_TASK_POLL_ATTEMPTS) {
                throw CloudException.ApiError(-1, "云盘批量任务轮询超时 (taskId=$taskId)")
            }
            delay(intervalMs)
        }
    }

    private fun parseFailedRecords(taskData: JsonObject): List<CloudBatchFailure> {
        val arr = taskData.arrayOrNull("failedRecords")
            ?: taskData.arrayOrNull("failRecords")
            ?: return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            // Xiaomi failedRecords items may nest source ID under `from.id` rather than top-level `id`
            val recordId = obj.idOrNull("id")
                ?: obj.idOrNull("recordId")
                ?: obj.objectOrNull("from")?.idOrNull("id")
                ?: obj.objectOrNull("record")?.idOrNull("id")
                ?: ""
            val errCode = obj.intOrNull("errCode")
                ?: obj.intOrNull("code")
                ?: -1
            val message = obj.stringOrNull("errMessage")
                ?: obj.stringOrNull("message")
                ?: obj.stringOrNull("reason")
            CloudBatchFailure(
                recordId = recordId,
                errCode = errCode,
                message = message,
            )
        }
    }

    private fun parseCloudItem(obj: JsonObject, fallbackParentId: String = "0"): CloudItem =
        CloudItem(
            id = obj.idOrNull("id").orEmpty(),
            parentId = obj.idOrNull("parentId") ?: fallbackParentId,
            name = obj.stringOrNull("name").orEmpty(),
            type = CloudRecordType.fromWire(obj.stringOrNull("type")),
            sizeBytes = obj.longOrNull("size") ?: 0L,
            sha1 = obj.stringOrNull("sha1")?.takeIf { it.isNotBlank() },
            extension = obj.stringOrNull("label")?.takeIf { it.isNotBlank() },
            createTimeMs = obj.longOrNull("createTime") ?: 0L,
            modifyTimeMs = obj.longOrNull("modifyTime") ?: 0L,
            localCreateTimeMs = obj.longOrNull("localCreateTime"),
            localModifyTimeMs = obj.longOrNull("localModifyTime"),
            revision = obj.idOrNull("revision")?.takeIf { it.isNotBlank() },
        )

    private fun extractUsedDetailBytes(usedDetail: JsonObject?, key: String): Long {
        if (usedDetail == null) return 0L
        val element = usedDetail[key]
            ?: usedDetail.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
            ?: return 0L
        return when (element) {
            is JsonObject -> element.longOrNull("size") ?: 0L
            is JsonPrimitive -> element.longOrNull ?: element.content.toLongOrNull() ?: 0L
            else -> 0L
        }
    }

    private fun iMiCookieHeader(session: MiAuthSession): String =
        "serviceToken=${session.serviceToken}; userId=${session.userId}"
}
