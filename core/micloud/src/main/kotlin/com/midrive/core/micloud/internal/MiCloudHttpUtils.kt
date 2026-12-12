package com.midrive.core.micloud.internal

import com.midrive.core.micloud.model.CloudException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException

internal object MiJson {
    const val START_PREFIX = "&&&START&&&"

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun stripStartPrefix(raw: String): String {
        val trimmed = raw.trimStart()
        return if (trimmed.startsWith(START_PREFIX)) {
            trimmed.removePrefix(START_PREFIX).trimStart()
        } else {
            trimmed
        }
    }

    fun parseObject(raw: String): JsonObject {
        val cleaned = stripStartPrefix(raw)
        if (cleaned.isEmpty()) {
            throw CloudException.ApiError(-1, "服务端返回空响应")
        }
        return try {
            json.parseToJsonElement(cleaned).jsonObject
        } catch (_: Exception) {
            throw CloudException.ApiError(-1, "解析服务端 JSON 失败")
        }
    }
}

/**
 * Extracts a string or numeric ID as a String.
 * Handles Xiaomi Drive's mixed typing where root parentId is JSON number 0 while other IDs are strings.
 */
internal fun JsonObject.idOrNull(key: String): String? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.content
}

internal fun JsonObject.stringOrNull(key: String): String? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.content
}

internal fun JsonObject.longOrNull(key: String): Long? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.longOrNull ?: prim.content.toLongOrNull()
}

internal fun JsonObject.intOrNull(key: String): Int? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.intOrNull ?: prim.content.toIntOrNull()
}

internal fun JsonObject.booleanOrNull(key: String): Boolean? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.booleanOrNull ?: prim.content.toBooleanStrictOrNull()
}

internal fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.arrayOrNull(key: String): JsonArray? = this[key] as? JsonArray

/**
 * Extracts valid (non-empty, non-expired, non-cleared) cookie name->value pairs from Set-Cookie headers.
 * Safely preserves '=' characters inside Base64 cookie values such as serviceToken.
 */
internal fun parseValidSetCookies(headers: List<String>): Map<String, String> {
    val cookies = LinkedHashMap<String, String>()
    for (header in headers) {
        val parts = header.split(';')
        if (parts.isEmpty()) continue
        val nameValue = parts[0].trim()
        val eqIdx = nameValue.indexOf('=')
        if (eqIdx <= 0) continue
        val name = nameValue.substring(0, eqIdx).trim()
        val value = nameValue.substring(eqIdx + 1).trim().removeSurrounding("\"")
        val isCleared = parts.drop(1).any { attr ->
            val trimmed = attr.trim()
            trimmed.equals("Max-Age=0", ignoreCase = true) ||
                trimmed.startsWith("Max-Age=-", ignoreCase = true)
        }
        if (!isCleared && value.isNotEmpty() && !value.equals("EXPIRED", ignoreCase = true)) {
            cookies[name] = value
        }
    }
    return cookies
}

internal fun buildUrl(baseUrl: String, relativePath: String): HttpUrl.Builder {
    val builder = baseUrl.trimEnd('/').toHttpUrl().newBuilder()
    val cleanPath = relativePath.trimStart('/')
    if (cleanPath.isNotEmpty()) {
        builder.addPathSegments(cleanPath)
    }
    return builder
}

internal fun parseSafeHttpUrl(rawUrl: String, fieldLabel: String): HttpUrl {
    val parsed = rawUrl.trim().toHttpUrlOrNull()
        ?: throw CloudException.StorageError("$fieldLabel 格式无效")
    if (!parsed.isHttps && !isLoopbackHost(parsed.host.lowercase())) {
        throw CloudException.StorageError("$fieldLabel 仅支持 HTTPS 安全协议")
    }
    return parsed
}

internal fun urlEncodeQueryValue(value: String): String =
    URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

internal fun ByteArray.toLowerHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HEX_DIGITS[v ushr 4]
        out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
    }
    return String(out)
}

/**
 * Maps a non-zero Xiaomi Cloud Drive API error code to a typed [CloudException].
 * Note: code == -1 and code == 50005 carry misleading `retriable: true` flags on Xiaomi's side
 * and must NEVER be blindly retried.
 */
internal fun mapMiCloudError(code: Int, json: JsonObject): CloudException {
    val rawMessage = json.stringOrNull("reason")?.takeIf { it.isNotBlank() }
        ?: json.stringOrNull("description")?.takeIf { it.isNotBlank() }
        ?: json.stringOrNull("message")?.takeIf { it.isNotBlank() }
        ?: "小米云接口返回错误 (code=$code)"
    val message = if (rawMessage.contains("status is not custom", ignoreCase = true)) {
        "该照片在小米云端已被移入回收站（$rawMessage），请先在手机自带小米相册「最近删除」中恢复后再下载原图"
    } else {
        rawMessage
    }
    return when (code) {
        401 -> CloudException.Unauthorized(message)
        10002 -> CloudException.InvalidName(message)
        10008, 10011, 10016 -> CloudException.InvalidParams(message, code)
        11002 -> CloudException.NotFound(message)
        11005 -> CloudException.NameConflict(message)
        50005 -> CloudException.StorageError(message, code)
        else -> CloudException.ApiError(code, message)
    }
}

private val URL_QUERY_REGEX = Regex("""(https?://[^\s)\]"',;?#]+)[?#][^\s)\]"',;]*""")

internal fun sanitizeUrlInMessage(raw: String?): String {
    if (raw.isNullOrEmpty()) return "网络请求失败"
    return URL_QUERY_REGEX.replace(raw, "$1?<redacted>")
}

internal fun validateCloudId(id: String, fieldName: String) {
    if (id.isEmpty() || id.length > 256) {
        throw CloudException.InvalidParams("$fieldName 不能为空或过长", 10016)
    }
    if (id == "." || id == ".." || id.contains("..")) {
        throw CloudException.InvalidParams("$fieldName 包含非法路径片段", 10016)
    }
    if (id.any { ch ->
            ch.isISOControl() ||
                ch.isWhitespace() ||
                ch == '/' || ch == '\\' || ch == '?' || ch == '#' || ch == '%' || ch == '&'
        }
    ) {
        throw CloudException.InvalidParams("$fieldName 包含非法字符", 10016)
    }
}

private val RETRY_BACKOFFS_MS = longArrayOf(250L, 800L, 1500L)

private fun isRetryableNetworkFailure(error: Throwable, isIdempotent: Boolean): Boolean {
    val root: Throwable = (error as? CloudException.NetworkError)?.cause ?: error
    if (root is UnknownHostException || root is ConnectException || root is NoRouteToHostException) {
        return true
    }
    if (!isIdempotent) {
        val msg = (root.message ?: error.message).orEmpty().lowercase()
        return msg.contains("software caused connection abort") ||
            msg.contains("os error 103") ||
            msg.contains("broken pipe") ||
            msg.contains("connection reset")
    }
    if (root is SocketException || root is EOFException || root is SocketTimeoutException) {
        return true
    }
    if (root is IOException || error is CloudException.NetworkError) {
        val msg = (root.message ?: error.message).orEmpty().lowercase()
        return msg.contains("software caused connection abort") ||
            msg.contains("os error 103") ||
            msg.contains("os error 104") ||
            msg.contains("connection reset") ||
            msg.contains("broken pipe") ||
            msg.contains("unexpected end of stream") ||
            msg.contains("unable to resolve host") ||
            msg.contains("no address associated with hostname")
    }
    return false
}

/**
 * Retries transient HyperOS standby / Wi-Fi-to-5G handoff network errors (DNS failures,
 * `ECONNABORTED` / `os error 103`, `ECONNRESET`, `EOFException`) with bounded backoff.
 */
internal suspend fun <T> executeWithRetry(
    maxAttempts: Int = 3,
    isIdempotent: Boolean = true,
    block: suspend (attempt: Int) -> T,
): T {
    val attempts = maxAttempts.coerceAtLeast(1)
    var lastError: Throwable? = null
    for (attempt in 0 until attempts) {
        try {
            return block(attempt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            lastError = e
            if (attempt + 1 >= attempts || !isRetryableNetworkFailure(e, isIdempotent)) {
                throw e
            }
            val delayMs = RETRY_BACKOFFS_MS.getOrElse(attempt) { 1000L }
            delay(delayMs)
        }
    }
    throw lastError ?: CloudException.NetworkError("网络请求失败")
}

/**
 * Executes an OkHttp [Call] on [Dispatchers.IO] with cooperative coroutine cancellation
 * and guaranteed [Response] closure.
 */
internal suspend fun <T> Call.executeCancellable(
    block: (Response) -> T,
): T = withContext(Dispatchers.IO) {
    val job = coroutineContext[Job]
    val handle = job?.invokeOnCompletion { cause ->
        if (cause != null) {
            runCatching { cancel() }
        }
    }
    try {
        execute().use { response ->
            block(response)
        }
    } catch (e: IOException) {
        if (isCanceled()) {
            coroutineContext.ensureActive()
        }
        throw CloudException.NetworkError(sanitizeUrlInMessage(e.message), e)
    } finally {
        handle?.dispose()
    }
}

/**
 * Executes [initialRequest] with bounded manual redirect handling and transient network retry:
 * - Never forwards `Cookie` / `Authorization` headers across cross-host or scheme-downgrade redirects.
 * - Rejects `https -> http` downgrades and non-loopback cleartext redirect targets.
 * - Refuses cross-origin redirects when a request body is attached (or on 307/308) so POST form
 *   parameters carrying `serviceToken` can never leak to third-party origins.
 */
internal suspend fun <T> okhttp3.OkHttpClient.executeWithSafeRedirects(
    initialRequest: okhttp3.Request,
    allowedCookiePredicate: (HttpUrl) -> Boolean,
    maxRedirects: Int = 5,
    block: (Response) -> T,
): T {
    val noRedirect = newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    var currentRequest = initialRequest
    var hops = 0
    while (true) {
        var redirectRequest: okhttp3.Request? = null
        val isIdempotent = currentRequest.body == null
        val result: Any? = executeWithRetry(maxAttempts = 3, isIdempotent = isIdempotent) { attempt ->
            val reqToSend = if (attempt > 0) {
                currentRequest.newBuilder().header("Connection", "close").build()
            } else {
                currentRequest
            }
            noRedirect.newCall(reqToSend).executeCancellable { response ->
                val code = response.code
                val location = response.header("Location")
                val isRedirect = code == 301 || code == 302 || code == 303 || code == 307 || code == 308
                if (isRedirect && !location.isNullOrBlank()) {
                    if (hops >= maxRedirects) {
                        throw CloudException.NetworkError("重定向次数超出安全上限 ($maxRedirects)")
                    }
                    val resolvedUrl = currentRequest.url.resolve(location)
                        ?: throw CloudException.NetworkError("非法的重定向地址")
                    if (currentRequest.url.isHttps && !resolvedUrl.isHttps) {
                        throw CloudException.NetworkError("拦截 HTTPS 降级重定向")
                    }
                    if (!resolvedUrl.isHttps && !isLoopbackHost(resolvedUrl.host.lowercase())) {
                        throw CloudException.NetworkError("拦截非安全协议重定向")
                    }
                    val trustedCookieHost = allowedCookiePredicate(resolvedUrl)
                    val preserveBody = code == 307 || code == 308
                    if (!trustedCookieHost && (preserveBody || currentRequest.body != null) &&
                        !((code == 301 || code == 302 || code == 303) && !preserveBody)
                    ) {
                        throw CloudException.NetworkError("拦截跨站表单重定向")
                    }
                    if (!trustedCookieHost && preserveBody && currentRequest.body != null) {
                        throw CloudException.NetworkError("拦截跨站 307/308 表单重定向")
                    }
                    val nextBuilder = currentRequest.newBuilder().url(resolvedUrl)
                    if (!trustedCookieHost) {
                        nextBuilder.removeHeader("Cookie")
                        nextBuilder.removeHeader("Authorization")
                    }
                    if (code == 303 || ((code == 301 || code == 302) && currentRequest.method.equals("POST", ignoreCase = true))) {
                        nextBuilder.method("GET", null)
                        nextBuilder.removeHeader("Content-Length")
                        nextBuilder.removeHeader("Content-Type")
                    }
                    redirectRequest = nextBuilder.build()
                    return@executeCancellable null
                }
                block(response)
            }
        }
        val next = redirectRequest
        if (next != null) {
            hops++
            currentRequest = next
        } else {
            @Suppress("UNCHECKED_CAST")
            return result as T
        }
    }
}

private fun isLoopbackHost(host: String): Boolean =
    host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"

/**
 * Returns true if [targetUrl] is an HTTPS Xiaomi MiCloud endpoint (`i.mi.com` or `*.i.mi.com`),
 * or matches [iMiBaseUrl] (same scheme/host/port; `http://` permitted strictly on loopback for tests).
 */
internal fun shouldAttachMiCookies(targetUrl: HttpUrl, iMiBaseUrl: String): Boolean {
    val host = targetUrl.host.lowercase()
    if (targetUrl.isHttps && (host == "i.mi.com" || host.endsWith(".i.mi.com"))) {
        return true
    }
    val baseHttpUrl = iMiBaseUrl.trimEnd('/').toHttpUrlOrNull() ?: return false
    if (!host.equals(baseHttpUrl.host, ignoreCase = true) ||
        targetUrl.port != baseHttpUrl.port ||
        targetUrl.scheme != baseHttpUrl.scheme
    ) {
        return false
    }
    return targetUrl.isHttps || (targetUrl.scheme == "http" && isLoopbackHost(host))
}

internal fun isTrustedAccountUrl(targetUrl: HttpUrl, accountBaseUrl: String): Boolean {
    val host = targetUrl.host.lowercase()
    if (targetUrl.isHttps && (host == "account.xiaomi.com" || host.endsWith(".account.xiaomi.com"))) {
        return true
    }
    val baseHttpUrl = accountBaseUrl.trimEnd('/').toHttpUrlOrNull() ?: return false
    if (!host.equals(baseHttpUrl.host, ignoreCase = true) ||
        targetUrl.port != baseHttpUrl.port ||
        targetUrl.scheme != baseHttpUrl.scheme
    ) {
        return false
    }
    return targetUrl.isHttps || (targetUrl.scheme == "http" && isLoopbackHost(host))
}

/**
 * Interprets Xiaomi Cloud `e2eeStatus` values: anything other than absent, blank,
 * `"close"`, `"closed"`, `"false"`, `"off"`, or `"disabled"` indicates E2EE is enabled.
 */
internal fun isE2eeStatusEnabled(status: String?): Boolean {
    val trimmed = status?.trim()
    if (trimmed.isNullOrEmpty()) return false
    return !trimmed.equals("close", ignoreCase = true) &&
        !trimmed.equals("closed", ignoreCase = true) &&
        !trimmed.equals("false", ignoreCase = true) &&
        !trimmed.equals("off", ignoreCase = true) &&
        !trimmed.equals("disabled", ignoreCase = true)
}

/**
 * Extracts used storage bytes for a category key (e.g. `"Drive"`, `"GalleryImage"`, `"Gallery"`)
 * from `/status/alldetail`'s `data.usedDetail` object.
 */
internal fun extractUsedDetailBytes(usedDetail: JsonObject?, key: String): Long {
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
