package com.midrive.gallery.data.settings

import android.content.Context
import android.content.SharedPreferences
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.domain.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Persistent SharedPreferences store for [AppSettings] exposing a hot [StateFlow].
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    private val _settings = MutableStateFlow(loadFromPrefs())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    // Stable across process restarts and token refreshes, rotated on account changes.
    private var loginEpoch = prefs.getString("login_epoch", null)
        ?: java.util.UUID.randomUUID().toString().also { prefs.edit().putString("login_epoch", it).apply() }

    private var cachedScope: Pair<String, String>? = null

    fun sessionScope(userId: String): String = synchronized(lock) {
        cachedScope?.takeIf { it.first == userId }?.let { return it.second }
        java.security.MessageDigest.getInstance("SHA-256")
            .digest("$loginEpoch:$userId".toByteArray())
            .joinToString("") { "%02x".format(it) }
            .also { cachedScope = userId to it }
    }

    fun resetAccountSettings() = synchronized(lock) {
        cachedScope = null
        loginEpoch = java.util.UUID.randomUUID().toString()
        prefs.edit().putString("login_epoch", loginEpoch).apply()
        update {
            it.copy(
                protectCloudOriginals = true,
                autoBackupEnabled = false,
                selectedBackupBuckets = emptySet(),
                useDirectDeleteIfGranted = false,
                backupRootFolderName = DEFAULT_BACKUP_ROOT,
            )
        }
    }

    fun current(): AppSettings = _settings.value

    fun update(transform: (AppSettings) -> AppSettings): AppSettings = synchronized(lock) {
        val raw = transform(_settings.value)
        val sanitized = sanitize(
            if (raw.cloudEngineMode == _settings.value.cloudEngineMode) raw else raw.copy(protectCloudOriginals = true),
        )
        saveToPrefs(sanitized)
        _settings.value = sanitized
        sanitized
    }

    private fun loadFromPrefs(): AppSettings {
        val defaults = AppSettings()
        val engineMode = prefs.getString(KEY_CLOUD_ENGINE_MODE, null)
            ?.let { raw -> runCatching { CloudEngineMode.valueOf(raw) }.getOrNull() }
            ?: defaults.cloudEngineMode
        val bucketsJson = prefs.getString(KEY_SELECTED_BUCKETS_JSON, null)
        val buckets: Set<String> = if (bucketsJson == null) {
            defaults.selectedBackupBuckets
        } else {
            runCatching {
                json.decodeFromString(ListSerializer(String.serializer()), bucketsJson).toSet()
            }.getOrDefault(defaults.selectedBackupBuckets)
        }
        return sanitize(
            AppSettings(
                cloudEngineMode = engineMode,
                autoBackupEnabled = prefs.getBoolean(KEY_AUTO_BACKUP_ENABLED, defaults.autoBackupEnabled),
                wifiOnlyBackup = prefs.getBoolean(KEY_WIFI_ONLY_BACKUP, defaults.wifiOnlyBackup),
                backupRootFolderName = prefs.getString(KEY_BACKUP_ROOT_FOLDER, defaults.backupRootFolderName)
                    ?: defaults.backupRootFolderName,
                selectedBackupBuckets = buckets,
                useDirectDeleteIfGranted = prefs.getBoolean(
                    KEY_USE_DIRECT_DELETE,
                    defaults.useDirectDeleteIfGranted,
                ),
                gridColumnCount = prefs.getInt(KEY_GRID_COLUMN_COUNT, defaults.gridColumnCount),
                hyperOsConflictWarningDismissed = prefs.getBoolean(
                    KEY_HYPEROS_WARNING_DISMISSED,
                    defaults.hyperOsConflictWarningDismissed,
                ),
                autoCheckUpdateEnabled = prefs.getBoolean(
                    KEY_AUTO_CHECK_UPDATE_ENABLED,
                    defaults.autoCheckUpdateEnabled,
                ),
            ),
        )
    }

    private fun saveToPrefs(settings: AppSettings) {
        val bucketsJson = json.encodeToString(
            ListSerializer(String.serializer()),
            settings.selectedBackupBuckets.toList().sorted(),
        )
        prefs.edit()
            .putString(KEY_CLOUD_ENGINE_MODE, settings.cloudEngineMode.name)
            .putBoolean(KEY_AUTO_BACKUP_ENABLED, settings.autoBackupEnabled)
            .putBoolean(KEY_WIFI_ONLY_BACKUP, settings.wifiOnlyBackup)
            .putString(KEY_BACKUP_ROOT_FOLDER, settings.backupRootFolderName)
            .putString(KEY_SELECTED_BUCKETS_JSON, bucketsJson)
            .putBoolean(KEY_USE_DIRECT_DELETE, settings.useDirectDeleteIfGranted)
            .putInt(KEY_GRID_COLUMN_COUNT, settings.gridColumnCount)
            .putBoolean(KEY_HYPEROS_WARNING_DISMISSED, settings.hyperOsConflictWarningDismissed)
            .putBoolean(KEY_AUTO_CHECK_UPDATE_ENABLED, settings.autoCheckUpdateEnabled)
            .apply()
    }

    private fun sanitize(settings: AppSettings): AppSettings {
        val cleanRoot = settings.backupRootFolderName
            .trim()
            .replace(Regex("[/\\\\:*?\"<>|]"), "")
            .ifBlank { DEFAULT_BACKUP_ROOT }
        return settings.copy(
            backupRootFolderName = cleanRoot,
            gridColumnCount = settings.gridColumnCount.coerceIn(2, 6),
        )
    }

    fun getLastCloudSyncTimeMs(engine: CloudEngineMode): Long =
        prefs.getLong(KEY_LAST_CLOUD_SYNC_PREFIX + engine.name, 0L)

    fun setLastCloudSyncTimeMs(engine: CloudEngineMode, timeMs: Long) {
        prefs.edit().putLong(KEY_LAST_CLOUD_SYNC_PREFIX + engine.name, timeMs).apply()
    }

    fun clearCloudSyncCache(engine: CloudEngineMode? = null) {
        val editor = prefs.edit()
        if (engine == null) {
            CloudEngineMode.entries.forEach { editor.remove(KEY_LAST_CLOUD_SYNC_PREFIX + it.name) }
            editor.remove(KEY_GALLERY_ALBUM_MAP_JSON)
            editor.remove(KEY_GALLERY_ALBUM_CACHE_MS)
            editor.remove(KEY_GALLERY_BACKFILL_NEXT_PAGE)
            editor.remove(KEY_GALLERY_LAST_FULL_RECONCILE_MS)
            editor.remove(KEY_GALLERY_FULL_RECONCILE_SYNC_GEN)
            editor.remove(KEY_GALLERY_BACKFILL_FETCHED_COUNT)
        } else {
            editor.remove(KEY_LAST_CLOUD_SYNC_PREFIX + engine.name)
            if (engine == CloudEngineMode.XIAOMI_GALLERY) {
                editor.remove(KEY_GALLERY_ALBUM_MAP_JSON)
                editor.remove(KEY_GALLERY_ALBUM_CACHE_MS)
                editor.remove(KEY_GALLERY_BACKFILL_NEXT_PAGE)
                editor.remove(KEY_GALLERY_LAST_FULL_RECONCILE_MS)
                editor.remove(KEY_GALLERY_FULL_RECONCILE_SYNC_GEN)
                editor.remove(KEY_GALLERY_BACKFILL_FETCHED_COUNT)
            }
        }
        editor.apply()
    }

    /**
     * Next 1-based page to continue backfilling older Xiaomi Cloud Gallery history.
     * `0` means the full library has been scanned through `!hasMore`; `>= 1` means resume from that page.
     */
    fun getGalleryBackfillNextPage(): Int =
        prefs.getInt(KEY_GALLERY_BACKFILL_NEXT_PAGE, 1)

    fun setGalleryBackfillNextPage(nextPage: Int) {
        prefs.edit().putInt(KEY_GALLERY_BACKFILL_NEXT_PAGE, nextPage.coerceAtLeast(0)).apply()
    }

    fun getGalleryLastFullReconcileMs(): Long =
        prefs.getLong(KEY_GALLERY_LAST_FULL_RECONCILE_MS, 0L)

    fun setGalleryLastFullReconcileMs(nowMs: Long) {
        prefs.edit().putLong(KEY_GALLERY_LAST_FULL_RECONCILE_MS, nowMs).apply()
    }

    fun getGalleryFullReconcileSyncGen(): Long =
        prefs.getLong(KEY_GALLERY_FULL_RECONCILE_SYNC_GEN, 0L)

    fun setGalleryFullReconcileSyncGen(syncGen: Long) {
        prefs.edit().putLong(KEY_GALLERY_FULL_RECONCILE_SYNC_GEN, syncGen.coerceAtLeast(0L)).apply()
    }

    fun getGalleryBackfillFetchedCount(): Int =
        prefs.getInt(KEY_GALLERY_BACKFILL_FETCHED_COUNT, 0)

    fun setGalleryBackfillFetchedCount(count: Int) {
        prefs.edit().putInt(KEY_GALLERY_BACKFILL_FETCHED_COUNT, count.coerceAtLeast(0)).apply()
    }

    fun getGalleryAlbumCacheTimeMs(): Long =
        prefs.getLong(KEY_GALLERY_ALBUM_CACHE_MS, 0L)

    fun getGalleryAlbumMapCache(): Map<String, String> {
        val raw = prefs.getString(KEY_GALLERY_ALBUM_MAP_JSON, null) ?: return emptyMap()
        return runCatching {
            json.decodeFromString(
                MapSerializer(String.serializer(), String.serializer()),
                raw,
            )
        }.getOrDefault(emptyMap())
    }

    fun saveGalleryAlbumMapCache(albumMap: Map<String, String>, nowMs: Long = System.currentTimeMillis()) {
        val encoded = runCatching {
            json.encodeToString(
                MapSerializer(String.serializer(), String.serializer()),
                albumMap,
            )
        }.getOrNull() ?: return
        prefs.edit()
            .putString(KEY_GALLERY_ALBUM_MAP_JSON, encoded)
            .putLong(KEY_GALLERY_ALBUM_CACHE_MS, nowMs)
            .apply()
    }

    fun getSlimScanSchemaVersion(): Int =
        prefs.getInt(KEY_SLIM_SCAN_SCHEMA_VERSION, 0)

    fun setSlimScanSchemaVersion(version: Int) {
        prefs.edit().putInt(KEY_SLIM_SCAN_SCHEMA_VERSION, version).apply()
    }

    companion object {
        private const val PREFS_NAME = "midrive_app_settings"
        private const val DEFAULT_BACKUP_ROOT = "PhotoVault"

        private const val KEY_CLOUD_ENGINE_MODE = "cloud_engine_mode"
        private const val KEY_AUTO_BACKUP_ENABLED = "auto_backup_enabled"
        private const val KEY_WIFI_ONLY_BACKUP = "wifi_only_backup"
        private const val KEY_BACKUP_ROOT_FOLDER = "backup_root_folder_name"
        private const val KEY_SELECTED_BUCKETS_JSON = "selected_backup_buckets_json"
        private const val KEY_USE_DIRECT_DELETE = "use_direct_delete_if_granted"
        private const val KEY_GRID_COLUMN_COUNT = "grid_column_count"
        private const val KEY_HYPEROS_WARNING_DISMISSED = "hyperos_conflict_warning_dismissed"
        private const val KEY_AUTO_CHECK_UPDATE_ENABLED = "auto_check_update_enabled"
        private const val KEY_LAST_CLOUD_SYNC_PREFIX = "last_cloud_sync_ms_"
        private const val KEY_GALLERY_ALBUM_MAP_JSON = "gallery_album_map_json"
        private const val KEY_GALLERY_ALBUM_CACHE_MS = "gallery_album_cache_ms"
        private const val KEY_GALLERY_BACKFILL_NEXT_PAGE = "gallery_backfill_next_page"
        private const val KEY_GALLERY_LAST_FULL_RECONCILE_MS = "gallery_last_full_reconcile_ms"
        private const val KEY_GALLERY_FULL_RECONCILE_SYNC_GEN = "gallery_full_reconcile_sync_gen"
        private const val KEY_GALLERY_BACKFILL_FETCHED_COUNT = "gallery_backfill_fetched_count"
        private const val KEY_SLIM_SCAN_SCHEMA_VERSION = "slim_scan_schema_version"
    }
}
