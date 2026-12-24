package com.example.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.core.BackupManager
import com.example.data.db.JarvisDatabase
import com.example.data.prefs.SettingsDataStore
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Coalesced, durable WorkManager CoroutineWorker for Auto Backup.
 * Writes verified portable archives to the user's remembered SAF folder (or private archive)
 * without ever exporting API keys or temporary chats.
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val settingsStore = SettingsDataStore(applicationContext)
        val settings = settingsStore.settingsFlow.first()
        if (!settings.autoBackupEnabled) {
            return Result.success()
        }

        val dao = JarvisDatabase.getInstance(applicationContext).jarvisDao()
        val backupManager = BackupManager(applicationContext, dao)

        val outcome = if (settings.backupFolderUri.isNotBlank()) {
            backupManager.exportArchiveToFolder(settings.backupFolderUri).map { Unit }
        } else {
            backupManager.exportArchiveToPrivateFile().map { Unit }
        }

        return outcome.fold(
            onSuccess = {
                settingsStore.update { it.copy(lastBackupAt = System.currentTimeMillis()) }
                Result.success()
            },
            onFailure = {
                if (runAttemptCount < 3) Result.retry() else Result.failure()
            }
        )
    }

    companion object {
        private const val UNIQUE_PERIODIC_NAME = "jarvis_auto_backup_periodic"
        private const val UNIQUE_COALESCED_NAME = "jarvis_auto_backup_coalesced"

        fun schedulePeriodic(context: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(UNIQUE_PERIODIC_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<BackupWorker>(6, TimeUnit.HOURS).build()
            wm.enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        fun enqueueCoalescedBackup(context: Context) {
            val request = OneTimeWorkRequestBuilder<BackupWorker>()
                .setInitialDelay(15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_COALESCED_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
