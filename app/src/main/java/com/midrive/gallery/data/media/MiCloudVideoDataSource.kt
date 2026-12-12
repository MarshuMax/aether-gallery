package com.midrive.gallery.data.media

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.model.CloudDownloadSpec
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Media3 [BaseDataSource] handling `micloud://file/<cloudFileId>` URIs for streaming Xiaomi Cloud
 * Drive videos with HTTP Range (206) support, both GET and POST `meta` download specs, and
 * automatic single URL re-resolution when a CDN token expires (401/403/410) mid-playback.
 *
 * Non-`micloud://` URIs (`content://`, `file://`, `http(s)://`) are transparently delegated
 * to Media3's [DefaultDataSource.Factory].
 */
@OptIn(UnstableApi::class)
class MiCloudVideoDataSource(
    private val cloudProvider: CloudStorageProvider,
    private val okHttpClient: OkHttpClient,
    private val fallbackFactory: DataSource.Factory,
    private val specCache: ConcurrentHashMap<String, CachedDownloadSpec>,
) : BaseDataSource(/* isNetwork = */ true) {

    data class CachedDownloadSpec(
        val spec: CloudDownloadSpec,
        val cachedAtMs: Long,
    ) {
        fun isFresh(nowMs: Long = System.currentTimeMillis()): Boolean {
            val expireAt = spec.expireAtMs
            if (expireAt != null && expireAt > 0L) {
                return nowMs < (expireAt - EXPIRE_SAFETY_MARGIN_MS)
            }
            return (nowMs - cachedAtMs) < DEFAULT_SPEC_TTL_MS
        }
    }

    private var activeDelegate: DataSource? = null
    private var openedUri: Uri? = null
    private var activeCall: Call? = null
    private var activeResponse: Response? = null
    private var inputStream: InputStream? = null
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        if (!SCHEME.equals(dataSpec.uri.scheme, ignoreCase = true)) {
            transferInitializing(dataSpec)
            val delegate = fallbackFactory.createDataSource()
            activeDelegate = delegate
            val length = delegate.open(dataSpec)
            opened = true
            transferStarted(dataSpec)
            return length
        }

        val cloudFileId = extractCloudFileId(dataSpec.uri)
            ?: throw IOException("Invalid micloud video URI")

        transferInitializing(dataSpec)

        if (dataSpec.length == 0L) {
            bytesRemaining = 0L
            opened = true
            transferStarted(dataSpec)
            return 0L
        }

        var spec = getOrResolveSpec(cloudFileId, forceRefresh = false)
        var response = executeRangeRequest(spec, dataSpec)

        // Automatically re-resolve the signed CDN URL once on 401/403/410 mid-playback.
        if (response.code == 401 || response.code == 403 || response.code == 410) {
            response.close()
            specCache.remove(cloudFileId)
            spec = getOrResolveSpec(cloudFileId, forceRefresh = true)
            response = executeRangeRequest(spec, dataSpec)
        }

        if (response.code == 416) {
            response.close()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }

        if (!response.isSuccessful) {
            val code = response.code
            val msg = response.message
            response.close()
            throw IOException("Cloud video HTTP error $code ($msg) for fileId=$cloudFileId")
        }

        val body = response.body ?: run {
            response.close()
            throw IOException("Empty response body for cloud video fileId=$cloudFileId")
        }

        val stream = body.byteStream()
        activeResponse = response
        inputStream = stream

        val contentLength = body.contentLength()
        val isPartial = response.code == 206

        // If server returned 200 OK instead of 206 Partial Content for a non-zero seek offset, skip ahead.
        if (!isPartial && dataSpec.position > 0L) {
            try {
                skipFully(stream, dataSpec.position)
            } catch (e: IOException) {
                closeQuietly()
                throw e
            }
        }

        val availableBytes: Long = when {
            isPartial && contentLength >= 0L -> contentLength
            !isPartial && contentLength >= 0L -> (contentLength - dataSpec.position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }

        bytesRemaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() && availableBytes != C.LENGTH_UNSET.toLong() ->
                min(dataSpec.length, availableBytes)
            dataSpec.length != C.LENGTH_UNSET.toLong() ->
                dataSpec.length
            else ->
                availableBytes
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0

        val delegate = activeDelegate
        if (delegate != null) {
            val read = delegate.read(buffer, offset, length)
            if (read > 0) {
                bytesTransferred(read)
            }
            return read
        }

        if (bytesRemaining == 0L) {
            return C.RESULT_END_OF_INPUT
        }

        val stream = inputStream ?: return C.RESULT_END_OF_INPUT
        val bytesToRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            min(length.toLong(), bytesRemaining).toInt()
        }

        val read = stream.read(buffer, offset, bytesToRead)
        if (read == -1) {
            return C.RESULT_END_OF_INPUT
        }

        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= read
        }
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = activeDelegate?.uri ?: openedUri

    override fun getResponseHeaders(): Map<String, List<String>> {
        val delegate = activeDelegate
        if (delegate != null) {
            return delegate.responseHeaders
        }
        return activeResponse?.headers?.toMultimap() ?: emptyMap()
    }

    override fun close() {
        val wasOpened = opened
        opened = false

        val delegate = activeDelegate
        activeDelegate = null
        if (delegate != null) {
            try {
                delegate.close()
            } finally {
                openedUri = null
                if (wasOpened) {
                    transferEnded()
                }
            }
            return
        }

        closeQuietly()
        openedUri = null
        if (wasOpened) {
            transferEnded()
        }
    }

    private fun getOrResolveSpec(
        cloudFileId: String,
        forceRefresh: Boolean,
    ): CloudDownloadSpec {
        if (!forceRefresh) {
            val cached = specCache[cloudFileId]
            if (cached != null && cached.isFresh()) {
                return cached.spec
            }
        }
        val resolved = try {
            runBlocking {
                cloudProvider.resolveDownloadSpec(cloudFileId)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Cloud video download spec resolution interrupted").apply { initCause(e) }
        } catch (e: Exception) {
            val safeReason = sanitizeErrorMessage(e.message)
            throw IOException("Failed to resolve cloud download spec for $cloudFileId: $safeReason", e)
        }
        if (specCache.size >= MAX_SPEC_CACHE_ENTRIES) {
            pruneSpecCache()
        }
        specCache[cloudFileId] = CachedDownloadSpec(
            spec = resolved,
            cachedAtMs = System.currentTimeMillis(),
        )
        return resolved
    }

    private fun pruneSpecCache() {
        val now = System.currentTimeMillis()
        val iter = specCache.entries.iterator()
        while (iter.hasNext()) {
            if (!iter.next().value.isFresh(now)) {
                iter.remove()
            }
        }
        if (specCache.size >= MAX_SPEC_CACHE_ENTRIES) {
            val oldestKeys = specCache.entries
                .sortedBy { it.value.cachedAtMs }
                .take((specCache.size - MAX_SPEC_CACHE_ENTRIES) + 8)
                .map { it.key }
            for (k in oldestKeys) {
                specCache.remove(k)
            }
        }
    }

    private fun sanitizeErrorMessage(raw: String?): String {
        if (raw.isNullOrBlank()) return "unknown error"
        return raw.replace(Regex("https?://[^\\s]+"), "<redacted-url>").take(180)
    }

    private fun executeRangeRequest(spec: CloudDownloadSpec, dataSpec: DataSpec): Response {
        val reqBuilder = Request.Builder()
            .url(spec.url)
            .header("Accept-Encoding", "identity")

        val rangeHeader = buildRangeHeader(dataSpec.position, dataSpec.length)
        if (rangeHeader != null) {
            reqBuilder.header("Range", rangeHeader)
        }

        if (spec.usesPostBody) {
            val formBody = FormBody.Builder()
                .add("meta", spec.postFormMeta.orEmpty())
                .build()
            reqBuilder.post(formBody)
        } else {
            reqBuilder.get()
        }

        val call = okHttpClient.newCall(reqBuilder.build())
        activeCall = call
        return call.execute()
    }

    private fun buildRangeHeader(position: Long, length: Long): String? {
        if (position == 0L && length == C.LENGTH_UNSET.toLong()) {
            return null
        }
        return if (length != C.LENGTH_UNSET.toLong()) {
            val endInclusive = position + length - 1L
            "bytes=$position-$endInclusive"
        } else {
            "bytes=$position-"
        }
    }

    private fun skipFully(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val skipBuffer = ByteArray(SKIP_BUFFER_SIZE)
        while (remaining > 0L) {
            val toRead = min(remaining, skipBuffer.size.toLong()).toInt()
            val read = stream.read(skipBuffer, 0, toRead)
            if (read == -1) {
                throw EOFException("Unexpected EOF while skipping $bytesToSkip bytes")
            }
            remaining -= read
        }
    }

    private fun closeQuietly() {
        runCatching { inputStream?.close() }
        inputStream = null
        runCatching { activeResponse?.close() }
        activeResponse = null
        runCatching { activeCall?.cancel() }
        activeCall = null
        bytesRemaining = C.LENGTH_UNSET.toLong()
    }

    class Factory(
        context: Context,
        private val cloudProvider: CloudStorageProvider,
        private val okHttpClient: OkHttpClient,
    ) : DataSource.Factory {

        private val fallbackFactory: DataSource.Factory = DefaultDataSource.Factory(
            context.applicationContext,
            OkHttpDataSource.Factory(okHttpClient),
        )
        private val specCache = ConcurrentHashMap<String, CachedDownloadSpec>()

        override fun createDataSource(): DataSource = MiCloudVideoDataSource(
            cloudProvider = cloudProvider,
            okHttpClient = okHttpClient,
            fallbackFactory = fallbackFactory,
            specCache = specCache,
        )
    }

    companion object {
        const val SCHEME = "micloud"
        const val HOST_FILE = "file"

        private const val SKIP_BUFFER_SIZE = 16 * 1024
        private const val DEFAULT_SPEC_TTL_MS = 8L * 60L * 1000L
        private const val EXPIRE_SAFETY_MARGIN_MS = 30L * 1000L
        private const val MAX_SPEC_CACHE_ENTRIES = 64

        fun buildCloudVideoUri(cloudFileId: String): Uri =
            Uri.Builder()
                .scheme(SCHEME)
                .authority(HOST_FILE)
                .appendPath(cloudFileId)
                .build()

        fun extractCloudFileId(uri: Uri): String? {
            if (!SCHEME.equals(uri.scheme, ignoreCase = true)) return null
            return if (HOST_FILE.equals(uri.host, ignoreCase = true)) {
                uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
            } else {
                uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: uri.host?.takeIf { it.isNotBlank() }
            }
        }
    }
}
