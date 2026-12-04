package com.example.aimpwrapped.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.aimpwrapped.ui.WrappedPeriodCalculator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class AppDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "aimp_wrapped.db", null, 4),
    TrackDao {

    private val dbLock = Any()
    private val changeTrigger = MutableStateFlow(0L)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE tracks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                playCount INTEGER NOT NULL,
                lastPlayedAt INTEGER NOT NULL,
                totalDurationMs INTEGER NOT NULL DEFAULT 0,
                UNIQUE(title, artist)
            )
            """.trimIndent()
        )
        createHistoryTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createHistoryTable(db)
            db.rawQuery(
                "SELECT title, artist, playCount, lastPlayedAt FROM tracks",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val title = cursor.getString(0)
                    val cleanArtist = sanitizeArtist(cursor.getString(1))
                    val count = cursor.getInt(2).coerceAtLeast(1)
                    val playedAt = cursor.getLong(3)

                    repeat(count) {
                        val values = ContentValues().apply {
                            put("title", title)
                            put("artist", cleanArtist)
                            put("durationMs", 0L)
                            put("playedAt", playedAt)
                            put("isPlay", 1)
                        }
                        db.insert("play_history", null, values)
                    }
                }
            }
        }
        if (oldVersion in 2..2) {
            db.execSQL("ALTER TABLE play_history ADD COLUMN isPlay INTEGER NOT NULL DEFAULT 1")
        }
        if (oldVersion < 4) {
            runCatching {
                db.execSQL("ALTER TABLE tracks ADD COLUMN totalDurationMs INTEGER NOT NULL DEFAULT 0")
            }
            rebuildTracksFromHistoryLocked(db)
        }
    }

    private fun createHistoryTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS play_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                durationMs INTEGER NOT NULL,
                playedAt INTEGER NOT NULL,
                isPlay INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_play_history_playedAt ON play_history(playedAt)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_play_history_track ON play_history(title, artist)")
    }

    fun trackDao(): TrackDao = this

    override suspend fun recordPlay(
        title: String,
        artist: String,
        timestamp: Long
    ) {
        withContext(Dispatchers.IO) {
            val cleanTitle = title.trim()
            if (cleanTitle.isEmpty()) return@withContext
            val cleanArtist = sanitizeArtist(artist)

            synchronized(dbLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val logValues = ContentValues().apply {
                        put("title", cleanTitle)
                        put("artist", cleanArtist)
                        put("durationMs", 0L)
                        put("playedAt", timestamp)
                        put("isPlay", 1)
                    }
                    db.insert("play_history", null, logValues)

                    val existing = findByTitleAndArtistLocked(db, cleanTitle, cleanArtist)
                    if (existing == null) {
                        val totalDuration = queryTrackDurationFromHistoryLocked(db, cleanTitle, cleanArtist)
                        val values = ContentValues().apply {
                            put("title", cleanTitle)
                            put("artist", cleanArtist)
                            put("playCount", 1)
                            put("lastPlayedAt", timestamp)
                            put("totalDurationMs", totalDuration)
                        }
                        db.insert("tracks", null, values)
                    } else {
                        val values = ContentValues().apply {
                            put("playCount", existing.playCount + 1)
                            put("lastPlayedAt", maxOf(existing.lastPlayedAt, timestamp))
                        }
                        db.update("tracks", values, "id = ?", arrayOf(existing.id.toString()))
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            changeTrigger.update { it + 1 }
        }
    }

    override suspend fun addListeningTime(
        title: String,
        artist: String,
        durationMs: Long,
        timestamp: Long
    ) {
        if (durationMs <= 0L) return
        withContext(Dispatchers.IO) {
            val cleanTitle = title.trim()
            if (cleanTitle.isEmpty()) return@withContext
            val cleanArtist = sanitizeArtist(artist)

            synchronized(dbLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val logValues = ContentValues().apply {
                        put("title", cleanTitle)
                        put("artist", cleanArtist)
                        put("durationMs", durationMs)
                        put("playedAt", timestamp)
                        put("isPlay", 0)
                    }
                    db.insert("play_history", null, logValues)

                    val existing = findByTitleAndArtistLocked(db, cleanTitle, cleanArtist)
                    if (existing != null) {
                        val values = ContentValues().apply {
                            put("totalDurationMs", existing.totalDurationMs + durationMs)
                        }
                        db.update("tracks", values, "id = ?", arrayOf(existing.id.toString()))
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            changeTrigger.update { it + 1 }
        }
    }

    override fun observeAllTracks(): Flow<List<TrackEntity>> =
        changeTrigger.map { queryAllTracks() }.flowOn(Dispatchers.IO)

    override fun observeTotalPlays(): Flow<Int> =
        changeTrigger.map { queryTotalPlays() }.flowOn(Dispatchers.IO)

    override fun observeUniqueTrackCount(): Flow<Int> =
        changeTrigger.map { queryUniqueTrackCount() }.flowOn(Dispatchers.IO)

    override fun observeAllArtists(): Flow<List<ArtistStat>> =
        changeTrigger.map { queryAllArtists() }.flowOn(Dispatchers.IO)

    override fun observeStatsSince(sinceMs: Long): Flow<ListeningStatsSince> =
        changeTrigger.map { queryStatsSince(sinceMs) }.flowOn(Dispatchers.IO)

    override suspend fun getListeningHabits(): ListeningHabits = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            val slotDurations = LongArray(4)
            val hourDurations = LongArray(24)
            val dayOfWeekDurations = LongArray(7)
            val dailyTotals = HashMap<String, Pair<Long, Long>>()
            val cal = Calendar.getInstance()
            val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

            var hasAnyDuration = false
            readableDatabase.rawQuery(
                "SELECT durationMs, playedAt, isPlay FROM play_history",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val duration = cursor.getLong(0)
                    val playedAt = cursor.getLong(1)
                    val isPlay = cursor.getInt(2)
                    val weight = when {
                        duration > 0L -> {
                            hasAnyDuration = true
                            duration
                        }
                        isPlay == 1 -> 1L
                        else -> 0L
                    }
                    if (weight <= 0L) continue

                    cal.timeInMillis = playedAt
                    val hour = cal.get(Calendar.HOUR_OF_DAY)
                    hourDurations[hour] += weight

                    val slotIdx = when (hour) {
                        in 6..11 -> 0
                        in 12..17 -> 1
                        in 18..22 -> 2
                        else -> 3
                    }
                    slotDurations[slotIdx] += weight

                    val dow = cal.get(Calendar.DAY_OF_WEEK)
                    val mondayBasedIdx = when (dow) {
                        Calendar.MONDAY -> 0
                        Calendar.TUESDAY -> 1
                        Calendar.WEDNESDAY -> 2
                        Calendar.THURSDAY -> 3
                        Calendar.FRIDAY -> 4
                        Calendar.SATURDAY -> 5
                        else -> 6
                    }
                    dayOfWeekDurations[mondayBasedIdx] += weight

                    val dayKey = dayKeyFmt.format(Date(playedAt))
                    val prev = dailyTotals[dayKey]
                    dailyTotals[dayKey] = Pair((prev?.first ?: 0L) + weight, playedAt)
                }
            }

            val totalWeight = slotDurations.sum()
            if (totalWeight <= 0L) {
                return@synchronized ListeningHabits(
                    hasData = false,
                    chronotypeTitle = "En attente d'écoutes",
                    chronotypeSubtitle = "Écoutez de la musique sur AIMP pour découvrir votre profil.",
                    peakHourLabel = "—",
                    favoriteDayLabel = "—",
                    bestSingleDayLabel = "—",
                    slotDurationsMs = listOf(0L, 0L, 0L, 0L),
                    dayOfWeekDurationsMs = List(7) { 0L }
                )
            }

            val bestSlot = slotDurations.indices.maxByOrNull { slotDurations[it] } ?: 0
            val slotNames = listOf(
                "Matinal (06h – 12h)",
                "Écouteur de l'après-midi (12h – 18h)",
                "Écouteur en soirée (18h – 23h)",
                "Écouteur nocturne (23h – 06h)"
            )
            val bestSlotPct = ((slotDurations[bestSlot] * 100.0) / totalWeight).toInt()

            val peakHour = hourDurations.indices.maxByOrNull { hourDurations[it] } ?: 0
            val nextHour = (peakHour + 1) % 24
            val peakHourLabel = String.format(Locale.FRENCH, "%02dh00 – %02dh00", peakHour, nextHour)

            val dayNames = listOf("Lundi", "Mardi", "Mercredi", "Jeudi", "Vendredi", "Samedi", "Dimanche")
            val bestDow = dayOfWeekDurations.indices.maxByOrNull { dayOfWeekDurations[it] } ?: 0
            val bestDowPct = ((dayOfWeekDurations[bestDow] * 100.0) / totalWeight).toInt()
            val favoriteDayLabel = "${dayNames[bestDow]} ($bestDowPct % de votre écoute)"

            val bestDayEntry = dailyTotals.values.maxByOrNull { it.first }
            val bestSingleDayLabel = if (bestDayEntry != null) {
                val dateStr = SimpleDateFormat("dd/MM/yyyy", Locale.FRENCH).format(Date(bestDayEntry.second))
                val amountStr = if (hasAnyDuration) {
                    WrappedPeriodCalculator.formatDuration(bestDayEntry.first)
                } else {
                    "${bestDayEntry.first} écoute(s)"
                }
                "$amountStr le $dateStr"
            } else {
                "—"
            }

            ListeningHabits(
                hasData = true,
                chronotypeTitle = "${slotNames[bestSlot]} • $bestSlotPct %",
                chronotypeSubtitle = "Heure de pointe : $peakHourLabel",
                peakHourLabel = peakHourLabel,
                favoriteDayLabel = favoriteDayLabel,
                bestSingleDayLabel = bestSingleDayLabel,
                slotDurationsMs = if (hasAnyDuration) slotDurations.toList() else listOf(0L, 0L, 0L, 0L),
                dayOfWeekDurationsMs = if (hasAnyDuration) dayOfWeekDurations.toList() else List(7) { 0L }
            )
        }
    }

    override suspend fun getEarliestPlayTimestamp(): Long? = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            readableDatabase.rawQuery("SELECT MIN(playedAt) FROM play_history", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }
    }

    override suspend fun getSummaryForRange(
        periodKey: String,
        periodLabel: String,
        startMs: Long,
        endMs: Long
    ): PeriodWrappedSummary = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            val db = readableDatabase
            val args = arrayOf(startMs.toString(), endMs.toString())

            var totalPlays = 0
            var totalDurationMs = 0L
            db.rawQuery(
                "SELECT COALESCE(SUM(isPlay), 0), COALESCE(SUM(durationMs), 0) FROM play_history WHERE playedAt >= ? AND playedAt < ?",
                args
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    totalPlays = cursor.getInt(0)
                    totalDurationMs = cursor.getLong(1)
                }
            }

            val topTracks = ArrayList<TrackEntity>()
            db.rawQuery(
                """
                SELECT title, artist, SUM(isPlay) AS cnt, MAX(playedAt) AS lastTs, SUM(durationMs) AS dur
                FROM play_history
                WHERE playedAt >= ? AND playedAt < ?
                GROUP BY title, artist
                HAVING SUM(isPlay) > 0
                ORDER BY cnt DESC, dur DESC, lastTs DESC, title ASC
                """.trimIndent(),
                args
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    topTracks.add(
                        TrackEntity(
                            title = cursor.getString(0),
                            artist = cursor.getString(1),
                            playCount = cursor.getInt(2),
                            lastPlayedAt = cursor.getLong(3),
                            totalDurationMs = cursor.getLong(4)
                        )
                    )
                }
            }

            val topArtists = ArrayList<ArtistStat>()
            db.rawQuery(
                """
                SELECT artist,
                       SUM(isPlay) AS totalPlays,
                       COUNT(DISTINCT CASE WHEN isPlay = 1 THEN title END) AS trackCount,
                       MAX(playedAt) AS lastTs,
                       SUM(durationMs) AS dur
                FROM play_history
                WHERE playedAt >= ? AND playedAt < ?
                GROUP BY artist
                HAVING SUM(isPlay) > 0
                ORDER BY totalPlays DESC, dur DESC, artist ASC
                """.trimIndent(),
                args
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    topArtists.add(
                        ArtistStat(
                            artist = cursor.getString(0),
                            totalPlays = cursor.getInt(1),
                            trackCount = cursor.getInt(2),
                            lastPlayedAt = cursor.getLong(3),
                            totalDurationMs = cursor.getLong(4)
                        )
                    )
                }
            }

            PeriodWrappedSummary(
                periodKey = periodKey,
                periodLabel = periodLabel,
                totalPlays = totalPlays,
                uniqueTracks = topTracks.size,
                totalDurationMs = totalDurationMs,
                topTracks = topTracks.take(25),
                topArtists = topArtists.take(15)
            )
        }
    }

    override suspend fun getAllTracksOnce(): List<TrackEntity> =
        withContext(Dispatchers.IO) { queryAllTracks() }

    override suspend fun getAllHistoryOnce(): List<PlayLogEntry> =
        withContext(Dispatchers.IO) {
            synchronized(dbLock) {
                val list = ArrayList<PlayLogEntry>()
                readableDatabase.rawQuery(
                    "SELECT id, title, artist, durationMs, playedAt, isPlay FROM play_history ORDER BY playedAt ASC",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        list.add(
                            PlayLogEntry(
                                id = cursor.getLong(0),
                                title = cursor.getString(1),
                                artist = cursor.getString(2),
                                durationMs = cursor.getLong(3),
                                playedAt = cursor.getLong(4),
                                isPlay = cursor.getInt(5)
                            )
                        )
                    }
                }
                list
            }
        }

    override suspend fun importBackup(
        tracks: List<TrackEntity>,
        history: List<PlayLogEntry>,
        replaceExisting: Boolean
    ): Int {
        return withContext(Dispatchers.IO) {
            var importedCount = 0
            synchronized(dbLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    if (replaceExisting) {
                        db.delete("tracks", null, null)
                        db.delete("play_history", null, null)
                    }

                    if (history.isNotEmpty()) {
                        for (entry in history) {
                            val cleanTitle = entry.title.trim()
                            if (cleanTitle.isEmpty()) continue
                            val cleanArtist = sanitizeArtist(entry.artist)
                            val values = ContentValues().apply {
                                put("title", cleanTitle)
                                put("artist", cleanArtist)
                                put("durationMs", entry.durationMs.coerceAtLeast(0L))
                                put("playedAt", entry.playedAt)
                                put("isPlay", if (entry.isPlay == 0) 0 else 1)
                            }
                            db.insert("play_history", null, values)
                            importedCount++
                        }
                        rebuildTracksFromHistoryLocked(db)
                    } else {
                        for (item in tracks) {
                            val cleanTitle = item.title.trim()
                            val cleanArtist = sanitizeArtist(item.artist)
                            if (cleanTitle.isEmpty() || item.playCount <= 0) continue

                            val existing = findByTitleAndArtistLocked(db, cleanTitle, cleanArtist)
                            val targetCount = if (existing == null) item.playCount else maxOf(existing.playCount, item.playCount)
                            val addedPlays = if (existing == null) item.playCount else (targetCount - existing.playCount).coerceAtLeast(0)

                            repeat(addedPlays) {
                                val logValues = ContentValues().apply {
                                    put("title", cleanTitle)
                                    put("artist", cleanArtist)
                                    put("durationMs", 0L)
                                    put("playedAt", item.lastPlayedAt)
                                    put("isPlay", 1)
                                }
                                db.insert("play_history", null, logValues)
                            }
                            importedCount++
                        }
                        rebuildTracksFromHistoryLocked(db)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            changeTrigger.update { it + 1 }
            importedCount
        }
    }

    private fun rebuildTracksFromHistoryLocked(db: SQLiteDatabase) {
        db.delete("tracks", null, null)
        db.execSQL(
            """
            INSERT INTO tracks (title, artist, playCount, totalDurationMs, lastPlayedAt)
            SELECT title, artist, SUM(isPlay), SUM(durationMs), MAX(playedAt)
            FROM play_history
            GROUP BY title, artist
            HAVING SUM(isPlay) > 0
            """.trimIndent()
        )
    }

    private fun queryTrackDurationFromHistoryLocked(
        db: SQLiteDatabase,
        title: String,
        artist: String
    ): Long {
        db.rawQuery(
            "SELECT COALESCE(SUM(durationMs), 0) FROM play_history WHERE title = ? AND artist = ?",
            arrayOf(title, artist)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    private fun findByTitleAndArtistLocked(
        db: SQLiteDatabase,
        title: String,
        artist: String
    ): TrackEntity? {
        db.rawQuery(
            "SELECT id, title, artist, playCount, lastPlayedAt, totalDurationMs FROM tracks WHERE title = ? AND artist = ? LIMIT 1",
            arrayOf(title, artist)
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return TrackEntity(
                    id = cursor.getLong(0),
                    title = cursor.getString(1),
                    artist = cursor.getString(2),
                    playCount = cursor.getInt(3),
                    lastPlayedAt = cursor.getLong(4),
                    totalDurationMs = cursor.getLong(5)
                )
            }
        }
        return null
    }

    private fun queryAllTracks(): List<TrackEntity> = synchronized(dbLock) {
        val list = ArrayList<TrackEntity>()
        readableDatabase.rawQuery(
            "SELECT id, title, artist, playCount, lastPlayedAt, totalDurationMs FROM tracks ORDER BY playCount DESC, totalDurationMs DESC, lastPlayedAt DESC, title ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    TrackEntity(
                        id = cursor.getLong(0),
                        title = cursor.getString(1),
                        artist = cursor.getString(2),
                        playCount = cursor.getInt(3),
                        lastPlayedAt = cursor.getLong(4),
                        totalDurationMs = cursor.getLong(5)
                    )
                )
            }
        }
        list
    }

    private fun queryTotalPlays(): Int = synchronized(dbLock) {
        readableDatabase.rawQuery("SELECT COALESCE(SUM(playCount), 0) FROM tracks", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun queryUniqueTrackCount(): Int = synchronized(dbLock) {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM tracks", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun queryStatsSince(sinceMs: Long): ListeningStatsSince = synchronized(dbLock) {
        readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(durationMs), 0), COALESCE(SUM(isPlay), 0) FROM play_history WHERE playedAt >= ?",
            arrayOf(sinceMs.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                ListeningStatsSince(
                    totalDurationMs = cursor.getLong(0),
                    playCount = cursor.getInt(1)
                )
            } else {
                ListeningStatsSince(0L, 0)
            }
        }
    }

    private fun queryAllArtists(): List<ArtistStat> = synchronized(dbLock) {
        val list = ArrayList<ArtistStat>()
        readableDatabase.rawQuery(
            """
            SELECT artist,
                   SUM(playCount) AS totalPlays,
                   COUNT(*) AS trackCount,
                   MAX(lastPlayedAt) AS lastPlayedAt,
                   SUM(totalDurationMs) AS totalDurationMs
            FROM tracks
            GROUP BY artist
            ORDER BY totalPlays DESC, totalDurationMs DESC, trackCount DESC, artist ASC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    ArtistStat(
                        artist = cursor.getString(0),
                        totalPlays = cursor.getInt(1),
                        trackCount = cursor.getInt(2),
                        lastPlayedAt = cursor.getLong(3),
                        totalDurationMs = cursor.getLong(4)
                    )
                )
            }
        }
        list
    }

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: AppDatabase(context).also { instance = it }
            }
        }

        fun sanitizeArtist(rawArtist: String): String {
            val trimmed = rawArtist.trim()
            if (trimmed.isEmpty()) return "Artiste inconnu"
            val separatorIndex = trimmed.indexOf(" - ")
            return if (separatorIndex > 0) {
                trimmed.substring(0, separatorIndex).trim().ifEmpty { "Artiste inconnu" }
            } else {
                trimmed
            }
        }
    }
}