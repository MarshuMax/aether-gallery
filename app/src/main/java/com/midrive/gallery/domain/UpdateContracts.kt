package com.midrive.gallery.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: String? = null,
) : Comparable<SemVer> {

    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)

        val leftPre = preRelease
        val rightPre = other.preRelease
        if (leftPre == null && rightPre == null) return 0
        if (leftPre == null) return 1
        if (rightPre == null) return -1

        val leftTokens = tokenizePreRelease(leftPre)
        val rightTokens = tokenizePreRelease(rightPre)
        val limit = minOf(leftTokens.size, rightTokens.size)
        for (i in 0 until limit) {
            val l = leftTokens[i]
            val r = rightTokens[i]
            val lNum = l.toLongOrNull()
            val rNum = r.toLongOrNull()
            val cmp = when {
                lNum != null && rNum != null -> lNum.compareTo(rNum)
                lNum != null -> -1
                rNum != null -> 1
                else -> l.compareTo(r, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return leftTokens.size.compareTo(rightTokens.size)
    }

    companion object {
        private val SEMVER_REGEX = Regex(
            """^\s*[vV]?(\d+)\.(\d+)(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?\s*$""",
        )
        private val TOKEN_SPLIT_REGEX = Regex("""[0-9]+|[A-Za-z]+""")

        fun parseOrNull(raw: String): SemVer? {
            val match = SEMVER_REGEX.matchEntire(raw) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patchStr = match.groupValues[3]
            val patch = if (patchStr.isEmpty()) 0 else patchStr.toIntOrNull() ?: return null
            val pre = match.groupValues[4].takeIf { it.isNotEmpty() }
            if (pre != null) {
                val segments = pre.split('.')
                if (segments.any { it.isEmpty() } || pre.startsWith('-') || pre.endsWith('-') || pre.contains("--")) {
                    return null
                }
            }
            return SemVer(major = major, minor = minor, patch = patch, preRelease = pre)
        }

        fun isNewer(remoteTag: String, currentVersion: String): Boolean {
            val remote = parseOrNull(remoteTag) ?: return false
            val current = parseOrNull(currentVersion) ?: return false
            return remote > current
        }

        private fun tokenizePreRelease(pre: String): List<String> {
            val tokens = mutableListOf<String>()
            for (segment in pre.split('.', '-')) {
                if (segment.isEmpty()) continue
                val matched = TOKEN_SPLIT_REGEX.findAll(segment).map { it.value }.toList()
                if (matched.isEmpty()) {
                    tokens += segment
                } else {
                    tokens += matched
                }
            }
            return tokens
        }
    }
}

data class ReleaseApkAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val isUnsigned: Boolean = false,
)

data class AppUpdateInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val changelog: String,
    val htmlUrl: String,
    val apkAsset: ReleaseApkAsset?,
    val checksumsUrl: String?,
)

data class UpdateDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
) {
    val fraction: Float?
        get() = if (totalBytes > 0L) {
            (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}

sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data class Available(val info: AppUpdateInfo) : UpdatePhase
    data class PreparingDownload(val info: AppUpdateInfo) : UpdatePhase
    data class Downloading(val info: AppUpdateInfo, val progress: UpdateDownloadProgress) : UpdatePhase
    data class Verifying(val info: AppUpdateInfo) : UpdatePhase
    data class ReadyToInstall(
        val info: AppUpdateInfo,
        val apkFile: File,
        val sha256Verified: Boolean,
    ) : UpdatePhase
    data class AwaitingInstallPermission(
        val info: AppUpdateInfo,
        val apkFile: File,
        val sha256Verified: Boolean,
        val permissionDenied: Boolean = false,
    ) : UpdatePhase
    data class Error(
        val info: AppUpdateInfo?,
        val message: String,
        val canRetryDownload: Boolean,
    ) : UpdatePhase
}

sealed interface ManualCheckFeedback {
    data object None : ManualCheckFeedback
    data object Checking : ManualCheckFeedback
    data class UpToDate(val currentVersion: String) : ManualCheckFeedback
    data class UpdateFound(val tagName: String) : ManualCheckFeedback
    data class Failed(val message: String) : ManualCheckFeedback
}

data class AppUpdateUiState(
    val currentVersionName: String,
    val phase: UpdatePhase = UpdatePhase.Idle,
    val showDialog: Boolean = false,
    val manualFeedback: ManualCheckFeedback = ManualCheckFeedback.None,
) {
    val availableUpdateInfo: AppUpdateInfo?
        get() = when (val p = phase) {
            is UpdatePhase.Available -> p.info
            is UpdatePhase.PreparingDownload -> p.info
            is UpdatePhase.Downloading -> p.info
            is UpdatePhase.Verifying -> p.info
            is UpdatePhase.ReadyToInstall -> p.info
            is UpdatePhase.AwaitingInstallPermission -> p.info
            is UpdatePhase.Error -> p.info
            UpdatePhase.Idle -> null
        }

    val hasAvailableUpdate: Boolean
        get() = availableUpdateInfo != null
}

interface AppUpdateManagerApi {
    val uiState: StateFlow<AppUpdateUiState>
    val installRequests: Flow<File>

    fun checkForUpdateOnLaunch()
    fun checkForUpdateManually()
    fun openDialogIfAvailable()
    fun dismissDialog()
    fun startDownload()
    fun cancelDownload()
    fun onInstallPermissionRequired(info: AppUpdateInfo, apkFile: File, sha256Verified: Boolean)
    fun onInstallPermissionResult(granted: Boolean)
    fun reportInstallError(message: String)
}
