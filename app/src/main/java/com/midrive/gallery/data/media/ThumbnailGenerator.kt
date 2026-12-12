package com.midrive.gallery.data.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Generates compact ~25-40 KiB WebP thumbnails (max edge 480 px) from local photos or videos
 * to upload into `/<backupRoot>/.thumbs/<sha1>.webp` on Xiaomi Cloud Drive.
 */
class ThumbnailGenerator(
    private val context: Context,
) {
    private val contentResolver = context.applicationContext.contentResolver

    suspend fun generateWebpThumbnail(
        uri: Uri,
        isVideo: Boolean,
        maxDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val rawBitmap = if (isVideo) {
            decodeVideoFrame(uri, maxDimensionPx)
        } else {
            decodeOrientedPhotoBitmap(uri, maxDimensionPx)
        } ?: return@withContext null

        val scaledBitmap = scaleDownIfNeeded(rawBitmap, maxDimensionPx)
        try {
            compressToTargetWebp(scaledBitmap)
        } finally {
            if (scaledBitmap !== rawBitmap) {
                rawBitmap.recycle()
            }
            scaledBitmap.recycle()
        }
    }

    private fun decodeOrientedPhotoBitmap(uri: Uri, maxDimensionPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val gotBounds = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
                true
            } ?: false
        }.getOrDefault(false)

        if (!gotBounds || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }

        val sampleSize = calculateInSampleSize(
            srcWidth = bounds.outWidth,
            srcHeight = bounds.outHeight,
            maxDimensionPx = maxDimensionPx,
        )

        val decoded = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull() ?: return null

        val orientation = readExifOrientation(uri)
        return applyExifOrientation(decoded, orientation)
    }

    private fun decodeVideoFrame(uri: Uri, maxDimensionPx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val frame = retriever.getScaledFrameAtTime(
                VIDEO_FRAME_TIME_US,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                maxDimensionPx,
                maxDimensionPx,
            ) ?: retriever.getScaledFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                maxDimensionPx,
                maxDimensionPx,
            ) ?: retriever.getFrameAtTime(0L)
            frame
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readExifOrientation(uri: Uri): Int = runCatching {
        contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return try {
            val transformed = Bitmap.createBitmap(
                bitmap,
                0,
                0,
                bitmap.width,
                bitmap.height,
                matrix,
                true,
            )
            if (transformed !== bitmap) {
                bitmap.recycle()
            }
            transformed
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxDimensionPx: Int): Bitmap {
        val maxSide = max(bitmap.width, bitmap.height)
        if (maxSide <= maxDimensionPx) return bitmap
        val ratio = maxDimensionPx.toFloat() / maxSide.toFloat()
        val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    private fun compressToTargetWebp(bitmap: Bitmap): ByteArray {
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

        val firstPass = compress(bitmap, format, INITIAL_WEBP_QUALITY)
        if (firstPass.size <= TARGET_MAX_THUMB_BYTES) {
            return firstPass
        }
        val secondPass = compress(bitmap, format, MEDIUM_WEBP_QUALITY)
        if (secondPass.size <= TARGET_HARD_CAP_BYTES) {
            return secondPass
        }
        return compress(bitmap, format, LOW_WEBP_QUALITY)
    }

    private fun compress(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(32 * 1024)
        bitmap.compress(format, quality, out)
        return out.toByteArray()
    }

    private fun calculateInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        maxDimensionPx: Int,
    ): Int {
        var inSampleSize = 1
        var halfW = srcWidth / 2
        var halfH = srcHeight / 2
        while (max(halfW, halfH) / inSampleSize >= maxDimensionPx) {
            inSampleSize *= 2
        }
        return inSampleSize.coerceAtLeast(1)
    }

    companion object {
        const val DEFAULT_MAX_DIMENSION_PX = 480
        private const val VIDEO_FRAME_TIME_US = 1_000_000L
        private const val INITIAL_WEBP_QUALITY = 76
        private const val MEDIUM_WEBP_QUALITY = 60
        private const val LOW_WEBP_QUALITY = 48
        private const val TARGET_MAX_THUMB_BYTES = 45 * 1024
        private const val TARGET_HARD_CAP_BYTES = 64 * 1024
    }
}
