package com.midrive.gallery.data.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.domain.DeleteExecutionResult
import com.midrive.gallery.domain.DeleteMode
import com.midrive.gallery.domain.DeleteProgressPhase
import com.midrive.gallery.domain.DeleteProgressSnapshot
import com.midrive.gallery.domain.MediaCounts
import com.midrive.gallery.domain.SyncProgressSnapshot
import com.midrive.gallery.ui.MainActivity
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure JVM-testable progress & chart math shared by UI progress cards, bar charts, and notifications.
 */
object SyncProgressCalculator {

    /**
     * Computes overall upload batch progress in `[0f, 1f]` combining completed items with
     * fractional byte progress of the currently uploading item.
     */
    fun overallUploadFraction(
        completedInBatch: Int,
        totalInBatch: Int,
        currentFileFraction: Float,
    ): Float {
        if (totalInBatch <= 0) return currentFileFraction.coerceIn(0f, 1f)
        val clampedDone = completedInBatch.coerceIn(0, totalInBatch)
        val inFlight = if (clampedDone < totalInBatch) currentFileFraction.coerceIn(0f, 1f) else 0f
        return ((clampedDone + inFlight) / totalInBatch.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Computes cloud protection coverage ratio (`(both + cloudOnly) / all`) in `[0f, 1f]`.
     */
    fun cloudBackupCoverageFraction(counts: MediaCounts): Float {
        if (counts.allCount <= 0) return 0f
        return ((counts.bothCount + counts.cloudOnlyCount).toFloat() / counts.allCount.toFloat())
            .coerceIn(0f, 1f)
    }

    /**
     * Resolves a single headline progress fraction (`null` = indeterminate) for active tasks.
     */
    fun activeTaskFraction(
        sync: SyncProgressSnapshot,
        deleteProgress: DeleteProgressSnapshot?,
    ): Float? = when {
        deleteProgress != null && deleteProgress.total > 0 ->
            (deleteProgress.completed.toFloat() / deleteProgress.total.toFloat()).coerceIn(0f, 1f)
        sync.isUploading -> overallUploadFraction(
            completedInBatch = sync.uploadCompletedInBatch,
            totalInBatch = sync.uploadTotalInBatch,
            currentFileFraction = sync.currentUploadProgress,
        )
        sync.isDownloading -> if (sync.currentDownloadTotalBytes > 0L || sync.currentDownloadProgress > 0f) {
            sync.currentDownloadProgress.coerceIn(0f, 1f)
        } else {
            null
        }
        sync.isHashing && sync.totalLocalToHash > 0 ->
            (sync.hashedCount.toFloat() / sync.totalLocalToHash.toFloat()).coerceIn(0f, 1f)
        sync.isBackfillingCloud && sync.cloudBackfillTotalEstimate > 0 ->
            (sync.syncedCloudCount.toFloat() / sync.cloudBackfillTotalEstimate.toFloat()).coerceIn(0f, 1f)
        else -> null
    }

    fun formatCompactBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }
}

/**
 * Throttled Android Notification Shade progress reporter for Aether uploads, downloads,
 * batch local space release, SHA-1 hashing, and cloud library backfill.
 *
 * Uses dedicated IDs per task and separate progress vs completion result IDs so concurrent
 * tasks or completion banners never overwrite each other.
 */
class SyncNotificationManager(context: Context) {

    private val appContext = context.applicationContext
    private val notificationManager = NotificationManagerCompat.from(appContext)
    private val lastNotifyAtElapsedMs = ConcurrentHashMap<Int, Long>()

    @Volatile
    private var channelsEnsured = false

    fun hasNotificationPermission(): Boolean = hasNotificationPermission(appContext)

    fun showUploadProgress(
        engineMode: CloudEngineMode,
        completedInBatch: Int,
        totalInBatch: Int,
        currentFileName: String?,
        currentFileProgress: Float,
        currentBytes: Long,
        totalBytes: Long,
        force: Boolean = false,
    ) {
        if (!canPost(NOTIFICATION_ID_UPLOAD, force)) return
        ensureChannels()
        val serviceName = engineDisplayName(engineMode)
        val overall = SyncProgressCalculator.overallUploadFraction(
            completedInBatch = completedInBatch,
            totalInBatch = totalInBatch,
            currentFileFraction = currentFileProgress,
        )
        val pct = (overall * 100f).toInt().coerceIn(0, 100)
        val currentIdx = (completedInBatch + 1).coerceAtMost(totalInBatch.coerceAtLeast(1))
        val title = if (totalInBatch > 1) {
            "正在上传至$serviceName · $currentIdx/$totalInBatch ($pct%)"
        } else {
            "正在上传至$serviceName · $pct%"
        }
        val fileLabel = currentFileName?.takeIf { it.isNotBlank() } ?: "照片"
        val bytesSuffix = if (totalBytes > 0L) {
            " · ${SyncProgressCalculator.formatCompactBytes(currentBytes)} / ${SyncProgressCalculator.formatCompactBytes(totalBytes)}"
        } else {
            ""
        }
        val content = "$fileLabel$bytesSuffix"

        val notification = baseProgressBuilder(title = title, content = content, smallIcon = android.R.drawable.stat_sys_upload)
            .setProgress(1000, (overall * 1000f).toInt().coerceIn(0, 1000), false)
            .setSubText("$pct%")
            .build()
        safeNotify(NOTIFICATION_ID_UPLOAD, notification)
    }

    fun cancelUploadProgressNotification() {
        lastNotifyAtElapsedMs.remove(NOTIFICATION_ID_UPLOAD)
        safeCancel(NOTIFICATION_ID_UPLOAD)
    }

    fun showUploadComplete(
        engineMode: CloudEngineMode,
        uploadedCount: Int,
        skippedSlimCount: Int = 0,
        errorMessage: String? = null,
    ) {
        cancelUploadProgressNotification()
        if (!hasNotificationPermission()) {
            return
        }
        ensureChannels()
        val serviceName = engineDisplayName(engineMode)
        val title: String
        val content: String
        when {
            errorMessage != null && uploadedCount == 0 -> {
                title = "${serviceName}上传未完成"
                content = errorMessage
            }
            uploadedCount > 0 && skippedSlimCount > 0 -> {
                title = "${serviceName}上传完成（已拦截 $skippedSlimCount 个缩略图）"
                content = "已安全上传 $uploadedCount 项原件，自动跳过 $skippedSlimCount 个官方缩略图防止重复"
            }
            uploadedCount > 0 -> {
                title = "${serviceName}上传完成"
                content = "已成功备份 $uploadedCount 项至$serviceName"
            }
            else -> return
        }
        val notification = baseResultBuilder(
            title = title,
            content = content,
            smallIcon = android.R.drawable.stat_sys_upload_done,
        ).build()
        safeNotify(NOTIFICATION_ID_UPLOAD_RESULT, notification)
    }

    fun showDownloadProgress(
        fileName: String,
        progress: Float,
        downloadedBytes: Long,
        totalBytes: Long,
        force: Boolean = false,
    ) {
        if (!canPost(NOTIFICATION_ID_DOWNLOAD, force)) return
        ensureChannels()
        val indeterminate = totalBytes <= 0L && progress <= 0f
        val pct = (progress * 100f).toInt().coerceIn(0, 100)
        val title = if (indeterminate) "正在下载云端原图…" else "正在下载云端原图 · $pct%"
        val content = if (totalBytes > 0L) {
            "$fileName · ${SyncProgressCalculator.formatCompactBytes(downloadedBytes)} / ${SyncProgressCalculator.formatCompactBytes(totalBytes)}"
        } else {
            fileName
        }
        val notification = baseProgressBuilder(
            title = title,
            content = content,
            smallIcon = android.R.drawable.stat_sys_download,
        )
            .setProgress(1000, (progress * 1000f).toInt().coerceIn(0, 1000), indeterminate)
            .apply { if (!indeterminate) setSubText("$pct%") }
            .build()
        safeNotify(NOTIFICATION_ID_DOWNLOAD, notification)
    }

    fun cancelDownloadProgressNotification() {
        lastNotifyAtElapsedMs.remove(NOTIFICATION_ID_DOWNLOAD)
        safeCancel(NOTIFICATION_ID_DOWNLOAD)
    }

    fun showDownloadComplete(fileName: String, errorMessage: String? = null) {
        cancelDownloadProgressNotification()
        if (!hasNotificationPermission()) {
            return
        }
        ensureChannels()
        val title = if (errorMessage == null) "原图已下载到本地" else "原图下载失败"
        val content = errorMessage ?: "已无损还原：$fileName"
        val notification = baseResultBuilder(
            title = title,
            content = content,
            smallIcon = android.R.drawable.stat_sys_download_done,
        ).build()
        safeNotify(NOTIFICATION_ID_DOWNLOAD_RESULT, notification)
    }

    fun showReleaseProgress(snapshot: DeleteProgressSnapshot, force: Boolean = false) {
        if (!canPost(NOTIFICATION_ID_RELEASE, force)) return
        ensureChannels()
        val pct = if (snapshot.total > 0) {
            ((snapshot.completed * 100) / snapshot.total).coerceIn(0, 100)
        } else {
            0
        }
        val phaseTitle = when (snapshot.phase) {
            DeleteProgressPhase.VERIFYING_CLOUD -> "正在核验云端原件"
            DeleteProgressPhase.RELEASING_LOCAL -> "正在释放手机空间"
            DeleteProgressPhase.DELETING_CLOUD -> "正在删除云端副本"
            DeleteProgressPhase.FINALIZING -> "正在刷新相册索引"
        }
        val countPart = if (snapshot.total > 0) " · ${snapshot.completed}/${snapshot.total} ($pct%)" else "…"
        val freedPart = if (snapshot.freedBytes > 0L) {
            "已腾出 ${SyncProgressCalculator.formatCompactBytes(snapshot.freedBytes)}"
        } else {
            null
        }
        val filePart = snapshot.currentFileName?.takeIf { it.isNotBlank() }
        val content = listOfNotNull(freedPart, filePart).joinToString(" · ").ifBlank { "请稍候…" }

        val notification = baseProgressBuilder(
            title = "$phaseTitle$countPart",
            content = content,
            smallIcon = android.R.drawable.ic_menu_delete,
        )
            .setProgress(snapshot.total.coerceAtLeast(1), snapshot.completed.coerceIn(0, snapshot.total.coerceAtLeast(1)), snapshot.total <= 0)
            .apply { if (snapshot.total > 0) setSubText("$pct%") }
            .build()
        safeNotify(NOTIFICATION_ID_RELEASE, notification)
    }

    fun showReleaseComplete(result: DeleteExecutionResult.Completed) {
        cancelReleaseNotification()
        if (!hasNotificationPermission()) {
            return
        }
        ensureChannels()
        val title = when (result.mode) {
            DeleteMode.LOCAL_ONLY -> if (result.usedNativeCloudRelease) "本地空间释放完成" else "本地副本清理完成"
            DeleteMode.CLOUD_ONLY -> "云端副本删除完成"
            DeleteMode.BOTH -> "双端删除完成"
        }
        val parts = mutableListOf<String>()
        parts.add("已处理 ${result.succeededCount} 项")
        if (result.freedBytes > 0L) {
            parts.add("腾出 ${SyncProgressCalculator.formatCompactBytes(result.freedBytes)}")
        }
        if (result.cancelledRemainingCount > 0) {
            parts.add("已停止剩余 ${result.cancelledRemainingCount} 项")
        }
        val notification = baseResultBuilder(
            title = title,
            content = parts.joinToString(" · "),
            smallIcon = android.R.drawable.stat_sys_download_done,
        ).build()
        safeNotify(NOTIFICATION_ID_RELEASE_RESULT, notification)
    }

    fun cancelReleaseNotification() {
        lastNotifyAtElapsedMs.remove(NOTIFICATION_ID_RELEASE)
        safeCancel(NOTIFICATION_ID_RELEASE)
    }

    fun showHashingProgress(hashed: Int, total: Int, force: Boolean = false) {
        if (total < 10) return
        if (!canPost(NOTIFICATION_ID_HASHING, force)) return
        ensureChannels()
        val pct = ((hashed * 100) / total.coerceAtLeast(1)).coerceIn(0, 100)
        val notification = baseProgressBuilder(
            title = "Rust 硬件校验去重指纹 · $pct%",
            content = "已完成 $hashed / $total 项本地媒体指纹比对",
            smallIcon = android.R.drawable.stat_notify_sync,
        )
            .setProgress(total, hashed.coerceIn(0, total), false)
            .setSubText("$pct%")
            .build()
        safeNotify(NOTIFICATION_ID_HASHING, notification)
    }

    fun cancelHashingNotification() {
        lastNotifyAtElapsedMs.remove(NOTIFICATION_ID_HASHING)
        safeCancel(NOTIFICATION_ID_HASHING)
    }

    fun showBackfillProgress(
        engineMode: CloudEngineMode,
        syncedCount: Int,
        estimatedTotal: Int,
        force: Boolean = false,
    ) {
        if (!canPost(NOTIFICATION_ID_BACKFILL, force)) return
        ensureChannels()
        val serviceName = engineDisplayName(engineMode)
        val determinate = estimatedTotal > 0 && estimatedTotal >= syncedCount
        val pct = if (determinate) ((syncedCount * 100) / estimatedTotal).coerceIn(0, 100) else 0
        val title = if (determinate) {
            "正在同步${serviceName}索引 · $pct%"
        } else {
            "正在后台同步${serviceName}索引…"
        }
        val content = if (determinate) {
            "已索引 $syncedCount / $estimatedTotal 项云端照片与视频"
        } else {
            "已索引 $syncedCount 项云端照片与视频"
        }
        val notification = baseProgressBuilder(
            title = title,
            content = content,
            smallIcon = android.R.drawable.stat_notify_sync,
        )
            .setProgress(if (determinate) estimatedTotal else 0, if (determinate) syncedCount else 0, !determinate)
            .apply { if (determinate) setSubText("$pct%") }
            .build()
        safeNotify(NOTIFICATION_ID_BACKFILL, notification)
    }

    fun cancelBackfillNotification() {
        lastNotifyAtElapsedMs.remove(NOTIFICATION_ID_BACKFILL)
        safeCancel(NOTIFICATION_ID_BACKFILL)
    }

    private fun canPost(notificationId: Int, force: Boolean): Boolean {
        if (!hasNotificationPermission()) return false
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            val prev = lastNotifyAtElapsedMs[notificationId] ?: 0L
            if (prev > 0L && now - prev < THROTTLE_MS) return false
        }
        lastNotifyAtElapsedMs[notificationId] = now
        return true
    }

    private fun ensureChannels() {
        if (channelsEnsured) return
        runCatching {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS_ID,
                "同步与传输实时进度",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "在通知栏实时展示上传、下载、空间释放与索引同步进度条"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            val resultChannel = NotificationChannel(
                CHANNEL_RESULT_ID,
                "任务完成提醒",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "上传、下载或批量释放本地空间完成后的汇总提醒"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(progressChannel)
            manager.createNotificationChannel(resultChannel)
            channelsEnsured = true
        }
    }

    private fun baseProgressBuilder(
        title: String,
        content: String,
        smallIcon: Int,
    ): NotificationCompat.Builder =
        NotificationCompat.Builder(appContext, CHANNEL_PROGRESS_ID)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .apply { launchMainPendingIntentOrNull()?.let { setContentIntent(it) } }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)

    private fun baseResultBuilder(
        title: String,
        content: String,
        smallIcon: Int,
    ): NotificationCompat.Builder =
        NotificationCompat.Builder(appContext, CHANNEL_RESULT_ID)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .apply { launchMainPendingIntentOrNull()?.let { setContentIntent(it) } }
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

    private fun launchMainPendingIntentOrNull(): PendingIntent? = runCatching {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        PendingIntent.getActivity(
            appContext,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }.getOrNull()

    private fun safeNotify(id: Int, notification: android.app.Notification) {
        try {
            notificationManager.notify(id, notification)
        } catch (_: SecurityException) {
            // User revoked POST_NOTIFICATIONS runtime permission.
        } catch (_: Throwable) {
            // Never fail a storage/sync operation because of OEM notification manager quirks.
        }
    }

    private fun safeCancel(id: Int) {
        runCatching { notificationManager.cancel(id) }
    }

    private fun engineDisplayName(mode: CloudEngineMode): String = when (mode) {
        CloudEngineMode.XIAOMI_GALLERY -> "小米云相册"
        CloudEngineMode.XIAOMI_DRIVE -> "小米云盘"
    }

    companion object {
        const val CHANNEL_PROGRESS_ID = "aether_task_progress"
        const val CHANNEL_RESULT_ID = "aether_task_result"

        // Live progress notification IDs
        const val NOTIFICATION_ID_UPLOAD = 2001
        const val NOTIFICATION_ID_RELEASE = 2002
        const val NOTIFICATION_ID_DOWNLOAD = 2003
        const val NOTIFICATION_ID_HASHING = 2004
        const val NOTIFICATION_ID_BACKFILL = 2005
        const val NOTIFICATION_ID_AUTOBACKUP_FGS = 2010

        // Separate completion banner IDs (never clobbered by concurrent progress updates)
        const val NOTIFICATION_ID_UPLOAD_RESULT = 2101
        const val NOTIFICATION_ID_RELEASE_RESULT = 2102
        const val NOTIFICATION_ID_DOWNLOAD_RESULT = 2103

        private const val THROTTLE_MS = 250L

        fun hasNotificationPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
