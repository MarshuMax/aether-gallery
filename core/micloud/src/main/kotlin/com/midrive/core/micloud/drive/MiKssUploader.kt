package com.midrive.core.micloud.drive

import com.midrive.core.micloud.CloudStorageProvider
import com.midrive.core.micloud.internal.MiJson
import com.midrive.core.micloud.internal.arrayOrNull
import com.midrive.core.micloud.internal.booleanOrNull
import com.midrive.core.micloud.internal.executeCancellable
import com.midrive.core.micloud.internal.executeWithRetry
import com.midrive.core.micloud.internal.idOrNull
import com.midrive.core.micloud.internal.intOrNull
import com.midrive.core.micloud.internal.longOrNull
import com.midrive.core.micloud.internal.objectOrNull
import com.midrive.core.micloud.internal.parseSafeHttpUrl
import com.midrive.core.micloud.internal.stringOrNull
import com.midrive.core.micloud.internal.toLowerHex
import com.midrive.core.micloud.internal.urlEncodeQueryValue
import com.midrive.core.micloud.model.CloudException
import com.midrive.core.micloud.model.CloudUploadProgress
import com.midrive.core.micloud.model.CloudUploadResult
import com.midrive.core.micloud.util.MiDriveNameRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.EOFException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Implements Xiaomi Cloud Drive KSS 4 MiB chunked upload protocol with SHA-1 rapid upload (秒传)
 * per live-verified API spec §5.
 *
 * Memory usage stays bounded to ~4 MiB by computing whole-file SHA-1 and per-block SHA-1/MD5
 * in a single streaming pass, then re-opening the stream to upload each 4 MiB block sequentially.
 */
class MiKssUploader(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val blockSizeBytes: Int = CloudStorageProvider.KSS_BLOCK_SIZE_BYTES,
) {

    private companion object {
        const val HASH_BUFFER_SIZE = 64 * 1024
        const val MAX_CONTINUE_UPLOAD_ITERATIONS = 64
        val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
    }

    internal data class BlockDigest(
        val sha1: String,
        val md5: String,
        val size: Int,
    )

    internal data class FileHashSummary(
        val wholeSha1: String,
        val totalSize: Long,
        val blocks: List<BlockDigest>,
    )

    /**
     * Uploads a file stream using Xiaomi KSS protocol.
     *
     * @param postIMiForm Authenticated `i.mi.com` form POST executor supplied by [MiCloudDriveClient]
     *                    (handles `Cookie`, form `serviceToken`, and 401 refresh-retry).
     */
    suspend fun upload(
        parentId: String,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        localCreateTimeMs: Long,
        localModifyTimeMs: Long,
        openStream: () -> InputStream,
        precomputedSha1: String? = null,
        onProgress: ((CloudUploadProgress) -> Unit)? = null,
        postIMiForm: suspend (relativePath: String, params: Map<String, String>) -> JsonObject,
    ): CloudUploadResult {
        if (parentId.isBlank()) {
            throw CloudException.InvalidParams("parentId 不能为空", 10016)
        }
        if (sizeBytes <= 0L) {
            throw CloudException.InvalidParams("小米云盘不支持上传 0 字节空文件 (size=$sizeBytes)", 10008)
        }
        if (sizeBytes > CloudStorageProvider.MAX_SINGLE_FILE_BYTES) {
            throw CloudException.FileTooLarge()
        }
        if (!MiDriveNameRules.validateName(fileName)) {
            throw CloudException.InvalidName("非法文件名: $fileName")
        }

        // Pass 1: Compute whole-file SHA-1 + per-4MiB-block SHA-1 & MD5 in a single streaming pass
        // and verify against declared sizeBytes & precomputedSha1 BEFORE sending any HTTP request!
        val hashSummary = computeHashes(openStream, sizeBytes, precomputedSha1)
        val wholeSha1 = hashSummary.wholeSha1
        val blocks = hashSummary.blocks
        val expectedSha1Norm = precomputedSha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (expectedSha1Norm != null && !wholeSha1.equals(expectedSha1Norm, ignoreCase = true)) {
            throw CloudException.StorageError(
                "待上传文件内容已变化（SHA-1 不一致：预期 $expectedSha1Norm，实际 $wholeSha1），已中止上传以防顶包",
            )
        }
        if (sizeBytes > 0L && hashSummary.totalSize != sizeBytes) {
            throw CloudException.StorageError(
                "待上传文件大小已变化（预期 $sizeBytes 字节，实际 ${hashSummary.totalSize} 字节），已中止上传以防顶包",
            )
        }

        // Step 2: POST /drive/v2/user/files/create
        val dataJson = buildJsonObject {
            put("fileName", fileName)
            put("size", sizeBytes)
            put("sha1", wholeSha1)
            put("mimeType", mimeType.ifBlank { "application/octet-stream" })
            put("channel", "WEB")
            put("parentId", parentId)
            put("localCreateTime", localCreateTimeMs)
            put("localModifyTime", localModifyTimeMs)
            putJsonObject("exifInfo") {}
        }.toString()

        val kssJson = buildJsonObject {
            putJsonArray("block_infos") {
                for (block in blocks) {
                    addJsonObject {
                        put("sha1", block.sha1)
                        put("md5", block.md5)
                        put("size", block.size)
                    }
                }
            }
            put("splitSize", blockSizeBytes)
        }.toString()

        val createResp = postIMiForm(
            "drive/v2/user/files/create",
            mapOf(
                "data" to dataJson,
                "kss" to kssJson,
                "temp" to "false",
                "isClientUploadThumbnail" to "false",
            ),
        )

        val createData = createResp.objectOrNull("data")
            ?: throw CloudException.StorageError("创建上传响应缺少 data")

        // Step 2a: Rapid upload (秒传)
        if (createData.booleanOrNull("exists") == true) {
            val existingFileId = createData.idOrNull("id")?.takeIf { it.isNotBlank() }
                ?: throw CloudException.StorageError("秒传响应缺少文件 ID")
            val isDeletedFlag = createData.booleanOrNull("deleted") == true ||
                createData.booleanOrNull("inTrash") == true
            val statusLower = createData.stringOrNull("status")?.trim()?.lowercase()
            val isDeletedStatus = statusLower == "deleted" ||
                statusLower == "trashed" ||
                statusLower == "trash" ||
                statusLower == "purged"
            if (isDeletedFlag || isDeletedStatus) {
                throw CloudException.StorageError(
                    "云盘秒传返回已删除/回收站记录 (deleted=$isDeletedFlag, status=$statusLower)，已拦截",
                )
            }
            val returnedSha1 = createData.stringOrNull("sha1")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (returnedSha1 != null && !returnedSha1.equals(wholeSha1, ignoreCase = true)) {
                throw CloudException.StorageError(
                    "云盘秒传返回 SHA-1 不一致（本地 $wholeSha1，云端 $returnedSha1），已拦截以防顶包",
                )
            }
            val returnedSize = createData.longOrNull("size")
            if (returnedSize != null && returnedSize > 0L && returnedSize != hashSummary.totalSize) {
                throw CloudException.StorageError(
                    "云盘秒传返回大小不一致（本地 ${hashSummary.totalSize}，云端 $returnedSize），已拦截以防顶包",
                )
            }
            onProgress?.invoke(
                CloudUploadProgress(
                    bytesUploaded = sizeBytes,
                    totalBytes = sizeBytes,
                    completedBlocks = blocks.size,
                    totalBlocks = blocks.size,
                ),
            )
            return CloudUploadResult(
                fileId = existingFileId,
                rapidUploaded = true,
                sha1 = wholeSha1,
                sizeBytes = sizeBytes,
            )
        }

        // Step 2b: Parse KSS upload plan
        val uploadId = createData.idOrNull("uploadId")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("创建上传响应缺少 uploadId")
        val kssObj = createData.objectOrNull("kss")
            ?: throw CloudException.StorageError("创建上传响应缺少 kss 信息")

        val kssInitStat = kssObj.stringOrNull("stat")
        if (kssInitStat != null && !kssInitStat.equals("OK", ignoreCase = true)) {
            throw CloudException.StorageError("KSS 上传初始化失败: stat=$kssInitStat")
        }

        val fileMeta = kssObj.stringOrNull("file_meta")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("KSS 响应缺少 file_meta")
        val nodeUrls = kssObj.arrayOrNull("node_urls")
            ?.mapNotNull { elem ->
                val prim = elem as? JsonPrimitive ?: return@mapNotNull null
                if (prim is JsonNull) return@mapNotNull null
                prim.content.takeIf { it.isNotBlank() }
            }
            ?: emptyList()
        val blockMetas = kssObj.arrayOrNull("block_metas")?.map { it.jsonObject }
            ?: throw CloudException.StorageError("KSS 响应缺少 block_metas")

        if (blockMetas.size != blocks.size) {
            throw CloudException.StorageError(
                "KSS block_metas 数量(${blockMetas.size})与本地分块数(${blocks.size})不匹配",
            )
        }

        // Pass 2: Re-open stream and upload blocks sequentially with <= 4 MiB heap buffer
        val commitMetas = Array(blocks.size) { "" }
        uploadBlocksStreaming(
            openStream = openStream,
            blocks = blocks,
            blockMetas = blockMetas,
            nodeUrls = nodeUrls,
            fileMeta = fileMeta,
            totalSize = sizeBytes,
            commitMetas = commitMetas,
            onProgress = onProgress,
        )

        // Step 4: POST /drive/v2/user/files/commit with strictly ordered commit_metas
        val commitMetasJson = buildJsonArray {
            for (cm in commitMetas) {
                addJsonObject {
                    put("commit_meta", cm)
                }
            }
        }.toString()

        val commitResp = postIMiForm(
            "drive/v2/user/files/commit",
            mapOf(
                "uploadId" to uploadId,
                "file_meta" to fileMeta,
                "commit_metas" to commitMetasJson,
                "parentId" to parentId,
                "temp" to "false",
                "isClientUploadThumbnail" to "false",
            ),
        )

        val commitData = commitResp.objectOrNull("data")
            ?: throw CloudException.StorageError("提交上传响应缺少 data")
        val committedFileId = commitData.idOrNull("id")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.StorageError("提交上传响应缺少文件 ID")

        return CloudUploadResult(
            fileId = committedFileId,
            rapidUploaded = false,
            sha1 = wholeSha1,
            sizeBytes = sizeBytes,
        )
    }

    internal suspend fun computeHashes(
        openStream: () -> InputStream,
        expectedSize: Long,
        expectedSha1: String? = null,
    ): FileHashSummary = withContext(Dispatchers.IO) {
        val fileSha1 = MessageDigest.getInstance("SHA-1")
        val blockSha1 = MessageDigest.getInstance("SHA-1")
        val blockMd5 = MessageDigest.getInstance("MD5")
        val blocks = mutableListOf<BlockDigest>()
        val readBuf = ByteArray(HASH_BUFFER_SIZE)

        var totalRead = 0L
        var currentBlockBytes = 0

        openStream().use { input ->
            while (true) {
                coroutineContext.ensureActive()
                val remainingInBlock = blockSizeBytes - currentBlockBytes
                val toRead = minOf(readBuf.size, remainingInBlock)
                val n = input.read(readBuf, 0, toRead)
                if (n < 0) break
                if (n == 0) continue

                fileSha1.update(readBuf, 0, n)
                blockSha1.update(readBuf, 0, n)
                blockMd5.update(readBuf, 0, n)
                currentBlockBytes += n
                totalRead += n

                if (currentBlockBytes == blockSizeBytes) {
                    blocks.add(
                        BlockDigest(
                            sha1 = blockSha1.digest().toLowerHex(),
                            md5 = blockMd5.digest().toLowerHex(),
                            size = currentBlockBytes,
                        ),
                    )
                    blockSha1.reset()
                    blockMd5.reset()
                    currentBlockBytes = 0
                }
            }
        }

        if (currentBlockBytes > 0) {
            blocks.add(
                BlockDigest(
                    sha1 = blockSha1.digest().toLowerHex(),
                    md5 = blockMd5.digest().toLowerHex(),
                    size = currentBlockBytes,
                ),
            )
        }

        if (totalRead <= 0L) {
            throw CloudException.StorageError("文件内容为空，无法上传")
        }
        if (expectedSize > 0L && totalRead != expectedSize) {
            throw CloudException.StorageError(
                "实际流大小($totalRead)与声明大小($expectedSize)不一致，已中止上传以防顶包",
            )
        }
        val wholeSha1 = fileSha1.digest().toLowerHex()
        val expectedSha1Norm = expectedSha1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (expectedSha1Norm != null && !wholeSha1.equals(expectedSha1Norm, ignoreCase = true)) {
            throw CloudException.StorageError(
                "待上传文件内容指纹不一致（预期 $expectedSha1Norm，实际 $wholeSha1），已中止上传以防顶包",
            )
        }

        FileHashSummary(
            wholeSha1 = wholeSha1,
            totalSize = totalRead,
            blocks = blocks,
        )
    }

    internal suspend fun uploadBlocksStreaming(
        openStream: () -> InputStream,
        blocks: List<BlockDigest>,
        blockMetas: List<JsonObject>,
        nodeUrls: List<String>,
        fileMeta: String,
        totalSize: Long,
        commitMetas: Array<String>,
        onProgress: ((CloudUploadProgress) -> Unit)?,
    ) {
        val bufferCapacity = minOf(blockSizeBytes.toLong(), totalSize).toInt()
        val blockBuffer = ByteArray(bufferCapacity)
        var uploadedBytes = 0L
        var completedBlocks = 0

        withContext(Dispatchers.IO) {
            openStream().use { input ->
                for (i in blocks.indices) {
                    currentCoroutineContext().ensureActive()
                    val block = blocks[i]
                    val metaObj = blockMetas[i]
                    val isExisted = (metaObj.intOrNull("is_existed") == 1) ||
                        (metaObj.booleanOrNull("is_existed") == true)

                    if (isExisted) {
                        skipFully(input, block.size.toLong())
                        val existingCommitMeta = metaObj.stringOrNull("commit_meta")
                            ?.takeIf { it.isNotBlank() }
                            ?: throw CloudException.StorageError("已存在分块($i)缺少 commit_meta")
                        commitMetas[i] = existingCommitMeta
                        uploadedBytes += block.size
                        completedBlocks++
                        onProgress?.invoke(
                            CloudUploadProgress(
                                bytesUploaded = uploadedBytes,
                                totalBytes = totalSize,
                                completedBlocks = completedBlocks,
                                totalBlocks = blocks.size,
                            ),
                        )
                    } else {
                        if (nodeUrls.isEmpty()) {
                            throw CloudException.StorageError("KSS 响应缺少可用的 node_urls")
                        }
                        readFully(input, blockBuffer, block.size)
                        val blockMeta = metaObj.stringOrNull("block_meta")
                            ?.takeIf { it.isNotBlank() }
                            ?: throw CloudException.StorageError("分块($i)缺少 block_meta")

                        var commitMeta: String? = null
                        var lastNodeError: Throwable? = null
                        for (nodeUrl in nodeUrls) {
                            try {
                                commitMeta = uploadSingleBlock(
                                    nodeUrl = nodeUrl,
                                    fileMeta = fileMeta,
                                    blockMeta = blockMeta,
                                    blockData = blockBuffer,
                                    blockSize = block.size,
                                    blockIndex = i,
                                    totalSize = totalSize,
                                    totalBlocks = blocks.size,
                                    completedBlocksBefore = completedBlocks,
                                    uploadedBytesBefore = uploadedBytes,
                                    onProgress = onProgress,
                                )
                                break
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: CloudException.NetworkError) {
                                lastNodeError = e
                            } catch (e: CloudException.StorageError) {
                                lastNodeError = e
                                if (e.code !in 500..599) throw e
                            }
                        }
                        commitMetas[i] = commitMeta
                            ?: throw (lastNodeError ?: CloudException.StorageError("KSS 所有上传节点均失败"))
                        uploadedBytes += block.size
                        completedBlocks++
                        onProgress?.invoke(
                            CloudUploadProgress(
                                bytesUploaded = uploadedBytes,
                                totalBytes = totalSize,
                                completedBlocks = completedBlocks,
                                totalBlocks = blocks.size,
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun uploadSingleBlock(
        nodeUrl: String,
        fileMeta: String,
        blockMeta: String,
        blockData: ByteArray,
        blockSize: Int,
        blockIndex: Int,
        totalSize: Long,
        totalBlocks: Int,
        completedBlocksBefore: Int,
        uploadedBytesBefore: Long,
        onProgress: ((CloudUploadProgress) -> Unit)?,
    ): String {
        var chunkPos = 0
        var kssUploadId: String? = null
        var iterations = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            if (++iterations > MAX_CONTINUE_UPLOAD_ITERATIONS) {
                throw CloudException.StorageError("KSS 分块($blockIndex)分片上传次数超出上限")
            }
            val remaining = blockSize - chunkPos
            if (remaining <= 0) {
                throw CloudException.StorageError("KSS 分块($blockIndex)偏移越界: chunkPos=$chunkPos")
            }

            val url = buildKssChunkUrl(
                nodeUrl = nodeUrl,
                chunkPos = chunkPos,
                fileMeta = fileMeta,
                blockMeta = blockMeta,
                uploadId = kssUploadId,
            )
            val safeUrl = parseSafeHttpUrl(url, "KSS 上传节点 URL")

            // Intentionally send NO i.mi.com Cookie to KSS storage nodes; auth is via file_meta & block_meta
            val requestBody = blockData.toRequestBody(
                contentType = OCTET_STREAM_MEDIA_TYPE,
                offset = chunkPos,
                byteCount = remaining,
            )
            val kssJson = executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
                val reqBuilder = Request.Builder()
                    .url(safeUrl)
                    .post(requestBody)
                if (attempt > 0) {
                    reqBuilder.header("Connection", "close")
                }
                httpClient.newCall(reqBuilder.build()).executeCancellable { response ->
                    if (response.code != 200) {
                        throw CloudException.StorageError(
                            "KSS 上传节点返回异常 HTTP ${response.code} (block=$blockIndex)",
                            response.code,
                        )
                    }
                    MiJson.parseObject(response.body?.string().orEmpty())
                }
            }

            when (val stat = kssJson.stringOrNull("stat")) {
                "BLOCK_COMPLETED" -> {
                    return kssJson.stringOrNull("commit_meta")?.takeIf { it.isNotBlank() }
                        ?: throw CloudException.StorageError("KSS BLOCK_COMPLETED 缺少 commit_meta")
                }
                "CONTINUE_UPLOAD" -> {
                    val nextPos = kssJson.intOrNull("next_pos")
                        ?: throw CloudException.StorageError("KSS CONTINUE_UPLOAD 缺少 next_pos")
                    if (nextPos <= chunkPos || nextPos > blockSize) {
                        throw CloudException.StorageError(
                            "KSS CONTINUE_UPLOAD 返回无效 next_pos=$nextPos (chunkPos=$chunkPos, blockSize=$blockSize)",
                        )
                    }
                    kssUploadId = kssJson.stringOrNull("upload_id")?.takeIf { it.isNotBlank() }
                        ?: kssUploadId
                    if (kssUploadId.isNullOrBlank()) {
                        throw CloudException.StorageError("KSS CONTINUE_UPLOAD 缺少 upload_id")
                    }
                    chunkPos = nextPos
                    onProgress?.invoke(
                        CloudUploadProgress(
                            bytesUploaded = uploadedBytesBefore + chunkPos,
                            totalBytes = totalSize,
                            completedBlocks = completedBlocksBefore,
                            totalBlocks = totalBlocks,
                        ),
                    )
                }
                else -> {
                    throw CloudException.StorageError(
                        "KSS 分块($blockIndex)上传失败: stat=${stat ?: "UNKNOWN"}",
                    )
                }
            }
        }
    }

    internal fun buildKssChunkUrl(
        nodeUrl: String,
        chunkPos: Int,
        fileMeta: String,
        blockMeta: String,
        uploadId: String? = null,
    ): String = buildString {
        append(nodeUrl.trimEnd('/'))
        append("/upload_block_chunk?chunk_pos=")
        append(chunkPos)
        // Double '&&' intentionally matches live Xiaomi KSS web protocol (spec §5)
        append("&&file_meta=")
        append(urlEncodeQueryValue(fileMeta))
        append("&block_meta=")
        append(urlEncodeQueryValue(blockMeta))
        if (!uploadId.isNullOrBlank()) {
            append("&upload_id=")
            append(urlEncodeQueryValue(uploadId))
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val n = input.read(buffer, offset, length - offset)
            if (n < 0) {
                throw EOFException("流提前结束: 期望 $length 字节，仅读取 $offset 字节")
            }
            offset += n
        }
    }

    private fun skipFully(input: InputStream, length: Long) {
        var remaining = length
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (n < 0) {
                    throw EOFException("流提前结束，无法跳过剩余 $remaining 字节")
                }
                remaining -= n
            }
        }
    }
}
