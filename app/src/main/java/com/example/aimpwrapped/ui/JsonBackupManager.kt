package com.example.aimpwrapped.ui

import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.data.PlayLogEntry
import com.example.aimpwrapped.data.TrackEntity
import org.json.JSONArray
import org.json.JSONObject

data class ParsedBackup(
    val tracks: List<TrackEntity>,
    val history: List<PlayLogEntry>
)

object JsonBackupManager {

    private const val FORMAT_VERSION = 4
    private const val MIN_VALID_TIMESTAMP_MS = 946_684_800_000L // 2000-01-01T00:00:00Z

    fun serialize(tracks: List<TrackEntity>, history: List<PlayLogEntry>): String {
        val root = JSONObject().apply {
            put("version", FORMAT_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("trackCount", tracks.size)
            put("historyCount", history.size)
        }

        val trackArray = JSONArray()
        for (track in tracks) {
            val obj = JSONObject().apply {
                put("title", track.title)
                put("artist", track.artist)
                put("playCount", track.playCount)
                put("lastPlayedAt", track.lastPlayedAt)
                put("totalDurationMs", track.totalDurationMs)
            }
            trackArray.put(obj)
        }
        root.put("tracks", trackArray)

        val historyArray = JSONArray()
        for (entry in history) {
            val obj = JSONObject().apply {
                put("title", entry.title)
                put("artist", entry.artist)
                put("durationMs", entry.durationMs)
                put("playedAt", entry.playedAt)
                put("isPlay", entry.isPlay)
                if (entry.latitude != null && entry.longitude != null) {
                    put("latitude", entry.latitude)
                    put("longitude", entry.longitude)
                }
                if (!entry.placeName.isNullOrBlank()) {
                    put("placeName", entry.placeName)
                }
            }
            historyArray.put(obj)
        }
        root.put("history", historyArray)

        return root.toString(2)
    }

    fun deserialize(rawJson: String): ParsedBackup {
        val trimmed = rawJson.trim()
        val now = System.currentTimeMillis()
        val tracksArray: JSONArray
        val historyArray: JSONArray?

        if (trimmed.startsWith("[")) {
            tracksArray = JSONArray(trimmed)
            historyArray = null
        } else {
            val root = JSONObject(trimmed)
            tracksArray = root.optJSONArray("tracks") ?: JSONArray()
            historyArray = root.optJSONArray("history")
        }

        val tracks = ArrayList<TrackEntity>(tracksArray.length())
        for (i in 0 until tracksArray.length()) {
            val obj = tracksArray.getJSONObject(i)
            val title = obj.optString("title", "").trim()
            if (title.isEmpty()) continue
            val artist = AppDatabase.sanitizeArtist(obj.optString("artist", "Artiste inconnu"))
            val playCount = obj.optInt("playCount", 1).coerceAtLeast(1)
            val rawLastPlayed = obj.optLong("lastPlayedAt", now)
            val lastPlayedAt = sanitizeTimestamp(rawLastPlayed, now)
            val totalDurationMs = obj.optLong("totalDurationMs", 0L).coerceAtLeast(0L)
            tracks.add(
                TrackEntity(
                    title = title,
                    artist = artist,
                    playCount = playCount,
                    lastPlayedAt = lastPlayedAt,
                    totalDurationMs = totalDurationMs
                )
            )
        }

        val history = ArrayList<PlayLogEntry>()
        if (historyArray != null) {
            for (i in 0 until historyArray.length()) {
                val obj = historyArray.getJSONObject(i)
                val title = obj.optString("title", "").trim()
                if (title.isEmpty()) continue
                val artist = AppDatabase.sanitizeArtist(obj.optString("artist", "Artiste inconnu"))
                val durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L)
                val rawPlayedAt = obj.optLong("playedAt", now)
                val playedAt = sanitizeTimestamp(rawPlayedAt, now)
                val isPlay = if (obj.optInt("isPlay", 1) == 0) 0 else 1
                val lat = if (obj.has("latitude") && !obj.isNull("latitude")) obj.optDouble("latitude") else null
                val lon = if (obj.has("longitude") && !obj.isNull("longitude")) obj.optDouble("longitude") else null
                val placeName = obj.optString("placeName", "").trim().ifEmpty { null }
                history.add(
                    PlayLogEntry(
                        title = title,
                        artist = artist,
                        durationMs = durationMs,
                        playedAt = playedAt,
                        isPlay = isPlay,
                        latitude = lat?.takeIf { !it.isNaN() },
                        longitude = lon?.takeIf { !it.isNaN() },
                        placeName = placeName
                    )
                )
            }
        }

        return ParsedBackup(tracks = tracks, history = history)
    }

    private fun sanitizeTimestamp(candidateMs: Long, fallbackMs: Long): Long {
        return if (candidateMs >= MIN_VALID_TIMESTAMP_MS && candidateMs <= fallbackMs + 86_400_000L) {
            candidateMs
        } else {
            fallbackMs
        }
    }
}