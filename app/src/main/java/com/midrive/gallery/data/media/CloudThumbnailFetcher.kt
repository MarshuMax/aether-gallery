package com.midrive.gallery.data.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Size
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.key.Keyer
import coil.request.Options
import coil.size.pxOrElse
import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.gallery.domain.CloudThumbModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/**
 * Coil 2.7 custom [Fetcher] and [Keyer] for [CloudThumbModel].
 *
 * Resolution priority:
 * 1. If `localContentUri != null`:
 *    - Grid thumbnails (`!preferFullResolution`): uses Android Q+ `ContentResolver.loadThumbnail()`
 *      first for instant pre-cached hardware thumbnails, falling back to video frame / stream decoding.
 *    - Full-resolution viewer (`preferFullResolution`): opens full local stream directly.
 * 2. Otherwise (cloud-only):
 *    - Grid thumbnails (`!preferFullResolution`): uses `cloudThumbUrl` (Xiaomi Gallery 20-30 KB native
 *      thumbnail) or `cloudThumbFileId` (Xiaomi Drive `.thumbs/<sha1>.webp`) with atomic disk caching.
 *      NEVER auto-downloads full-resolution `cloudFileId` for a thumbnail!
 *    - Full-resolution viewer (`preferFullResolution`): downloads `cloudFileId` for photos (never full
 *      videos into memory) with disk caching.
 */
class CloudThumbnailFetcher(
    private val context: Context,
    private val cloudProvider: CloudStorageProvider,
    private val data: CloudThumbModel,
    private val options: Options,
    private val stripedLocks: Array<Mutex>,
    private val currentScope: () -> String?,
) : Fetcher {

    private val requestScope = currentScope()


    override suspend fun fetch(): FetchResult {
        val localUriStr = data.localContentUri
        if (!localUriStr.isNullOrBlank()) {
            return fetchLocal(Uri.parse(localUriStr))
        }
        return fetchCloud()
    }

    private suspend fun fetchLocal(uri: Uri): FetchResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val reqW = options.size.width.pxOrElse { DEFAULT_LOCAL_THUMB_PX }.coerceIn(128, 1080)
        val reqH = options.size.height.pxOrElse { DEFAULT_LOCAL_THUMB_PX }.coerceIn(128, 1080)

        // Fast path for grid/preview thumbnails on API 29+: Android MediaStore pre-cached thumbnail.
        if (!data.preferFullResolution) {
            val thumbBitmap = try {
                resolver.loadThumbnail(uri, Size(reqW, reqH), null)
            } catch (_: Throwable) {
                null
            }
            if (thumbBitmap != null) {
                return@withContext DrawableResult(
                    drawable = BitmapDrawable(context.resources, thumbBitmap),
                    isSampled = true,
                    dataSource = DataSource.DISK,
                )
            }
        }

        if (data.isVideo) {
            val bitmap = decodeLocalVideoFrame(uri, reqW, reqH)
                ?: throw IOException("Unable to decode local video thumbnail for $uri")
            return@withContext DrawableResult(
                drawable = BitmapDrawable(context.resources, bitmap),
                isSampled = true,
                dataSource = DataSource.DISK,
            )
        }

        val inputStream = resolver.openInputStream(uri)
            ?: throw IOException("Unable to open local media stream: $uri")
        val mimeType = runCatching { resolver.getType(uri) }.getOrNull()
        SourceResult(
            source = ImageSource(
                source = inputStream.source().buffer(),
                context = options.context,
            ),
            mimeType = mimeType,
            dataSource = DataSource.DISK,
        )
    }

    private fun decodeLocalVideoFrame(uri: Uri, width: Int, height: Int): Bitmap? {
        val systemThumb = try {
            context.contentResolver.loadThumbnail(uri, Size(width, height), null)
        } catch (_: Throwable) {
            null
        }
        if (systemThumb != null) {
            return systemThumb
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.getScaledFrameAtTime(
                1_000_000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                width,
                height,
            ) ?: retriever.getFrameAtTime(0L)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private suspend fun fetchCloud(): FetchResult = withContext(Dispatchers.IO) {
        val thumbUrl = data.cloudThumbUrl?.takeIf { it.isNotBlank() }
        val thumbFileId = data.cloudThumbFileId?.takeIf { it.isNotBlank() }
        val fullFileId = data.cloudFileId?.takeIf { it.isNotBlank() }

        // Thumbnail mode (or video preview where we must never download full cloud video into memory).
        if (!data.preferFullResolution || data.isVideo) {
            if (thumbUrl != null) {
                val baseKey = data.sha1?.takeIf { it.isNotBlank() }?.lowercase()
                    ?: fullFileId
                    ?: shortSha256(thumbUrl)
                return@withContext fetchWithDiskCache(
                    cacheFileName = "${sanitizeCacheKey(baseKey)}.gthumb",
                    mimeType = null,
                    download = { cloudProvider.downloadThumbnailUrl(thumbUrl) },
                )
            }

            if (thumbFileId != null) {
                val baseKey = data.sha1?.takeIf { it.isNotBlank() }?.lowercase() ?: thumbFileId
                return@withContext fetchWithDiskCache(
                    cacheFileName = "${sanitizeCacheKey(baseKey)}.webp",
                    mimeType = "image/webp",
                    download = { cloudProvider.downloadBytes(thumbFileId) },
                )
            }

            // Strictly avoid auto-downloading multi-MB full originals for grid thumbnails.
            throw IOException("No cloud thumbnail available for ${data.unifiedId}")
        }

        // Full-resolution cloud photo preview in ViewerScreen — stream directly to disk (never
        // buffer multi-10MB photos into JVM heap via downloadBytes).
        if (fullFileId != null) {
            val baseKey = data.sha1?.takeIf { it.isNotBlank() }?.lowercase() ?: fullFileId
            return@withContext fetchWithDiskCacheStream(
                cacheFileName = "${sanitizeCacheKey(baseKey)}.full",
                mimeType = null,
                downloadToFile = { tempFile -> cloudProvider.downloadFile(fullFileId, tempFile) },
            )
        }

        if (thumbUrl != null) {
            val baseKey = data.sha1?.takeIf { it.isNotBlank() }?.lowercase() ?: shortSha256(thumbUrl)
            return@withContext fetchWithDiskCache(
                cacheFileName = "${sanitizeCacheKey(baseKey)}.gthumb",
                mimeType = null,
                download = { cloudProvider.downloadThumbnailUrl(thumbUrl) },
            )
        }

        if (thumbFileId != null) {
            val baseKey = data.sha1?.takeIf { it.isNotBlank() }?.lowercase() ?: thumbFileId
            return@withContext fetchWithDiskCache(
                cacheFileName = "${sanitizeCacheKey(baseKey)}.webp",
                mimeType = "image/webp",
                download = { cloudProvider.downloadBytes(thumbFileId) },
            )
        }

        throw IOException("No cloud media source available for ${data.unifiedId}")
    }

    private suspend fun fetchWithDiskCache(
        cacheFileName: String,
        mimeType: String?,
        download: suspend () -> ByteArray,
    ): SourceResult = fetchWithDiskCacheStream(
        cacheFileName = cacheFileName,
        mimeType = mimeType,
        downloadToFile = { tempFile ->
            val bytes = download()
            if (bytes.isEmpty()) {
                throw IOException("Empty cloud media response for cacheKey=$cacheFileName")
            }
            tempFile.writeBytes(bytes)
        },
    )

    private suspend fun fetchWithDiskCacheStream(
        cacheFileName: String,
        mimeType: String?,
        downloadToFile: suspend (File) -> Unit,
    ): SourceResult {
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val scope = requestScope ?: throw IOException("请先登录")
        if (scope != currentScope()) throw IOException("会话已切换")
        val cacheFile = File(cacheDir, "${scope}_$cacheFileName")

        if (cacheFile.exists() && cacheFile.length() > 0L) {
            runCatching { cacheFile.setLastModified(System.currentTimeMillis()) }
            return SourceResult(
                source = ImageSource(
                    file = cacheFile.toOkioPath(),
                    diskCacheKey = cacheFile.name,
                ),
                mimeType = mimeType,
                dataSource = DataSource.DISK,
            )
        }

        val stripeIndex = cacheFile.name.hashCode() and (stripedLocks.size - 1)
        val fileLock = stripedLocks[stripeIndex]
        var wroteNewFile = false
        val result = fileLock.withLock {
            if (scope != currentScope()) throw IOException("会话已切换")
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                runCatching { cacheFile.setLastModified(System.currentTimeMillis()) }
                return@withLock SourceResult(
                    source = ImageSource(
                        file = cacheFile.toOkioPath(),
                        diskCacheKey = cacheFile.name,
                    ),
                    mimeType = mimeType,
                    dataSource = DataSource.DISK,
                )
            }

            val tempFile = File(cacheDir, "${cacheFile.name}.${UUID.randomUUID()}.tmp")
            try {
                downloadToFile(tempFile)
                if (scope != currentScope()) throw IOException("会话已切换")
                if (!tempFile.exists() || tempFile.length() <= 0L) {
                    throw IOException("Empty cloud media response for cacheKey=$cacheFileName")
                }
                if (!tempFile.renameTo(cacheFile)) {
                    tempFile.copyTo(cacheFile, overwrite = true)
                    tempFile.delete()
                }
            } catch (e: Exception) {
                tempFile.delete()
                throw e
            }

            wroteNewFile = true
            SourceResult(
                source = ImageSource(
                    file = cacheFile.toOkioPath(),
                    diskCacheKey = cacheFile.name,
                ),
                mimeType = mimeType,
                dataSource = DataSource.NETWORK,
            )
        }

        if (wroteNewFile && writeCounter.incrementAndGet() % LRU_EVICT_CHECK_INTERVAL == 0) {
            evictLruIfNeeded(cacheDir)
        }
        return result
    }

    private fun sanitizeCacheKey(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    class CloudThumbKeyer(private val currentScope: () -> String?) : Keyer<CloudThumbModel> {
        override fun key(data: CloudThumbModel, options: Options): String {
            val mode = if (data.preferFullResolution) "full" else "thumb"
            val localPart = data.localContentUri ?: ""
            val thumbPart = data.cloudThumbFileId ?: ""
            val thumbUrlPart = data.cloudThumbUrl?.let { shortSha256(it) }.orEmpty()
            val cloudPart = data.cloudFileId ?: ""
            val shaPart = data.sha1?.lowercase() ?: data.unifiedId
            return "midrive:${currentScope()}:$mode:${data.isVideo}:$localPart:$thumbPart:$thumbUrlPart:$cloudPart:$shaPart"
        }
    }

    class Factory(
        private val context: Context,
        private val cloudProvider: CloudStorageProvider,
        private val currentScope: () -> String?,
    ) : Fetcher.Factory<CloudThumbModel> {

        private val stripedLocks = Array(64) { Mutex() }

        override fun create(
            data: CloudThumbModel,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = CloudThumbnailFetcher(
            context = context.applicationContext,
            cloudProvider = cloudProvider,
            data = data,
            options = options,
            stripedLocks = stripedLocks,
            currentScope = currentScope,
        )
    }

    companion object {
        private const val CACHE_DIR_NAME = "cloud_thumbs"
        private const val DEFAULT_LOCAL_THUMB_PX = 480
        private const val MAX_DISK_CACHE_BYTES = 512L * 1024L * 1024L
        private const val TARGET_DISK_CACHE_BYTES = 384L * 1024L * 1024L
        private const val LRU_EVICT_CHECK_INTERVAL = 24
        private const val HEX_CHARS = "0123456789abcdef"

        private val writeCounter = java.util.concurrent.atomic.AtomicInteger(0)
        private val evictInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun shortSha256(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return buildString(32) {
                for (i in 0 until 16) {
                    val v = digest[i].toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
        }

        private fun evictLruIfNeeded(cacheDir: File) {
            if (!evictInProgress.compareAndSet(false, true)) return
            try {
                runCatching {
                    val files = cacheDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
                    var totalBytes = files.sumOf { it.length() }
                    if (totalBytes <= MAX_DISK_CACHE_BYTES) return
                    val oldestFirst = files.sortedBy { it.lastModified() }
                    for (f in oldestFirst) {
                        if (totalBytes <= TARGET_DISK_CACHE_BYTES) break
                        val len = f.length()
                        if (f.delete()) {
                            totalBytes -= len
                        }
                    }
                }
            } finally {
                evictInProgress.set(false)
            }
        }

        /**
         * Clears Aether's own `cloud_thumbs` directory ONLY. Coil's `coil_image_cache` is owned by
         * its live `DiskLruCache` journal and must be cleared via `ImageLoader.diskCache?.clear()`.
         */
        fun clearCache(context: Context): Long {
            var freed = 0L
            val dir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)
            if (!dir.isDirectory) return 0L
            dir.walkBottomUp().forEach { f ->
                if (f.isFile) {
                    val len = f.length()
                    if (f.delete()) freed += len
                }
            }
            return freed
        }
    }
}
