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

    private const val FORMAT_VERSION = 3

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
            }
            historyArray.put(obj)
        }
        root.put("history", historyArray)

        return root.toString(2)
    }

    fun deserialize(rawJson: String): ParsedBackup {
        val trimmed = rawJson.trim()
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
            val lastPlayedAt = obj.optLong("lastPlayedAt", System.currentTimeMillis())
            tracks.add(TrackEntity(title = title, artist = artist, playCount = playCount, lastPlayedAt = lastPlayedAt))
        }

        val history = ArrayList<PlayLogEntry>()
        if (historyArray != null) {
            for (i in 0 until historyArray.length()) {
                val obj = historyArray.getJSONObject(i)
                val title = obj.optString("title", "").trim()
                if (title.isEmpty()) continue
                val artist = AppDatabase.sanitizeArtist(obj.optString("artist", "Artiste inconnu"))
                val durationMs = obj.optLong("durationMs", 0L)
                val playedAt = obj.optLong("playedAt", System.currentTimeMillis())
                val isPlay = obj.optInt("isPlay", 1)
                history.add(
                    PlayLogEntry(
                        title = title,
                        artist = artist,
                        durationMs = durationMs,
                        playedAt = playedAt,
                        isPlay = isPlay
                    )
                )
            }
        }

        return ParsedBackup(tracks = tracks, history = history)
    }
}