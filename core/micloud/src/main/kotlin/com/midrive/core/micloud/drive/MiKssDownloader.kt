package com.midrive.core.micloud.drive

import com.midrive.core.micloud.internal.MiJson
import com.midrive.core.micloud.internal.arrayOrNull
import com.midrive.core.micloud.internal.executeCancellable
import com.midrive.core.micloud.internal.executeWithRetry
import com.midrive.core.micloud.internal.longOrNull
import com.midrive.core.micloud.internal.objectOrNull
import com.midrive.core.micloud.internal.parseSafeHttpUrl
import com.midrive.core.micloud.internal.stringOrNull
import com.midrive.core.micloud.model.CloudDownloadSpec
import com.midrive.core.micloud.model.CloudItem
import com.midrive.core.micloud.model.CloudUploadResult
import com.midrive.core.micloud.model.CloudException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Implements Xiaomi Cloud Drive downloads per live-verified API spec §4:
 * - Fast 2-step GET: `GET /drive/v2/user/files/<id>` -> `data.storage.downloadUrl`
 * - 3-step POST fallback: `GET /drive/v2/user/files/download?ids=["<id>"]&jsonpCallback=miCb`
 *   -> strip `miCb(...)` on `GET jsonpUrl` -> `CloudDownloadSpec(url, postFormMeta = meta)`
 * - Streaming to [File] or [ByteArray] with optional HTTP `Range` and progress callbacks.
 */
class MiKssDownloader(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {

    private companion object {
        const val JSONP_CALLBACK_NAME = "miCb"
        const val STREAM_BUFFER_SIZE = 64 * 1024
    }

    /**
     * Resolves a [CloudDownloadSpec] for [fileId] using fast 2-step GET by default,
     * or 3-step JSONP + POST `meta` fallback when [preferPostFallback] is true or
     * when `storage.downloadUrl` is unavailable.
     */
    suspend fun resolveDownloadSpec(
        fileId: String,
        preferPostFallback: Boolean = false,
        getIMiJson: suspend (relativePath: String, queryParams: Map<String, String>) -> JsonObject,
    ): CloudDownloadSpec {
        if (fileId.isBlank()) {
            throw CloudException.InvalidParams("fileId 不能为空", 10016)
        }

        if (!preferPostFallback) {
            val detailJson = getIMiJson("drive/v2/user/files/$fileId", emptyMap())
            val data = detailJson.objectOrNull("data")
            val storage = data?.objectOrNull("storage")
            val downloadUrl = storage?.stringOrNull("downloadUrl")?.takeIf { it.isNotBlank() }
            if (downloadUrl != null) {
                return CloudDownloadSpec(
                    url = downloadUrl,
                    postFormMeta = null,
                    expireAtMs = storage.longOrNull("expireAt"),
                )
            }
        }

        return resolvePostFallbackSpec(fileId, getIMiJson)
    }

    /**
     * Resolves the 3-step web POST `meta` download spec (spec §4 / api-notes §5.1).
     */
    suspend fun resolvePostFallbackSpec(
        fileId: String,
        getIMiJson: suspend (relativePath: String, queryParams: Map<String, String>) -> JsonObject,
    ): CloudDownloadSpec {
        val idsJson = buildJsonArray { add(fileId) }.toString()
        val downloadResp = getIMiJson(
            "drive/v2/user/files/download",
            mapOf(
                "ids" to idsJson,
                "jsonpCallback" to JSONP_CALLBACK_NAME,
            ),
        )

        val data = downloadResp.objectOrNull("data")
        val downLoads = data?.arrayOrNull("downLoads") ?: data?.arrayOrNull("downloads")
        val firstEntry = downLoads?.firstOrNull()?.jsonObject
            ?: throw CloudException.NotFound("未找到文件下载信息: $fileId")

        val jsonpUrl = firstEntry.stringOrNull("jsonpUrl")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("下载响应缺少 jsonpUrl")
        val expireAtMs = firstEntry.longOrNull("expireAt")

        val safeJsonpUrl = parseSafeHttpUrl(jsonpUrl, "JSONP 下载地址")

        // Step 2: GET jsonpUrl (no i.mi.com cookie)
        val rawJsonp = executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val reqBuilder = Request.Builder()
                .url(safeJsonpUrl)
                .get()
            if (attempt > 0) reqBuilder.header("Connection", "close")
            httpClient.newCall(reqBuilder.build()).executeCancellable { response ->
                if (!response.isSuccessful) {
                    throw CloudException.StorageError(
                        "获取 JSONP 下载地址失败 (HTTP ${response.code})",
                        response.code,
                    )
                }
                response.body?.string().orEmpty()
            }
        }

        val unwrapped = stripJsonp(rawJsonp)
        val payload = MiJson.parseObject(unwrapped)
        val downloadUrl = payload.stringOrNull("url")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("JSONP 响应缺少 url")
        parseSafeHttpUrl(downloadUrl, "JSONP 文件下载 URL")
        val meta = payload.stringOrNull("meta")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("JSONP 响应缺少 meta")

        return CloudDownloadSpec(
            url = downloadUrl,
            postFormMeta = meta,
            expireAtMs = expireAtMs,
        )
    }

    /** Upload receipts may echo client metadata, including for rapid uploads. Read the actual object. */
    suspend fun verifyUpload(
        receipt: CloudUploadResult,
        expectedBytes: Long,
        expectedSha1: String,
        getDetail: suspend (String) -> Pair<CloudItem, CloudDownloadSpec>?,
    ): Boolean {
        if (receipt.fileId.isBlank() || expectedBytes <= 0 || receipt.sizeBytes != expectedBytes ||
            !receipt.sha1.equals(expectedSha1, ignoreCase = true) ||
            !Regex("[a-fA-F0-9]{40}").matches(expectedSha1)
        ) return false
        return verifyRemoteCopy(receipt.fileId, expectedBytes, expectedSha1, getDetail)
    }

    suspend fun verifyRemoteCopy(
        fileId: String,
        expectedBytes: Long,
        expectedSha1: String,
        getDetail: suspend (String) -> Pair<CloudItem, CloudDownloadSpec>?,
    ): Boolean {
        val (remote, spec) = getDetail(fileId) ?: return false
        if (remote.id != fileId || remote.isFolder || remote.sizeBytes != expectedBytes ||
            spec.url.isBlank() ||
            (!remote.sha1.isNullOrBlank() && !remote.sha1.equals(expectedSha1, ignoreCase = true))
        ) return false
        return verifyOriginal(spec, expectedBytes, expectedSha1)
    }

    /** Hash the complete CDN response without writing a second original to local storage. */
    suspend fun verifyOriginal(
        spec: CloudDownloadSpec,
        expectedBytes: Long,
        expectedSha1: String,
        cancelled: () -> Boolean = { false },
    ): Boolean {
        if (expectedBytes <= 0L || !Regex("[a-fA-F0-9]{40}").matches(expectedSha1) || cancelled()) {
            return false
        }
        val jobContext = currentCoroutineContext()
        val request = buildStorageDownloadRequest(spec, rangeHeader = null)
        return httpClient.newCall(request).executeCancellable { response ->
            if (response.code != 200 || response.header("Content-Range") != null) {
                return@executeCancellable false
            }
            val body = response.body ?: return@executeCancellable false
            val length = body.contentLength()
            if (length >= 0L && length != expectedBytes) return@executeCancellable false
            val digest = MessageDigest.getInstance("SHA-1")
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            var total = 0L
            val input = body.byteStream()
            while (true) {
                jobContext.ensureActive()
                if (cancelled()) return@executeCancellable false
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > expectedBytes) return@executeCancellable false
                digest.update(buffer, 0, count)
            }
            total == expectedBytes && !cancelled() &&
                digest.digest().joinToString("") { "%02x".format(it) }.equals(expectedSha1, ignoreCase = true)
        }
    }

    /**
     * Streams content from [spec] (GET or POST form `meta=...`) into [destFile] with progress reporting.
     */
    suspend fun downloadToFile(
        spec: CloudDownloadSpec,
        destFile: File,
        rangeHeader: String? = null,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ) {
        executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val request = buildStorageDownloadRequest(spec, rangeHeader, forceFreshConn = attempt > 0)
            httpClient.newCall(request).executeCancellable { response ->
                if (!response.isSuccessful) {
                    throw CloudException.StorageError(
                        "文件下载失败 (HTTP ${response.code})",
                        response.code,
                    )
                }
                val body = response.body
                    ?: throw CloudException.StorageError("下载响应体为空")
                val totalBytes = body.contentLength()
                destFile.parentFile?.mkdirs()

                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                var downloaded = 0L
                body.byteStream().use { input ->
                    BufferedOutputStream(FileOutputStream(destFile), STREAM_BUFFER_SIZE).use { output ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0) continue
                            output.write(buffer, 0, n)
                            downloaded += n
                            onProgress?.invoke(downloaded, totalBytes)
                        }
                        output.flush()
                    }
                }
            }
        }
    }

    /**
     * Downloads full bytes from [spec] (GET or POST form `meta=...`) into memory.
     * Intended for small payloads such as WebP thumbnails.
     */
    suspend fun downloadToBytes(
        spec: CloudDownloadSpec,
        rangeHeader: String? = null,
    ): ByteArray {
        return executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val request = buildStorageDownloadRequest(spec, rangeHeader, forceFreshConn = attempt > 0)
            httpClient.newCall(request).executeCancellable { response ->
                if (!response.isSuccessful) {
                    throw CloudException.StorageError(
                        "文件下载失败 (HTTP ${response.code})",
                        response.code,
                    )
                }
                val body = response.body
                    ?: throw CloudException.StorageError("下载响应体为空")
                body.bytes()
            }
        }
    }

    /**
     * Strips JSONP callback wrapper such as `miCb({...})` or `miCb({...});` to yield raw JSON.
     */
    internal fun stripJsonp(raw: String): String {
        val trimmed = raw.trim().removeSuffix(";").trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            return trimmed
        }
        val openIdx = trimmed.indexOf('(')
        val closeIdx = trimmed.lastIndexOf(')')
        if (openIdx <= 0 || closeIdx <= openIdx) {
            throw CloudException.StorageError("无法解析 JSONP 下载响应格式")
        }
        return trimmed.substring(openIdx + 1, closeIdx).trim()
    }

    private fun buildStorageDownloadRequest(
        spec: CloudDownloadSpec,
        rangeHeader: String?,
        forceFreshConn: Boolean = false,
    ): Request {
        // Storage CDN URLs are pre-signed and must NOT receive i.mi.com cookies
        val safeUrl = parseSafeHttpUrl(spec.url, "云端下载 URL")
        val builder = Request.Builder().url(safeUrl)
        if (forceFreshConn) {
            builder.header("Connection", "close")
        }
        if (!rangeHeader.isNullOrBlank()) {
            builder.header("Range", rangeHeader)
        }
        if (spec.usesPostBody) {
            val formBody = FormBody.Builder(Charsets.UTF_8)
                .add("meta", spec.postFormMeta!!)
                .build()
            builder.post(formBody)
        } else {
            builder.get()
        }
        return builder.build()
    }
}
