package com.midrive.gallery.data.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudException
import com.midrive.gallery.MiDriveGalleryApp
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * WorkManager backup worker.
 *
 * Strict safety invariants:
 * - ONLY uploads new `LOCAL_ONLY` items in `settings.selectedBackupBuckets`.
 * - NEVER uploads items whose SHA-1 is present in `upload_exclusion_list`.
 * - NEVER uploads files exceeding Xiaomi Drive's 4 GiB hard limit.
 * - NEVER auto-deletes any local or cloud file.
 * - Android 15 compliant: promotes to `dataSync` FGS only for user-initiated runs, catches
 *   `ForegroundServiceStartNotAllowedException`, caps each run at 45 minutes, and rethrows
 *   `CancellationException` cleanly.
 */
class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? MiDriveGalleryApp ?: return Result.failure()
        val repository = app.requireAppContainer().repositoryImpl

        if (!repository.accountState.value.isLoggedIn) {
            return Result.success()
        }

        val scope = inputData.getString(KEY_SCOPE) ?: return Result.success()
        if (scope != repository.backupScope()) return Result.success()
        val isManual = inputData.getBoolean(KEY_IS_MANUAL, false)
        val settings = repository.settings.value
        if (!isManual && !settings.autoBackupEnabled) {
            return Result.success()
        }
        if (settings.selectedBackupBuckets.isEmpty()) {
            return Result.success()
        }

        val engineMode = settings.cloudEngineMode
        val engineLabel = if (engineMode == CloudEngineMode.XIAOMI_GALLERY) {
            "小米云相册备份"
        } else {
            "小米云盘备份"
        }

        // R2-P1: Do not clobber an active foreground upload batch; retry cleanly later.
        if (!repository.tryBeginExternalUploadSession()) {
            return Result.retry()
        }

        ensureNotificationChannel()
        // Android 12+/15 restricts background FGS starts: only call setForeground for user-initiated runs.
        var usingForegroundFgs = false
        var completed = 0
        var workSuccessOrRetry = false
        try {
            if (isManual) {
                usingForegroundFgs = try {
                    setForeground(
                        createForegroundInfo(
                            title = engineLabel,
                            text = "正在扫描待备份照片与视频…",
                            progress = 0,
                            max = 0,
                        ),
                    )
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
            }

            val startElapsedMs = SystemClock.elapsedRealtime()
            // Refresh local index and SHA-1 digests so already-backed-up items are matched first.
            repository.scanLocalAndHashForAutoBackup()

            // P0-2: Gate AutoBackup on complete cloud index so unindexed cloud originals are never duplicated or shadowed.
            if (!repository.ensureCloudIndexReadyForAutoBackup()) {
                workSuccessOrRetry = true
                return Result.retry()
            }

            val candidates = repository.getAutoBackupCandidates()
            if (candidates.isEmpty()) {
                workSuccessOrRetry = true
                return Result.success()
            }

            val folderCache = HashMap<String, String>()
            var transientFailures = 0

            for ((index, item) in candidates.withIndex()) {
                if (isStopped || scope != repository.backupScope()) break
                // Respect Android 15 dataSync rolling quota (6h/24h): cap a single worker slice at 45 minutes.
                if (SystemClock.elapsedRealtime() - startElapsedMs >= MAX_RUN_DURATION_MS) {
                    break
                }
                val pct = ((index * 100) / candidates.size.coerceAtLeast(1)).coerceIn(0, 100)
                repository.reportExternalUploadBatchState(
                    completedInBatch = index,
                    totalInBatch = candidates.size,
                    currentFileName = item.displayName,
                    totalBytes = item.sizeBytes,
                )
                if (usingForegroundFgs) {
                    try {
                        setForeground(
                            createForegroundInfo(
                                title = "$engineLabel · ${index + 1}/${candidates.size} ($pct%)",
                                text = item.displayName,
                                progress = index,
                                max = candidates.size,
                            ),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        usingForegroundFgs = false
                    }
                }

                try {
                    val outcome = repository.uploadLocalUnifiedItemSerialized(
                        scope = scope,
                        item = item,
                        respectExclusionList = true,
                        folderIdCache = folderCache,
                        suppressProgressNotification = usingForegroundFgs,
                    )
                    if (outcome == UploadItemOutcome.UPLOADED || outcome == UploadItemOutcome.ALREADY_BACKED_UP) {
                        completed++
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: CloudException.Unauthorized) {
                    return Result.failure()
                } catch (_: CloudException.E2eeUnsupported) {
                    return Result.failure()
                } catch (_: CloudException.NetworkError) {
                    transientFailures++
                } catch (_: IOException) {
                    transientFailures++
                } catch (_: Exception) {
                    // Continue backing up remaining files on single-file errors.
                }
            }

            workSuccessOrRetry = true
            return if (transientFailures > 0 && completed == 0) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: CloudException.Unauthorized) {
            return Result.failure()
        } catch (_: IOException) {
            return Result.retry()
        } catch (_: Exception) {
            return Result.retry()
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                repository.finishExternalUploadSession(
                    uploadedCount = completed,
                    engineMode = engineMode,
                    notifyCompletion = workSuccessOrRetry && completed > 0,
                )
            }
        }
    }

    private fun ensureNotificationChannel() {
        runCatching {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "同步与传输实时进度",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "在通知栏实时展示上传、下载、空间释放与索引同步进度条"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun createForegroundInfo(
        title: String,
        text: String,
        progress: Int,
        max: Int,
    ): ForegroundInfo {
        val pct = if (max > 0) ((progress * 100) / max).coerceIn(0, 100) else 0
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply {
                if (max > 0) {
                    setProgress(max, progress, false)
                    setSubText("$pct%")
                } else {
                    setProgress(0, 0, true)
                }
            }
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = SyncNotificationManager.CHANNEL_PROGRESS_ID
        private const val NOTIFICATION_ID = SyncNotificationManager.NOTIFICATION_ID_AUTOBACKUP_FGS
        private const val MAX_RUN_DURATION_MS = 45L * 60L * 1000L
        private const val UNIQUE_WORK_ONCE = "midrive_auto_backup_once"
        private const val UNIQUE_WORK_PERIODIC = "midrive_auto_backup_periodic"
        private const val KEY_SCOPE = "account_engine_scope"
        private const val KEY_IS_MANUAL = "is_manual"

        fun enqueueOneTime(context: Context, wifiOnly: Boolean, scope: String) {
            val constraints = buildConstraints(wifiOnly)
            val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_SCOPE to scope, KEY_IS_MANUAL to true))
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_WORK_ONCE, ExistingWorkPolicy.KEEP, request)
        }

        fun syncPeriodicSchedule(context: Context, enabled: Boolean, wifiOnly: Boolean, scope: String?) {
            val workManager = WorkManager.getInstance(context.applicationContext)
            if (!enabled || scope == null) {
                workManager.cancelUniqueWork(UNIQUE_WORK_PERIODIC)
                return
            }
            val constraints = buildConstraints(wifiOnly)
            val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(6L, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_SCOPE to scope, KEY_IS_MANUAL to false))
                .build()
            workManager.enqueueUniquePeriodicWork(
                UNIQUE_WORK_PERIODIC,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        fun cancelAll(context: Context) {
            val workManager = WorkManager.getInstance(context.applicationContext)
            workManager.cancelUniqueWork(UNIQUE_WORK_ONCE)
            workManager.cancelUniqueWork(UNIQUE_WORK_PERIODIC)
        }

        private fun buildConstraints(wifiOnly: Boolean): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
    }
}
