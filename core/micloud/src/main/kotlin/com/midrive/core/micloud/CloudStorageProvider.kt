package com.midrive.core.micloud

import com.midrive.core.micloud.model.CloudBatchOpResult
import com.midrive.core.micloud.model.CloudDeleteTarget
import com.midrive.core.micloud.model.CloudDownloadSpec
import com.midrive.core.micloud.model.CloudItem
import com.midrive.core.micloud.model.CloudListPage
import com.midrive.core.micloud.model.CloudQuota
import com.midrive.core.micloud.model.CloudTrashPage
import com.midrive.core.micloud.model.CloudUploadProgress
import com.midrive.core.micloud.model.CloudUploadResult
import com.midrive.core.micloud.model.MiAuthSession
import java.io.File
import java.io.InputStream

/**
 * Pluggable cloud storage abstraction.
 * Primary implementation targets Xiaomi Cloud Drive (https://i.mi.com/drive/v2/user/),
 * keeping the gallery/sync engine decoupled from any single vendor API.
 */
interface CloudStorageProvider {

    companion object {
        const val ROOT_FOLDER_ID = "0"
        const val MAX_SINGLE_FILE_BYTES = 4L * 1024L * 1024L * 1024L // 4 GiB Xiaomi Drive hard limit
        const val KSS_BLOCK_SIZE_BYTES = 4 * 1024 * 1024             // 4 MiB fixed KSS block size
    }

    /** Current active session snapshot, if logged in. */
    fun currentSession(): MiAuthSession?

    /** Update active session (e.g. after login or restore from secure store). */
    fun updateSession(session: MiAuthSession?)

    /**
     * Fetch unified Xiaomi Cloud storage quota (shared across Drive & Gallery)
     * and renew serviceToken as a side effect.
     */
    suspend fun getQuota(): CloudQuota

    /** Keep-alive renewal of serviceToken (falls back to passToken recovery if expired). */
    suspend fun ensureValidSession(): MiAuthSession

    /** List children inside [parentId] ("0" = Drive root). */
    suspend fun listChildren(
        parentId: String,
        pageNo: Int = 1,
        limit: Int = 1000,
        foldersOnly: Boolean = false,
    ): CloudListPage

    /** Idempotently create or fetch a child folder under [parentId]. Returns folder ID. */
    suspend fun createOrGetFolder(parentId: String, name: String): String

    /** Ensure a nested folder path like "PhotoVault/Camera" exists from Drive root. Returns leaf folder ID. */
    suspend fun ensureFolderPath(pathSegments: List<String>): String

    /** Fetch metadata + download spec for a single file ID. Returns null if deleted/missing. */
    suspend fun getFileDetail(fileId: String): Pair<CloudItem, CloudDownloadSpec>?

    /**
     * Resolve a Range-capable download spec for [fileId].
     * Uses fast 2-step GET for standard files and 3-step POST `meta` fallback for large files.
     */
    suspend fun resolveDownloadSpec(fileId: String, preferPostFallback: Boolean = false): CloudDownloadSpec

    /** Download full file or byte range directly into [destFile]. */
    suspend fun downloadFile(
        fileId: String,
        destFile: File,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    )

    /** Download full bytes of a small file (e.g., WebP thumbnail <= 100 KB). */
    suspend fun downloadBytes(fileId: String): ByteArray

    /**
     * Upload a local file via Xiaomi KSS 4 MiB chunked protocol with SHA-1 rapid upload (秒传).
     * Never overwrites existing files with different content.
     */
    suspend fun uploadFile(
        parentId: String,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        localCreateTimeMs: Long,
        localModifyTimeMs: Long,
        openStream: () -> InputStream,
        precomputedSha1: String? = null,
        onProgress: ((CloudUploadProgress) -> Unit)? = null,
    ): CloudUploadResult

    /** Upload small in-memory bytes (e.g., generated WebP thumbnail). */
    suspend fun uploadBytes(
        parentId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): CloudUploadResult

    /** Rename a file or folder. */
    suspend fun rename(recordId: String, newName: String)

    /**
     * Soft-delete records into Xiaomi Cloud Drive Trash (non-destructive, does not count against quota).
     * Automatically batches in chunks of <= 200 items and polls taskquery until completion.
     */
    suspend fun moveToTrash(targets: List<CloudDeleteTarget>): CloudBatchOpResult

    /** List items currently in Xiaomi Cloud Drive Trash (cursor-paginated). */
    suspend fun listTrash(cursor: String? = null): CloudTrashPage

    /** Restore a single item from Drive Trash back to its original folder. */
    suspend fun restoreFromTrash(trashItemId: String)

    /** Which Xiaomi Cloud backend this provider talks to. */
    val engineMode: com.midrive.core.micloud.model.CloudEngineMode
        get() = com.midrive.core.micloud.model.CloudEngineMode.XIAOMI_DRIVE

    /** Download a small thumbnail directly from an authenticated Xiaomi Cloud URL (used by Gallery engine). */
    suspend fun downloadThumbnailUrl(url: String): ByteArray

    /** Permanently purge a single item from Drive Trash. */
    suspend fun purgeFromTrash(trashItemId: String)
}
