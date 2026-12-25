package com.itachi.android.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.itachi.android.ItachiApp
import java.io.File
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Innovation #4: Daily WAL-checkpointed SQLite backup retaining the latest 7 rolling copies
 * (mirrors Windows ITACHI `Program.cs` Care loop).
 */
class DailyBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = runCatching {
        val app = applicationContext as? ItachiApp ?: return Result.success()
        val backupDir = File(applicationContext.filesDir, "backups").apply { mkdirs() }
        val todayFile = File(backupDir, "itachi-${LocalDate.now()}.db")
        app.container.db.backupTo(todayFile)

        // Retain latest 7 backups
        val all = backupDir.listFiles()?.filter { it.isFile && it.name.endsWith(".db") }
            ?.sortedByDescending { it.name }.orEmpty()
        all.drop(7).forEach { it.delete() }
        Result.success()
    }.getOrElse { Result.retry() }

    companion object {
        private const val WORK_NAME = "itachi_daily_wal_backup"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<DailyBackupWorker>(24, TimeUnit.HOURS).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}
