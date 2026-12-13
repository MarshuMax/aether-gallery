package com.midrive.gallery.data.sync

import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.model.CloudBatchOpResult
import com.midrive.core.micloud.model.CloudDeleteTarget
import com.midrive.core.micloud.model.CloudDownloadSpec
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudItem
import com.midrive.core.micloud.model.CloudListPage
import com.midrive.core.micloud.model.CloudQuota
import com.midrive.core.micloud.model.CloudTrashPage
import com.midrive.core.micloud.model.CloudUploadProgress
import com.midrive.core.micloud.model.CloudUploadResult
import com.midrive.core.micloud.model.MiAuthSession
import com.midrive.gallery.data.settings.SettingsStore
import java.io.File
import java.io.InputStream

/**
 * Dual-engine [CloudStorageProvider] router delegating dynamically between
 * Xiaomi Cloud Gallery ([CloudEngineMode.XIAOMI_GALLERY]) and Xiaomi Cloud Drive
 * ([CloudEngineMode.XIAOMI_DRIVE]) based on [SettingsStore].
 *
 * Keeps both underlying providers synchronized with the active [MiAuthSession]
 * so engine switches never lose login credentials.
 */
class RoutingCloudProvider(
    private val settingsStore: SettingsStore,
    private val galleryClient: CloudStorageProvider,
    private val driveClient: CloudStorageProvider,
) : CloudStorageProvider {

    fun activeProvider(): CloudStorageProvider = active()

    private fun active(): CloudStorageProvider = when (settingsStore.current().cloudEngineMode) {
        CloudEngineMode.XIAOMI_GALLERY -> galleryClient
        CloudEngineMode.XIAOMI_DRIVE -> driveClient
    }

    override val engineMode: CloudEngineMode
        get() = active().engineMode

    override fun currentSession(): MiAuthSession? = active().currentSession()

    override fun updateSession(session: MiAuthSession?) {
        galleryClient.updateSession(session)
        driveClient.updateSession(session)
    }

    override suspend fun getQuota(): CloudQuota = active().getQuota()

    override suspend fun ensureValidSession(): MiAuthSession {
        val refreshed = active().ensureValidSession()
        when (settingsStore.current().cloudEngineMode) {
            CloudEngineMode.XIAOMI_GALLERY -> driveClient.updateSession(refreshed)
            CloudEngineMode.XIAOMI_DRIVE -> galleryClient.updateSession(refreshed)
        }
        return refreshed
    }

    override suspend fun listChildren(
        parentId: String,
        pageNo: Int,
        limit: Int,
        foldersOnly: Boolean,
    ): CloudListPage = active().listChildren(parentId, pageNo, limit, foldersOnly)

    override suspend fun createOrGetFolder(parentId: String, name: String): String =
        active().createOrGetFolder(parentId, name)

    override suspend fun ensureFolderPath(pathSegments: List<String>): String =
        active().ensureFolderPath(pathSegments)

    override suspend fun getFileDetail(fileId: String): Pair<CloudItem, CloudDownloadSpec>? =
        active().getFileDetail(fileId)

    override suspend fun resolveDownloadSpec(
        fileId: String,
        preferPostFallback: Boolean,
    ): CloudDownloadSpec = active().resolveDownloadSpec(fileId, preferPostFallback)

    override suspend fun downloadFile(
        fileId: String,
        destFile: File,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?,
    ) = active().downloadFile(fileId, destFile, onProgress)

    override suspend fun downloadBytes(fileId: String): ByteArray =
        active().downloadBytes(fileId)

    override suspend fun downloadThumbnailUrl(url: String): ByteArray =
        active().downloadThumbnailUrl(url)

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
    ): CloudUploadResult = active().uploadFile(
        parentId = parentId,
        fileName = fileName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        localCreateTimeMs = localCreateTimeMs,
        localModifyTimeMs = localModifyTimeMs,
        openStream = openStream,
        precomputedSha1 = precomputedSha1,
        onProgress = onProgress,
    )

    override suspend fun uploadBytes(
        parentId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): CloudUploadResult = active().uploadBytes(parentId, fileName, mimeType, bytes)

    override suspend fun rename(recordId: String, newName: String) =
        active().rename(recordId, newName)

    private fun deletionProvider(): CloudStorageProvider {
        val current = settingsStore.current()
        check(!current.protectCloudOriginals) { "云端原件保护已开启，已阻止删除" }
        return when (current.cloudEngineMode) {
            CloudEngineMode.XIAOMI_GALLERY -> galleryClient
            CloudEngineMode.XIAOMI_DRIVE -> driveClient
        }
    }

    override suspend fun moveToTrash(targets: List<CloudDeleteTarget>): CloudBatchOpResult =
        deletionProvider().moveToTrash(targets)

    override suspend fun listTrash(cursor: String?): CloudTrashPage =
        active().listTrash(cursor)

    override suspend fun restoreFromTrash(trashItemId: String) =
        active().restoreFromTrash(trashItemId)

    override suspend fun purgeFromTrash(trashItemId: String) =
        deletionProvider().purgeFromTrash(trashItemId)
}
