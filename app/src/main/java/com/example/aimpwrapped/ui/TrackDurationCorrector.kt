package com.example.aimpwrapped.ui

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.provider.MediaStore
import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.data.TrackDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

object TrackDurationCorrector {

    private const val PREFS_DURATIONS = "aimp_known_track_durations_ms"
    private val lookupScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    private fun buildKey(title: String, artist: String): String {
        val normArtist = AppDatabase.sanitizeArtist(artist).lowercase().trim()
        val normTitle = title.trim().lowercase()
        return "$normArtist|$normTitle"
    }

    private fun normalizeLoose(text: String): String {
        return text.lowercase()
            .replace(Regex("\\.(mp3|flac|ogg|m4a|wav|opus|aac)$"), "")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
    }

    fun saveKnownDuration(context: Context, title: String, artist: String, durationMs: Long) {
        if (title.isBlank() || durationMs <= 5_000L) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_DURATIONS, Context.MODE_PRIVATE)
        val key = buildKey(title, artist)
        if (prefs.getLong(key, 0L) != durationMs) {
            prefs.edit().putLong(key, durationMs).apply()
        }
    }

    fun getKnownDuration(context: Context, title: String, artist: String): Long {
        if (title.isBlank()) return 0L
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_DURATIONS, Context.MODE_PRIVATE)
        val key = buildKey(title, artist)
        val cached = prefs.getLong(key, 0L)
        if (cached > 5_000L) return cached

        lookupScope.launch {
            val found = queryMediaStoreDuration(appCtx, title, artist)
            if (found > 5_000L) {
                prefs.edit().putLong(key, found).apply()
            }
        }
        return 0L
    }

    private fun queryMediaStoreDuration(context: Context, title: String, artist: String): Long {
        val targetTitle = normalizeLoose(title)
        val targetArtist = normalizeLoose(AppDatabase.sanitizeArtist(artist))
        if (targetTitle.isEmpty()) return 0L

        return runCatching {
            val projection = arrayOf(
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DISPLAY_NAME
            )
            var titleOnlyFallback = 0L
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val idxTitle = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val idxArtist = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val idxDur = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val idxDisp = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)

                while (cursor.moveToNext()) {
                    val dur = cursor.getLong(idxDur)
                    if (dur <= 5_000L) continue
                    val rowTitle = normalizeLoose(cursor.getString(idxTitle).orEmpty())
                    val rowDisp = normalizeLoose(cursor.getString(idxDisp).orEmpty())
                    val rowArtist = normalizeLoose(AppDatabase.sanitizeArtist(cursor.getString(idxArtist).orEmpty()))

                    val titleMatches = (rowTitle == targetTitle) ||
                        (targetTitle.length >= 4 && (rowTitle.contains(targetTitle) || rowDisp.contains(targetTitle)))
                    if (!titleMatches) continue

                    if (targetArtist.isEmpty() || targetArtist == "artiste inconnu" ||
                        rowArtist == targetArtist || rowArtist.contains(targetArtist) || targetArtist.contains(rowArtist)
                    ) {
                        return@runCatching dur
                    }
                    if (titleOnlyFallback == 0L) {
                        titleOnlyFallback = dur
                    }
                }
            }
            titleOnlyFallback
        }.getOrDefault(0L)
    }

    private fun scanDeviceAudioDurations(context: Context): Map<String, Long> {
        val map = HashMap<String, Long>()
        runCatching {
            val projection = arrayOf(
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DISPLAY_NAME
            )
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val idxTitle = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val idxArtist = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val idxDur = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val idxDisp = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)

                while (cursor.moveToNext()) {
                    val dur = cursor.getLong(idxDur)
                    if (dur <= 5_000L) continue
                    val t = normalizeLoose(cursor.getString(idxTitle).orEmpty())
                    val d = normalizeLoose(cursor.getString(idxDisp).orEmpty())
                    val a = normalizeLoose(AppDatabase.sanitizeArtist(cursor.getString(idxArtist).orEmpty()))
                    if (t.isNotEmpty()) {
                        map["$a|$t"] = dur
                        map.putIfAbsent("|$t", dur)
                    }
                    if (d.isNotEmpty()) {
                        map.putIfAbsent("|$d", dur)
                    }
                }
            }
        }

        if (map.isEmpty()) {
            runCatching {
                val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                if (musicDir != null && musicDir.exists()) {
                    val retriever = MediaMetadataRetriever()
                    musicDir.walkTopDown().maxDepth(4).filter { it.isFile }.take(400).forEach { file ->
                        val ext = file.extension.lowercase()
                        if (ext in setOf("mp3", "flac", "ogg", "m4a", "wav", "opus", "aac")) {
                            runCatching {
                                retriever.setDataSource(file.absolutePath)
                                val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                                val metaTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: file.nameWithoutExtension
                                val metaArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
                                if (dur > 5_000L) {
                                    val t = normalizeLoose(metaTitle)
                                    val a = normalizeLoose(AppDatabase.sanitizeArtist(metaArtist))
                                    if (t.isNotEmpty()) {
                                        map["$a|$t"] = dur
                                        map.putIfAbsent("|$t", dur)
                                    }
                                }
                            }
                        }
                    }
                    retriever.release()
                }
            }
        }
        return map
    }

    suspend fun recalibrateAllTracks(context: Context, trackDao: TrackDao): Int = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_DURATIONS, Context.MODE_PRIVATE)
        val deviceMap = scanDeviceAudioDurations(appCtx)
        val tracks = trackDao.getAllTracksOnce()
        if (tracks.isEmpty()) return@withContext 0

        var updatedCount = 0

        for (track in tracks) {
            if (track.playCount <= 0) continue
            val exactKey = buildKey(track.title, track.artist)
            var trackDurMs = prefs.getLong(exactKey, 0L)

            if (trackDurMs <= 5_000L) {
                val normT = normalizeLoose(track.title)
                val normA = normalizeLoose(AppDatabase.sanitizeArtist(track.artist))
                trackDurMs = deviceMap["$normA|$normT"]
                    ?: deviceMap["|$normT"]
                    ?: deviceMap.entries.firstOrNull { (k, _) ->
                        val partT = k.substringAfter('|')
                        normT.length >= 4 && partT.isNotEmpty() && (partT.contains(normT) || normT.contains(partT))
                    }?.value
                    ?: 0L
                if (trackDurMs > 5_000L) {
                    prefs.edit().putLong(exactKey, trackDurMs).apply()
                }
            }

            if (trackDurMs > 5_000L) {
                val expectedTotalMs = track.playCount.toLong() * trackDurMs
                val deltaMs = expectedTotalMs - track.totalDurationMs
                if (abs(deltaMs) > 15_000L && deltaMs > 0L) {
                    runCatching {
                        val ts = if (track.lastPlayedAt > 0L) track.lastPlayedAt else System.currentTimeMillis()
                        trackDao.addListeningTime(track.title, track.artist, deltaMs, ts)
                        updatedCount++
                    }
                }
            }
        }

        updatedCount
    }
}