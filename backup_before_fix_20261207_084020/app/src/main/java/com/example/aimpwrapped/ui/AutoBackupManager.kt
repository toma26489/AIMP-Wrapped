package com.example.aimpwrapped.ui

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.aimpwrapped.data.TrackDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AutoBackupStatus(
    val lastBackupTimestampMs: Long,
    val savedLocationMessage: String,
    val justCreatedNow: Boolean
)

object AutoBackupManager {

    private const val PREFS_NAME = "aimp_wrapped_prefs"
    private const val KEY_LAST_AUTO_BACKUP_MS = "last_weekly_auto_backup_ms"
    private const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L

    suspend fun runWeeklyBackupIfNeeded(
        context: Context,
        trackDao: TrackDao,
        force: Boolean = false
    ): AutoBackupStatus = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastMs = prefs.getLong(KEY_LAST_AUTO_BACKUP_MS, 0L)
        val now = System.currentTimeMillis()

        val tracks = trackDao.getAllTracksOnce()
        if (tracks.isEmpty()) {
            return@withContext AutoBackupStatus(
                lastBackupTimestampMs = lastMs,
                savedLocationMessage = "Sauvegarde auto hebdo : en attente de la 1re écoute",
                justCreatedNow = false
            )
        }

        if (!force && lastMs > 0L && (now - lastMs) < SEVEN_DAYS_MS) {
            val formatted = SimpleDateFormat("dd/MM/yyyy", Locale.FRENCH).format(Date(lastMs))
            return@withContext AutoBackupStatus(
                lastBackupTimestampMs = lastMs,
                savedLocationMessage = "Sauvegarde auto hebdo : $formatted (Téléchargements/AIMP Wrapped)",
                justCreatedNow = false
            )
        }

        val history = trackDao.getAllHistoryOnce()
        val jsonContent = JsonBackupManager.serialize(tracks, history)
        val dateTag = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
        val fileName = "aimp_wrapped_auto_$dateTag.json"

        saveToInternalMirror(appContext, fileName, jsonContent)
        val savedPublicly = saveToPublicDownloads(appContext, fileName, jsonContent)

        prefs.edit().putLong(KEY_LAST_AUTO_BACKUP_MS, now).apply()
        val formattedNow = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRENCH).format(Date(now))
        val folderText = if (savedPublicly) "Téléchargements/AIMP Wrapped" else "Stockage interne"

        AutoBackupStatus(
            lastBackupTimestampMs = now,
            savedLocationMessage = "Sauvegarde auto hebdo : $formattedNow ($folderText)",
            justCreatedNow = true
        )
    }

    private fun saveToInternalMirror(context: Context, fileName: String, content: String) {
        runCatching {
            val dir = File(context.filesDir, "auto_backups").apply {
                if (!exists()) mkdirs()
            }
            File(dir, fileName).writeText(content, Charsets.UTF_8)
            val existing = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
            if (existing.size > 4) {
                existing.drop(4).forEach { it.delete() }
            }
        }
    }

    private fun saveToPublicDownloads(context: Context, fileName: String, content: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/AIMP Wrapped"
                    )
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching false

                resolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                } ?: return@runCatching false

                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = File(downloadsDir, "AIMP Wrapped").apply {
                    if (!exists()) mkdirs()
                }
                File(targetDir, fileName).writeText(content, Charsets.UTF_8)
                true
            }
        }.getOrDefault(false)
    }
}