package com.midrive.core.micloud.model

import kotlinx.serialization.Serializable

/**
 * Persisted Xiaomi Cloud credentials.
 * [passToken] has a ~30-day rolling TTL and silently refreshes [serviceToken] (~15-min TTL).
 */
@Serializable
data class MiAuthSession(
    val userId: String,
    val serviceToken: String,
    val passToken: String? = null,
    val deviceId: String,
    val deviceFingerprint: String,
    val slh: String? = null,
    val ph: String? = null,
    val serviceTokenIssuedAtMs: Long = System.currentTimeMillis(),
) {
    val hasLongLivedToken: Boolean
        get() = !passToken.isNullOrBlank()

    override fun toString(): String =
        "MiAuthSession(userId=$userId, serviceToken=<redacted>, hasPassToken=$hasLongLivedToken, " +
            "deviceId=$deviceId, serviceTokenIssuedAtMs=$serviceTokenIssuedAtMs)"
}

@Serializable
data class CloudQuota(
    val totalBytes: Long,
    val usedBytes: Long,
    val driveUsedBytes: Long = 0L,
    val galleryUsedBytes: Long = 0L,
    val e2eeEnabled: Boolean = false,
) {
    val availableBytes: Long
        get() = (totalBytes - usedBytes).coerceAtLeast(0L)
}

@Serializable
enum class CloudRecordType(val wireValue: String) {
    FOLDER("folder"),
    PIC("pic"),
    VIDEO("video"),
    AUDIO("audio"),
    DOC("doc"),
    OTHER("other");

    companion object {
        fun fromWire(value: String?): CloudRecordType =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: OTHER
    }
}

@Serializable
enum class CloudEngineMode {
    XIAOMI_GALLERY,
    XIAOMI_DRIVE,
}

@Serializable
data class CloudItem(
    val id: String,
    val parentId: String,
    val name: String,
    val type: CloudRecordType,
    val sizeBytes: Long,
    val sha1: String?,
    val extension: String?,
    val createTimeMs: Long,
    val modifyTimeMs: Long,
    val localCreateTimeMs: Long? = null,
    val localModifyTimeMs: Long? = null,
    val revision: String? = null,
    val thumbnailUrl: String? = null,
    val mimeType: String? = null,
) {
    val isFolder: Boolean get() = type == CloudRecordType.FOLDER
    val isMedia: Boolean get() = type == CloudRecordType.PIC || type == CloudRecordType.VIDEO
}

@Serializable
data class CloudListPage(
    val items: List<CloudItem>,
    val hasMore: Boolean,
    val totalCount: Long,
)

@Serializable
data class CloudTrashItem(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val type: CloudRecordType,
    val extension: String?,
    val modifyTimeMs: Long,
)

@Serializable
data class CloudTrashPage(
    val items: List<CloudTrashItem>,
    val hasMore: Boolean,
    val nextCursor: String?,
)

@Serializable
data class CloudDownloadSpec(
    val url: String,
    val postFormMeta: String? = null,
    val expireAtMs: Long? = null,
) {
    override fun toString(): String = "CloudDownloadSpec(<redacted>)"
    val usesPostBody: Boolean get() = !postFormMeta.isNullOrEmpty()
}

@Serializable
data class CloudUploadResult(
    val fileId: String,
    val rapidUploaded: Boolean,
    val sha1: String,
    val sizeBytes: Long,
)

data class CloudUploadProgress(
    val bytesUploaded: Long,
    val totalBytes: Long,
    val completedBlocks: Int,
    val totalBlocks: Int,
) {
    val fraction: Float
        get() = if (totalBytes <= 0L) 0f else (bytesUploaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}

@Serializable
data class CloudBatchFailure(
    val recordId: String,
    val errCode: Int,
    val message: String? = null,
)

@Serializable
data class CloudBatchOpResult(
    val succeededIds: List<String>,
    val failures: List<CloudBatchFailure>,
) {
    val allSucceeded: Boolean get() = failures.isEmpty()
}

/** Login flow models */
data class LoginBootstrapParams(
    val sign: String,
    val qs: String,
    val callback: String,
    val serviceParam: String,
    val sid: String,
)

data class QrLoginChallenge(
    val qrContentUrl: String,
    val longPollUrl: String,
    val timeoutSec: Int,
)

data class SmsChallengeResult(
    val codeLength: Int,
    val cooldownSec: Int,
    val captchaUrl: String?,
)

data class CloudDeleteTarget(
    val id: String,
    val type: CloudRecordType,
)

sealed class CloudException(
    message: String,
    val code: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class Unauthorized(message: String = "小米云会话已过期，请重新登录") : CloudException(message, 401)
    class E2eeUnsupported(message: String = "账号已开启端到端加密(高级数据保护)，暂不支持明文接口读写") : CloudException(message)
    class InvalidName(message: String) : CloudException(message, 10002)
    class InvalidParams(message: String, code: Int = 10008) : CloudException(message, code)
    class NotFound(message: String) : CloudException(message, 11002)
    class NameConflict(message: String) : CloudException(message, 11005)
    class FileTooLarge(message: String = "小米云盘单文件上限为 4 GB") : CloudException(message)
    class StorageError(message: String, code: Int = 50005) : CloudException(message, code)
    class VerificationRequired(val notificationUrl: String, message: String = "需要安全验证") : CloudException(message)
    class NetworkError(message: String, cause: Throwable? = null) : CloudException(message, cause = cause)
    class ApiError(code: Int, message: String) : CloudException(message, code)
}
