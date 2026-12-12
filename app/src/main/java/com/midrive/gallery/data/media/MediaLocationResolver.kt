package com.midrive.gallery.data.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.midrive.gallery.domain.DayLocationResolverApi
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.UnifiedMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lightweight, zero-DB-migration on-demand GPS EXIF & reverse-geocoding resolver for timeline
 * date headers (`5月26日 | 北京市, 顺义区`) and the HyperOS right-edge timeline scrubber capsule.
 *
 * Design guarantees:
 * - Zero overhead during full library scans: resolves ONLY visible or scrubbed days lazily.
 * - Preserves Room schema `version = 4` (no database migration needed for overwrite installs).
 * - Avoids Android Scoped Storage GPS redaction when `MANAGE_EXTERNAL_STORAGE` is granted even
 *   without `ACCESS_MEDIA_LOCATION`, matching Aether's GPS-safe hashing/upload strategy.
 * - Persistent 0.01° (~1.1 km) coordinate cell cache in SharedPreferences + in-memory negative
 *   cache so screenshot-only days are never re-read repeatedly.
 */
class MediaLocationResolver(
    context: Context,
) : DayLocationResolverApi {

    private val appContext = context.applicationContext
    private val contentResolver = appContext.contentResolver
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lookupSemaphore = Semaphore(MAX_CONCURRENT_LOOKUPS)

    private val cellCache = ConcurrentHashMap<String, String>()
    private val dayAttemptSignatures = ConcurrentHashMap<Int, Int>()
    private val geocodeRetryAfterMs = ConcurrentHashMap<Int, Long>()
    private val inFlightDays = ConcurrentHashMap.newKeySet<Int>()

    private val _locationsByDay = MutableStateFlow<Map<Int, String>>(emptyMap())
    override val locationsByDay: StateFlow<Map<Int, String>> = _locationsByDay.asStateFlow()

    init {
        runCatching {
            prefs.all.forEach { (k, v) ->
                val label = v as? String
                if (!label.isNullOrBlank()) {
                    cellCache[k] = label
                }
            }
        }
    }

    override fun getCachedLocation(dayBucket: Int): String? =
        _locationsByDay.value[dayBucket]?.takeIf { it.isNotBlank() }

    override fun requestLocationForDay(dayBucket: Int, items: List<UnifiedMediaItem>) {
        if (dayBucket <= 0 || items.isEmpty()) return
        if (!_locationsByDay.value[dayBucket].isNullOrBlank()) return

        val candidates = selectLocationCandidates(items)
        if (candidates.isEmpty()) return

        val signature = computeCandidateSignature(candidates)
        if (dayAttemptSignatures[dayBucket] == signature) return
        val retryAfter = geocodeRetryAfterMs[dayBucket]
        if (retryAfter != null && System.currentTimeMillis() < retryAfter) return
        if (!inFlightDays.add(dayBucket)) return

        scope.launch {
            try {
                lookupSemaphore.withPermit {
                    val latLon = candidates.firstNotNullOfOrNull { candidate ->
                        extractLatLon(candidate)
                    }
                    if (latLon == null) {
                        dayAttemptSignatures[dayBucket] = signature
                        geocodeRetryAfterMs.remove(dayBucket)
                        return@withPermit
                    }

                    val place = resolvePlaceLabel(latLon.first, latLon.second)
                    if (!place.isNullOrBlank()) {
                        dayAttemptSignatures[dayBucket] = signature
                        geocodeRetryAfterMs.remove(dayBucket)
                        _locationsByDay.update { cur ->
                            if (cur[dayBucket] == place) cur else cur + (dayBucket to place)
                        }
                    } else {
                        // Transient offline/Geocoder failure: allow retry after cooldown instead of
                        // permanently hiding location for the whole session.
                        geocodeRetryAfterMs[dayBucket] = System.currentTimeMillis() + GEOCODER_RETRY_COOLDOWN_MS
                    }
                }
            } catch (_: Throwable) {
                // Best-effort UI enrichment; never crash or surface errors to user.
            } finally {
                inFlightDays.remove(dayBucket)
            }
        }
    }

    private fun extractLatLon(item: UnifiedMediaItem): Pair<Double, Double>? {
        val uriStr = item.localContentUri?.takeIf { it.isNotBlank() } ?: return null
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return null
        return if (item.mediaKind == MediaKind.VIDEO) {
            extractVideoLatLon(uri)
        } else {
            extractPhotoExifLatLon(uri)
        }
    }

    private fun extractPhotoExifLatLon(uri: Uri): Pair<Double, Double>? {
        val hasMediaLocation = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

        // 1. Prefer setRequireOriginal when ACCESS_MEDIA_LOCATION is granted.
        if (hasMediaLocation) {
            val origLatLon = runCatching {
                val origUri = MediaStore.setRequireOriginal(uri)
                contentResolver.openInputStream(origUri)?.use { stream ->
                    readExifLatLon(ExifInterface(stream))
                }
            }.getOrNull()
            if (origLatLon != null) return origLatLon
        }

        // 2. If MANAGE_EXTERNAL_STORAGE is granted, read disk file directly so Android FUSE never
        //    zeroes out GPS EXIF tags when ACCESS_MEDIA_LOCATION was not separately granted.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            val diskPath = LocalSlimmer.queryMediaStorePath(appContext, uri)
            if (!diskPath.isNullOrBlank()) {
                val diskFile = File(diskPath)
                if (diskFile.exists() && diskFile.isFile && diskFile.canRead()) {
                    val diskLatLon = runCatching {
                        FileInputStream(diskFile).use { stream ->
                            readExifLatLon(ExifInterface(stream))
                        }
                    }.getOrNull()
                    if (diskLatLon != null) return diskLatLon
                }
            }
        }

        // 3. Fallback standard stream.
        return runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                readExifLatLon(ExifInterface(stream))
            }
        }.getOrNull()
    }

    private fun readExifLatLon(exif: ExifInterface): Pair<Double, Double>? {
        val coords = exif.latLong ?: return null
        if (coords.size < 2) return null
        return sanitizeLatLon(coords[0], coords[1])
    }

    private fun extractVideoLatLon(uri: Uri): Pair<Double, Double>? {
        val retriever = MediaMetadataRetriever()
        return try {
            val hasMediaLocation = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_MEDIA_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            var dataSourceSet = false
            if (hasMediaLocation) {
                val origUri = runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
                dataSourceSet = runCatching { retriever.setDataSource(appContext, origUri) }.isSuccess
            }
            if (!dataSourceSet && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                val diskPath = LocalSlimmer.queryMediaStorePath(appContext, uri)
                if (!diskPath.isNullOrBlank() && File(diskPath).let { it.exists() && it.isFile && it.canRead() }) {
                    dataSourceSet = runCatching { retriever.setDataSource(diskPath) }.isSuccess
                }
            }
            if (!dataSourceSet) {
                retriever.setDataSource(appContext, uri)
            }
            val raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)
            parseIso6709Location(raw)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private suspend fun resolvePlaceLabel(lat: Double, lon: Double): String? {
        val cellKey = quantizeGeoCell(lat, lon)
        cellCache[cellKey]?.let { cached ->
            return cached.takeIf { it.isNotBlank() }
        }

        if (!Geocoder.isPresent()) {
            return null
        }

        val address = reverseGeocodeAddress(lat, lon) ?: return null
        val formatted = formatChinesePlaceName(
            adminArea = address.adminArea,
            locality = address.locality,
            subLocality = address.subLocality,
            subAdminArea = address.subAdminArea,
            featureName = address.featureName,
        ) ?: return null

        cellCache[cellKey] = formatted
        persistCellCacheEntry(cellKey, formatted)
        return formatted
    }

    private suspend fun reverseGeocodeAddress(lat: Double, lon: Double): Address? {
        val geocoder = runCatching { Geocoder(appContext, Locale.CHINA) }.getOrNull() ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            withTimeoutOrNull(GEOCODER_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    try {
                        geocoder.getFromLocation(
                            lat,
                            lon,
                            1,
                            object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: MutableList<Address>) {
                                    if (cont.isActive) {
                                        cont.resume(addresses.firstOrNull())
                                    }
                                }

                                override fun onError(errorMessage: String?) {
                                    if (cont.isActive) {
                                        cont.resume(null)
                                    }
                                }
                            },
                        )
                    } catch (_: Throwable) {
                        if (cont.isActive) {
                            cont.resume(null)
                        }
                    }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
            }.getOrNull()
        }
    }

    private fun persistCellCacheEntry(cellKey: String, label: String) {
        runCatching {
            val editor = prefs.edit()
            if (prefs.all.size >= MAX_PERSISTED_GEO_CELLS) {
                editor.clear()
                cellCache.entries.take(MAX_PERSISTED_GEO_CELLS / 2).forEach { (k, v) ->
                    editor.putString(k, v)
                }
            }
            editor.putString(cellKey, label).apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "aether_geo_cache_v1"
        private const val MAX_CONCURRENT_LOOKUPS = 2
        private const val MAX_CANDIDATES_PER_DAY = 4
        private const val GEOCODER_TIMEOUT_MS = 2_500L
        private const val GEOCODER_RETRY_COOLDOWN_MS = 30_000L
        private const val MAX_PERSISTED_GEO_CELLS = 500
        private val ISO6709_REGEX = Regex("^([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)(?:[+-]\\d+(?:\\.\\d+)?)?/?$")
        private val PURE_DIGITS_OR_COORDS = Regex("^[\\d\\s.,+-]+$")

        internal fun selectLocationCandidates(items: List<UnifiedMediaItem>): List<UnifiedMediaItem> {
            return items.asSequence()
                .filter { !it.localContentUri.isNullOrBlank() }
                .sortedWith(
                    compareBy<UnifiedMediaItem>(
                        { item ->
                            val b = item.bucketName.lowercase()
                            when {
                                b == "camera" || b == "dcim" -> 0
                                b.contains("screenshot") || b.contains("screenrecorder") || b == "截屏" || b == "录屏" -> 2
                                else -> 1
                            }
                        },
                        { item -> if (item.mediaKind == MediaKind.PHOTO) 0 else 1 },
                    ),
                )
                .take(MAX_CANDIDATES_PER_DAY)
                .toList()
        }

        private fun computeCandidateSignature(candidates: List<UnifiedMediaItem>): Int {
            var h = candidates.size
            for (c in candidates) {
                h = 31 * h + (c.localContentUri?.hashCode() ?: 0)
            }
            return h
        }

        internal fun sanitizeLatLon(lat: Double, lon: Double): Pair<Double, Double>? {
            if (!lat.isFinite() || !lon.isFinite()) return null
            if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return null
            if (abs(lat) < 0.0001 && abs(lon) < 0.0001) return null
            return lat to lon
        }

        internal fun parseIso6709Location(raw: String?): Pair<Double, Double>? {
            val trimmed = raw?.trim() ?: return null
            val m = ISO6709_REGEX.matchEntire(trimmed) ?: return null
            val lat = m.groupValues[1].toDoubleOrNull() ?: return null
            val lon = m.groupValues[2].toDoubleOrNull() ?: return null
            return sanitizeLatLon(lat, lon)
        }

        internal fun quantizeGeoCell(lat: Double, lon: Double): String {
            val qLat = (lat * 100.0).roundToInt()
            val qLon = (lon * 100.0).roundToInt()
            return "$qLat,$qLon"
        }

        /**
         * Formats an Android [Address] into Xiaomi HyperOS Gallery style, e.g.:
         * - `北京市, 顺义区`
         * - `杭州市, 西湖区`
         * - `上海市`
         */
        internal fun formatChinesePlaceName(
            adminArea: String?,
            locality: String?,
            subLocality: String?,
            subAdminArea: String? = null,
            featureName: String? = null,
        ): String? {
            fun clean(s: String?): String? = s?.trim()
                ?.takeIf { it.isNotEmpty() && !PURE_DIGITS_OR_COORDS.matches(it) }

            val admin = clean(adminArea)
            val city = clean(locality) ?: clean(subAdminArea)
            val district = clean(subLocality)
            val feature = clean(featureName)

            val parts = LinkedHashSet<String>()
            when {
                city != null && district != null -> {
                    parts.add(city)
                    if (!district.equals(city, ignoreCase = true)) {
                        parts.add(district)
                    }
                }
                admin != null && district != null -> {
                    parts.add(admin)
                    if (!district.equals(admin, ignoreCase = true)) {
                        parts.add(district)
                    }
                }
                admin != null && city != null -> parts.add(city)
                city != null -> parts.add(city)
                admin != null -> parts.add(admin)
                district != null -> parts.add(district)
                feature != null -> parts.add(feature)
            }

            if (parts.isEmpty()) return null
            return parts.joinToString(", ").take(28)
        }
    }
}
