package com.midrive.gallery.di

import android.content.Context
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import coil.ImageLoader
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.auth.MiAuthClient
import com.midrive.core.micloud.drive.MiCloudDriveClient
import com.midrive.core.micloud.gallery.MiCloudGalleryClient
import com.midrive.core.micloud.model.MiAuthSession
import com.midrive.gallery.BuildConfig
import com.midrive.gallery.data.auth.SecureTokenStore
import com.midrive.gallery.data.local.db.AppDatabase
import com.midrive.gallery.data.local.mediastore.IncrementalSha1Hasher
import com.midrive.gallery.data.local.mediastore.MediaStoreScanner
import com.midrive.gallery.data.media.CloudThumbnailFetcher
import com.midrive.gallery.data.media.MiCloudVideoDataSource
import com.midrive.gallery.data.media.ThumbnailGenerator
import com.midrive.gallery.data.settings.SettingsStore
import com.midrive.gallery.data.sync.GalleryRepositoryImpl
import com.midrive.gallery.data.sync.RoutingCloudProvider
import com.midrive.gallery.data.sync.SafeDeleteCoordinator
import com.midrive.gallery.data.sync.UnifiedReconciler
import com.midrive.gallery.data.update.AppUpdateManager
import com.midrive.gallery.domain.AppContainerApi
import com.midrive.gallery.domain.AppUpdateManagerApi
import com.midrive.gallery.domain.GalleryRepositoryApi
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Manual DI container wiring the complete Data, Sync, Media, Auth Storage, and dual-engine
 * MiCloud stack (Xiaomi Cloud Gallery + Xiaomi Cloud Drive).
 */
class AppContainer(context: Context) : AppContainerApi {

    private val appContext: Context = context.applicationContext

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val secureTokenStore: SecureTokenStore = SecureTokenStore(appContext)
    private val settingsStore: SettingsStore = SettingsStore(appContext)
    private val database: AppDatabase = AppDatabase.create(appContext)

    @Volatile
    private var sessionRefreshCallback: ((MiAuthSession) -> Unit)? = null

    private val authClient: MiAuthClient = MiAuthClient(httpClient = okHttpClient)

    private val galleryFallbackClient: CloudStorageProvider = MiCloudGalleryClient(
        authClient = authClient,
        httpClient = okHttpClient,
        onSessionUpdated = { updatedSession ->
            handleProviderSessionUpdated(updatedSession)
        },
    )

    private val driveFallbackClient: CloudStorageProvider = MiCloudDriveClient(
        authClient = authClient,
        httpClient = okHttpClient,
        onSessionUpdated = { updatedSession ->
            handleProviderSessionUpdated(updatedSession)
        },
    )

    private val galleryClient: CloudStorageProvider = com.midrive.gallery.rust.RustCloudStorageProvider(
        context = appContext,
        engineMode = com.midrive.core.micloud.model.CloudEngineMode.XIAOMI_GALLERY,
        authClient = authClient,
        fallbackProvider = galleryFallbackClient,
        onSessionUpdated = { updatedSession ->
            handleProviderSessionUpdated(updatedSession)
        },
    )

    private val driveClient: CloudStorageProvider = com.midrive.gallery.rust.RustCloudStorageProvider(
        context = appContext,
        engineMode = com.midrive.core.micloud.model.CloudEngineMode.XIAOMI_DRIVE,
        authClient = authClient,
        fallbackProvider = driveFallbackClient,
        onSessionUpdated = { updatedSession ->
            handleProviderSessionUpdated(updatedSession)
        },
    )

    private val cloudProvider: CloudStorageProvider = RoutingCloudProvider(
        settingsStore = settingsStore,
        galleryClient = galleryClient,
        driveClient = driveClient,
    ).also { routingProvider ->
        secureTokenStore.loadSession()?.let { savedSession ->
            routingProvider.updateSession(savedSession)
        }
    }

    private val sessionSyncLock = Any()

    @Volatile
    private var lastSyncedSession: MiAuthSession? = null

    private fun handleProviderSessionUpdated(updatedSession: MiAuthSession) {
        synchronized(sessionSyncLock) {
            val active = cloudProvider.currentSession() ?: return
            if (active.userId != updatedSession.userId) return
            val prev = lastSyncedSession
            if (prev == updatedSession) return
            if (prev != null &&
                prev.userId == updatedSession.userId &&
                updatedSession.serviceTokenIssuedAtMs < prev.serviceTokenIssuedAtMs
            ) {
                return
            }
            lastSyncedSession = updatedSession
            // Keep both engines synchronized atomically whenever either client refreshes serviceToken.
            galleryClient.updateSession(updatedSession)
            driveClient.updateSession(updatedSession)
            runCatching { secureTokenStore.saveSession(updatedSession) }
        }
        sessionRefreshCallback?.invoke(updatedSession)
    }

    private val mediaStoreScanner: MediaStoreScanner = MediaStoreScanner(
        context = appContext,
        localMediaDao = database.localMediaDao(),
    )

    private val sha1Hasher: IncrementalSha1Hasher = IncrementalSha1Hasher(
        context = appContext,
        localMediaDao = database.localMediaDao(),
        cloudMediaDao = database.cloudMediaDao(),
    )

    private val unifiedReconciler: UnifiedReconciler = UnifiedReconciler(
        db = database,
        settingsStore = settingsStore,
    )

    private val thumbnailGenerator: ThumbnailGenerator = ThumbnailGenerator(appContext)

    private val originalVerifier = com.midrive.core.micloud.drive.MiKssDownloader(okHttpClient)

    private val safeDeleteCoordinator: SafeDeleteCoordinator = SafeDeleteCoordinator(
        verifier = originalVerifier,
        context = appContext,
        db = database,
        cloudProvider = cloudProvider,
        settingsStore = settingsStore,
        reconciler = unifiedReconciler,
    )

    private val syncNotificationManager: com.midrive.gallery.data.sync.SyncNotificationManager =
        com.midrive.gallery.data.sync.SyncNotificationManager(appContext)

    internal val repositoryImpl: GalleryRepositoryImpl = GalleryRepositoryImpl(
        context = appContext,
        db = database,
        authClient = authClient,
        cloudProvider = cloudProvider,
        secureTokenStore = secureTokenStore,
        settingsStore = settingsStore,
        mediaStoreScanner = mediaStoreScanner,
        sha1Hasher = sha1Hasher,
        reconciler = unifiedReconciler,
        thumbnailGenerator = thumbnailGenerator,
        safeDeleteCoordinator = safeDeleteCoordinator,
        originalVerifier = originalVerifier,
        syncNotificationManager = syncNotificationManager,
        onClearCoilCaches = { clearCoilCaches() },
    ).also { repo ->
        sessionRefreshCallback = { session -> repo.onSessionRefreshed(session) }
    }

    @kotlin.OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun clearCoilCaches() {
        runCatching {
            imageLoader.memoryCache?.clear()
            imageLoader.diskCache?.clear()
        }
    }

    override val repository: GalleryRepositoryApi
        get() = repositoryImpl

    private fun cacheScope(): String? = cloudProvider.currentSession()?.let {
        "${settingsStore.sessionScope(it.userId)}_${cloudProvider.engineMode.name}"
    }

    override val imageLoader: ImageLoader by lazy {
        ImageLoader.Builder(appContext)
            .components {
                add(CloudThumbnailFetcher.CloudThumbKeyer(::cacheScope))
                add(CloudThumbnailFetcher.Factory(appContext, cloudProvider, ::cacheScope))
                add(VideoFrameDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(appContext)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(appContext.cacheDir, "coil_image_cache"))
                    .maxSizeBytes(256L * 1024L * 1024L)
                    .build()
            }
            .crossfade(true)
            .build()
    }

    override val locationResolver: com.midrive.gallery.domain.DayLocationResolverApi by lazy {
        com.midrive.gallery.data.media.MediaLocationResolver(appContext)
    }

    override val updateManager: AppUpdateManagerApi by lazy {
        AppUpdateManager(
            okHttpClient = okHttpClient,
            updatesDir = File(appContext.cacheDir, "updates"),
            currentVersionName = BuildConfig.VERSION_NAME,
            supportedAbisProvider = { Build.SUPPORTED_ABIS.toList() },
            isAutoCheckEnabled = { settingsStore.current().autoCheckUpdateEnabled },
        )
    }

    @OptIn(UnstableApi::class)
    override fun createCloudMediaDataSourceFactory(): DataSource.Factory =
        MiCloudVideoDataSource.Factory(
            context = appContext,
            cloudProvider = cloudProvider,
            okHttpClient = okHttpClient,
        )
}
