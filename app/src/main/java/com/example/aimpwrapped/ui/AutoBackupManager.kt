package com.example.aimpwrapped.ui

import android.content.ContentUris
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
                savedLocationMessage = com.example.aimpwrapped.AppLocale.tr("Weekly auto backup: waiting for 1st play", "Sauvegarde auto hebdo : en attente de la 1re écoute", "Автосохранение раз в неделю: ожидание 1-го трека"),
                justCreatedNow = false
            )
        }

        if (!force && lastMs > 0L && (now - lastMs) < SEVEN_DAYS_MS) {
            val formatted = SimpleDateFormat(com.example.aimpwrapped.AppLocale.tr("MMM d, yyyy", "dd/MM/yyyy", "dd.MM.yyyy"), com.example.aimpwrapped.AppLocale.locale()).format(Date(lastMs))
            return@withContext AutoBackupStatus(
                lastBackupTimestampMs = lastMs,
                savedLocationMessage = com.example.aimpwrapped.AppLocale.tr("Weekly auto backup: $formatted (Downloads/AIMP Wrapped)", "Sauvegarde auto hebdo : $formatted (Téléchargements/AIMP Wrapped)", "Автосохранение: $formatted (Загрузки/AIMP Wrapped)"),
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
        val formattedNow = SimpleDateFormat(com.example.aimpwrapped.AppLocale.tr("MMM d, yyyy HH:mm", "dd/MM/yyyy HH:mm", "dd.MM.yyyy HH:mm"), com.example.aimpwrapped.AppLocale.locale()).format(Date(now))
        val folderText = if (savedPublicly) com.example.aimpwrapped.AppLocale.tr("Downloads/AIMP Wrapped", "Téléchargements/AIMP Wrapped", "Загрузки/AIMP Wrapped") else com.example.aimpwrapped.AppLocale.tr("Internal storage", "Stockage interne", "Внутренняя память")

        AutoBackupStatus(
            lastBackupTimestampMs = now,
            savedLocationMessage = com.example.aimpwrapped.AppLocale.tr("Weekly auto backup: $formattedNow ($folderText)", "Sauvegarde auto hebdo : $formattedNow ($folderText)", "Автосохранение: $formattedNow ($folderText)"),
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
                val resolver = context.contentResolver
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/AIMP Wrapped/"

                // Supprime l'éventuelle sauvegarde du même jour pour éviter les doublons (1), (2)...
                runCatching {
                    resolver.query(
                        collection,
                        arrayOf(MediaStore.Downloads._ID),
                        "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?",
                        arrayOf(fileName, relativePath),
                        null
                    )?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getLong(0)
                            val existingUri = ContentUris.withAppendedId(collection, id)
                            resolver.delete(existingUri, null, null)
                        }
                    }
                }

                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/AIMP Wrapped"
                    )
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values)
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
