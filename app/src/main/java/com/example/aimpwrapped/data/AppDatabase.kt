package com.example.aimpwrapped.data

import com.example.aimpwrapped.AppLocale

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
    SQLiteOpenHelper(context.applicationContext, "aimp_wrapped.db", null, 5),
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
        if (oldVersion < 5) {
            runCatching { db.execSQL("ALTER TABLE play_history ADD COLUMN latitude REAL") }
            runCatching { db.execSQL("ALTER TABLE play_history ADD COLUMN longitude REAL") }
            runCatching { db.execSQL("ALTER TABLE play_history ADD COLUMN placeName TEXT") }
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

    override suspend fun recordCompletedPlay(
        title: String,
        artist: String,
        durationMs: Long,
        timestamp: Long
    ) {
        recordCompletedPlayWithLocation(title, artist, durationMs, timestamp, null, null, null)
    }

    override suspend fun recordCompletedPlayWithLocation(
        title: String,
        artist: String,
        durationMs: Long,
        timestamp: Long,
        latitude: Double?,
        longitude: Double?,
        placeName: String?
    ) {
        withContext(Dispatchers.IO) {
            val cleanTitle = title.trim()
            if (cleanTitle.isEmpty()) return@withContext
            val cleanArtist = sanitizeArtist(artist)
            val safeDuration = durationMs.coerceAtLeast(0L)

            synchronized(dbLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val logValues = ContentValues().apply {
                        put("title", cleanTitle)
                        put("artist", cleanArtist)
                        put("durationMs", safeDuration)
                        put("playedAt", timestamp)
                        put("isPlay", 1)
                        if (latitude != null && longitude != null) {
                            put("latitude", latitude)
                            put("longitude", longitude)
                        }
                        if (!placeName.isNullOrBlank()) {
                            put("placeName", placeName.trim())
                        }
                    }
                    db.insert("play_history", null, logValues)

                    val existing = findByTitleAndArtistLocked(db, cleanTitle, cleanArtist)
                    if (existing == null) {
                        val values = ContentValues().apply {
                            put("title", cleanTitle)
                            put("artist", cleanArtist)
                            put("playCount", 1)
                            put("lastPlayedAt", timestamp)
                            put("totalDurationMs", safeDuration)
                        }
                        db.insert("tracks", null, values)
                    } else {
                        val values = ContentValues().apply {
                            put("playCount", existing.playCount + 1)
                            put("lastPlayedAt", maxOf(existing.lastPlayedAt, timestamp))
                            put("totalDurationMs", existing.totalDurationMs + safeDuration)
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

    override suspend fun getGeolocatedHistoryOnce(): List<PlayLogEntry> =
        withContext(Dispatchers.IO) {
            synchronized(dbLock) {
                val list = ArrayList<PlayLogEntry>()
                readableDatabase.rawQuery(
                    """
                    SELECT id, title, artist, durationMs, playedAt, isPlay, latitude, longitude, placeName
                    FROM play_history
                    WHERE isPlay = 1 AND latitude IS NOT NULL AND longitude IS NOT NULL
                    ORDER BY playedAt DESC, id DESC
                    """.trimIndent(),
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
                                isPlay = cursor.getInt(5),
                                latitude = if (cursor.isNull(6)) null else cursor.getDouble(6),
                                longitude = if (cursor.isNull(7)) null else cursor.getDouble(7),
                                placeName = if (cursor.isNull(8)) null else cursor.getString(8)
                            )
                        )
                    }
                }
                list
            }
        }

    override suspend fun recordPlay(
        title: String,
        artist: String,
        timestamp: Long
    ) {
        recordCompletedPlay(title = title, artist = artist, durationMs = 0L, timestamp = timestamp)
    }

    override suspend fun addListeningTime(
        title: String,
        artist: String,
        durationMs: Long,
        timestamp: Long
    ) {
        if (durationMs < 50L) return
        withContext(Dispatchers.IO) {
            val cleanTitle = title.trim()
            val cleanArtist = sanitizeArtist(artist)
            if (cleanTitle.isEmpty() ||
                com.example.aimpwrapped.service.PlaybackTracker.isBlockedSystemEntry(cleanTitle, cleanArtist)
            ) return@withContext

            synchronized(dbLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    if (!hasRecentPlayForZeroLocked(db, cleanTitle, cleanArtist, timestamp) ||
                        hasRecentDuplicateZeroLocked(db, cleanTitle, cleanArtist, durationMs, timestamp)
                    ) {
                        db.setTransactionSuccessful()
                        return@withContext
                    }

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
                    chronotypeTitle = AppLocale.tr("Waiting for plays", "En attente d'écoutes", "Ожидание прослушиваний"),
                    chronotypeSubtitle = AppLocale.tr("Play music on AIMP to discover your profile.", "Écoutez de la musique sur AIMP pour découvrir votre profil.", "Включите музыку в AIMP, чтобы узнать свой профиль."),
                    peakHourLabel = "—",
                    favoriteDayLabel = "—",
                    bestSingleDayLabel = "—",
                    slotDurationsMs = listOf(0L, 0L, 0L, 0L),
                    dayOfWeekDurationsMs = List(7) { 0L }
                )
            }

            val bestSlot = slotDurations.indices.maxByOrNull { slotDurations[it] } ?: 0
            val slotNames = listOf(
                AppLocale.tr("Morning listener (6 AM – 12 PM)", "Matinal (06h – 12h)", "Утренний слушатель (06:00 – 12:00)"),
                AppLocale.tr("Afternoon listener (12 PM – 6 PM)", "Écouteur de l'après-midi (12h – 18h)", "Дневной слушатель (12:00 – 18:00)"),
                AppLocale.tr("Evening listener (6 PM – 11 PM)", "Écouteur en soirée (18h – 23h)", "Вечерний слушатель (18:00 – 23:00)"),
                AppLocale.tr("Night listener (11 PM – 6 AM)", "Écouteur nocturne (23h – 06h)", "Ночной слушатель (23:00 – 06:00)")
            )
            val bestSlotPct = ((slotDurations[bestSlot] * 100.0) / totalWeight).toInt()

            val peakHour = hourDurations.indices.maxByOrNull { hourDurations[it] } ?: 0
            val nextHour = (peakHour + 1) % 24
            val peakHourLabel = if (AppLocale.isFrench()) String.format(Locale.FRENCH, "%02dh00 – %02dh00", peakHour, nextHour) else String.format(Locale.ENGLISH, "%02d:00 – %02d:00", peakHour, nextHour)

            val dayNames = when (AppLocale.getLanguage()) { AppLocale.LANG_FR -> listOf("Lundi", "Mardi", "Mercredi", "Jeudi", "Vendredi", "Samedi", "Dimanche"); AppLocale.LANG_RU -> listOf("Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота", "Воскресенье"); else -> listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday") }
            val bestDow = dayOfWeekDurations.indices.maxByOrNull { dayOfWeekDurations[it] } ?: 0
            val bestDowPct = ((dayOfWeekDurations[bestDow] * 100.0) / totalWeight).toInt()
            val favoriteDayLabel = AppLocale.tr("${dayNames[bestDow]} ($bestDowPct% of your listening)", "${dayNames[bestDow]} ($bestDowPct % de votre écoute)", "${dayNames[bestDow]} ($bestDowPct% прослушиваний)")

            val bestDayEntry = dailyTotals.values.maxByOrNull { it.first }
            val bestSingleDayLabel = if (bestDayEntry != null) {
                val dateStr = SimpleDateFormat(AppLocale.tr("MMM d, yyyy", "dd/MM/yyyy", "dd.MM.yyyy"), AppLocale.locale()).format(Date(bestDayEntry.second))
                val amountStr = if (hasAnyDuration) {
                    WrappedPeriodCalculator.formatDuration(bestDayEntry.first)
                } else {
                    AppLocale.tr("${bestDayEntry.first} play(s)", "${bestDayEntry.first} écoute(s)", "${bestDayEntry.first} ${AppLocale.pluralRu(bestDayEntry.first, "прослушивание", "прослушивания", "прослушиваний")}")
                }
                AppLocale.tr("$amountStr on $dateStr", "$amountStr le $dateStr", "$amountStr ($dateStr)")
            } else {
                "—"
            }

            ListeningHabits(
                hasData = true,
                chronotypeTitle = "${slotNames[bestSlot]} • $bestSlotPct %",
                chronotypeSubtitle = AppLocale.tr("Peak hour: $peakHourLabel", "Heure de pointe : $peakHourLabel", "Пиковый час: $peakHourLabel"),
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
                SELECT MIN(title), MIN(artist), SUM(isPlay) AS cnt, MAX(playedAt) AS lastTs, SUM(durationMs) AS dur
                FROM play_history
                WHERE playedAt >= ? AND playedAt < ?
                GROUP BY LOWER(title), LOWER(artist)
                HAVING SUM(isPlay) > 0
                ORDER BY cnt DESC, dur DESC, lastTs DESC, MIN(title) ASC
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
                SELECT MIN(artist),
                       SUM(isPlay) AS totalPlays,
                       COUNT(DISTINCT CASE WHEN isPlay = 1 THEN LOWER(title) END) AS trackCount,
                       MAX(playedAt) AS lastTs,
                       SUM(durationMs) AS dur
                FROM play_history
                WHERE playedAt >= ? AND playedAt < ?
                GROUP BY LOWER(artist)
                HAVING SUM(isPlay) > 0
                ORDER BY totalPlays DESC, dur DESC, MIN(artist) ASC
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

    override suspend fun getRecentPlays(limit: Int): List<PlayLogEntry> =
        withContext(Dispatchers.IO) {
            synchronized(dbLock) {
                val list = ArrayList<PlayLogEntry>()
                readableDatabase.rawQuery(
                    "SELECT id, title, artist, durationMs, playedAt, isPlay FROM play_history WHERE isPlay = 1 ORDER BY playedAt DESC, id DESC LIMIT ?",
                    arrayOf(limit.coerceAtLeast(1).toString())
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

    override suspend fun getAllHistoryOnce(): List<PlayLogEntry> =
        withContext(Dispatchers.IO) {
            synchronized(dbLock) {
                val list = ArrayList<PlayLogEntry>()
                readableDatabase.rawQuery(
                    "SELECT id, title, artist, durationMs, playedAt, isPlay, latitude, longitude, placeName FROM play_history ORDER BY playedAt ASC",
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
                                isPlay = cursor.getInt(5),
                                latitude = if (cursor.isNull(6)) null else cursor.getDouble(6),
                                longitude = if (cursor.isNull(7)) null else cursor.getDouble(7),
                                placeName = if (cursor.isNull(8)) null else cursor.getString(8)
                            )
                        )
                    }
                }
                list
            }
        }

    override suspend fun getHistorySinceOnce(sinceMs: Long): List<PlayLogEntry> =
        withContext(Dispatchers.IO) {
            synchronized(dbLock) {
                val list = ArrayList<PlayLogEntry>()
                readableDatabase.rawQuery(
                    "SELECT id, title, artist, durationMs, playedAt, isPlay FROM play_history WHERE playedAt >= ? ORDER BY playedAt ASC",
                    arrayOf(sinceMs.toString())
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

        // Convertir en isPlay = 1 les vraies ecoutes enregistrees par erreur avec isPlay = 0 (>= 20s, sans isPlay = 1 dans +/- 20 min)
        db.execSQL(
            """
            UPDATE play_history
            SET isPlay = 1
            WHERE isPlay = 0
              AND durationMs >= 20000
              AND NOT EXISTS (
                  SELECT 1
                  FROM play_history p
                  WHERE p.isPlay = 1
                    AND LOWER(p.title) = LOWER(play_history.title)
                    AND LOWER(p.artist) = LOWER(play_history.artist)
                    AND ABS(p.playedAt - play_history.playedAt) <= 1200000
              )
            """.trimIndent()
        )

        // Nettoyer uniquement les micro-restes orphelins (< 20s) sans aucune lecture associee
        db.execSQL(
            """
            DELETE FROM play_history
            WHERE isPlay = 0
              AND durationMs < 20000
              AND NOT EXISTS (
                  SELECT 1
                  FROM play_history p
                  WHERE p.isPlay = 1
                    AND LOWER(p.title) = LOWER(play_history.title)
                    AND LOWER(p.artist) = LOWER(play_history.artist)
                    AND ABS(p.playedAt - play_history.playedAt) <= 1200000
              )
            """.trimIndent()
        )

        db.delete("tracks", null, null)
                        db.delete("play_history", null, null)
                    }

                    if (history.isNotEmpty()) {
                        for (entry in history) {
                            val cleanTitle = entry.title.trim()
                            if (cleanTitle.isEmpty()) continue
                            val cleanArtist = sanitizeArtist(entry.artist)
                            val safeDuration = entry.durationMs.coerceAtLeast(0L)
                            val safeIsPlay = if (entry.isPlay == 0) 0 else 1

                            if (!replaceExisting && historyEntryExistsLocked(
                                    db = db,
                                    title = cleanTitle,
                                    artist = cleanArtist,
                                    playedAt = entry.playedAt,
                                    durationMs = safeDuration,
                                    isPlay = safeIsPlay
                                )
                            ) {
                                continue
                            }

                            val values = ContentValues().apply {
                                put("title", cleanTitle)
                                put("artist", cleanArtist)
                                put("durationMs", safeDuration)
                                put("playedAt", entry.playedAt)
                                put("isPlay", safeIsPlay)
                                if (entry.latitude != null && entry.longitude != null) {
                                    put("latitude", entry.latitude)
                                    put("longitude", entry.longitude)
                                }
                                if (!entry.placeName.isNullOrBlank()) {
                                    put("placeName", entry.placeName.trim())
                                }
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

                            if (addedPlays > 0) {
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

    private fun historyEntryExistsLocked(
        db: SQLiteDatabase,
        title: String,
        artist: String,
        playedAt: Long,
        durationMs: Long,
        isPlay: Int
    ): Boolean {
        db.rawQuery(
            """
            SELECT 1 FROM play_history
            WHERE LOWER(title) = LOWER(?)
              AND LOWER(artist) = LOWER(?)
              AND playedAt = ?
              AND durationMs = ?
              AND isPlay = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(title, artist, playedAt.toString(), durationMs.toString(), isPlay.toString())
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            cleanHistoryAndRebuildTracksLocked(db)
        }
    }
    private fun hasRecentPlayForZeroLocked(
        db: SQLiteDatabase,
        title: String,
        artist: String,
        timestamp: Long
    ): Boolean {
        db.rawQuery(
            """
            SELECT 1 FROM play_history
            WHERE LOWER(title) = LOWER(?)
              AND LOWER(artist) = LOWER(?)
              AND isPlay = 1
              AND ABS(? - playedAt) <= 1800000
            LIMIT 1
            """.trimIndent(),
            arrayOf(title, artist, timestamp.toString())
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun hasRecentDuplicateZeroLocked(
        db: SQLiteDatabase,
        title: String,
        artist: String,
        durationMs: Long,
        timestamp: Long
    ): Boolean {
        db.rawQuery(
            """
            SELECT 1 FROM play_history h
            WHERE LOWER(h.title) = LOWER(?)
              AND LOWER(h.artist) = LOWER(?)
              AND h.isPlay = 0
              AND ABS(h.durationMs - ?) <= 500
              AND ABS(? - h.playedAt) <= 60000
              AND NOT EXISTS (
                  SELECT 1 FROM play_history p
                  WHERE p.isPlay = 1
                    AND LOWER(p.title) = LOWER(?)
                    AND LOWER(p.artist) = LOWER(?)
                    AND p.playedAt > h.playedAt
                    AND p.playedAt <= ?
              )
            LIMIT 1
            """.trimIndent(),
            arrayOf(
                title,
                artist,
                durationMs.toString(),
                timestamp.toString(),
                title,
                artist,
                timestamp.toString()
            )
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun rebuildTracksFromHistoryLocked(db: SQLiteDatabase) {
        cleanHistoryAndRebuildTracksLocked(db)
    }

    private fun cleanHistoryAndRebuildTracksLocked(db: SQLiteDatabase) {
        db.execSQL(
            """
            DELETE FROM play_history
            WHERE TRIM(title) = ''
               OR durationMs < 50
               OR LOWER(title) LIKE 'local://%'
               OR LOWER(artist) LIKE 'local://%'
               OR LOWER(title) LIKE 'content://%'
               OR LOWER(title) LIKE 'file://%'
               OR LOWER(title) LIKE '%mise \u00e0 jour de la biblioth\u00e8que%'
               OR LOWER(title) LIKE '%updating music library%'
            """.trimIndent()
        )

        class RawRow(
            val id: Long,
            val title: String,
            val artist: String,
            val durationMs: Long,
            val playedAt: Long,
            val isPlay: Int
        )

        val rows = ArrayList<RawRow>()
        db.rawQuery(
            "SELECT id, title, artist, durationMs, playedAt, isPlay FROM play_history ORDER BY playedAt ASC, id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    RawRow(
                        id = c.getLong(0),
                        title = c.getString(1).orEmpty().trim(),
                        artist = c.getString(2).orEmpty().trim(),
                        durationMs = c.getLong(3),
                        playedAt = c.getLong(4),
                        isPlay = c.getInt(5)
                    )
                )
            }
        }

        val idsToDelete = HashSet<Long>()
        var i = 0
        while (i < rows.size) {
            val curr = rows[i]
            if (curr.isPlay == 0 && curr.durationMs <= 10_000L) {
                val burst = mutableListOf(curr)
                var j = i + 1
                while (
                    j < rows.size &&
                    rows[j].title.equals(curr.title, ignoreCase = true) &&
                    rows[j].artist.equals(curr.artist, ignoreCase = true) &&
                    rows[j].isPlay == 0 &&
                    rows[j].durationMs <= 10_000L &&
                    (rows[j].playedAt - rows[j - 1].playedAt) <= 15_000L
                ) {
                    burst.add(rows[j])
                    j++
                }

                if (
                    j < rows.size &&
                    rows[j].title.equals(curr.title, ignoreCase = true) &&
                    rows[j].artist.equals(curr.artist, ignoreCase = true) &&
                    rows[j].isPlay == 1
                ) {
                    val burstSum = burst.sumOf { it.durationMs }
                    if (burst.size >= 2 && rows[j].durationMs >= (burstSum * 1.5).toLong()) {
                        burst.forEach { idsToDelete.add(it.id) }
                        i = j + 1
                        continue
                    }
                }
            }
            i++
        }

        var lastKeptZero: RawRow? = null
        for (row in rows) {
            if (row.id in idsToDelete) continue
            if (row.isPlay == 0) {
                val prev = lastKeptZero
                if (
                    prev != null &&
                    prev.title.equals(row.title, ignoreCase = true) &&
                    prev.artist.equals(row.artist, ignoreCase = true) &&
                    kotlin.math.abs(prev.durationMs - row.durationMs) <= 500L &&
                    kotlin.math.abs(row.playedAt - prev.playedAt) <= 180_000L
                ) {
                    idsToDelete.add(row.id)
                    continue
                }
                lastKeptZero = row
            } else {
                lastKeptZero = null
            }
        }

        if (idsToDelete.isNotEmpty()) {
            idsToDelete.chunked(500).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                db.execSQL(
                    "DELETE FROM play_history WHERE id IN ($placeholders)",
                    chunk.map { it.toString() }.toTypedArray()
                )
            }
        }

        // Convertir en isPlay = 1 les vraies ecoutes enregistrees par erreur avec isPlay = 0 (>= 20s, sans isPlay = 1 dans +/- 20 min)
        db.execSQL(
            """
            UPDATE play_history
            SET isPlay = 1
            WHERE isPlay = 0
              AND durationMs >= 20000
              AND NOT EXISTS (
                  SELECT 1
                  FROM play_history p
                  WHERE p.isPlay = 1
                    AND LOWER(p.title) = LOWER(play_history.title)
                    AND LOWER(p.artist) = LOWER(play_history.artist)
                    AND ABS(p.playedAt - play_history.playedAt) <= 1200000
              )
            """.trimIndent()
        )

        // Nettoyer uniquement les micro-restes orphelins (< 20s) sans aucune lecture associee
        db.execSQL(
            """
            DELETE FROM play_history
            WHERE isPlay = 0
              AND durationMs < 20000
              AND NOT EXISTS (
                  SELECT 1
                  FROM play_history p
                  WHERE p.isPlay = 1
                    AND LOWER(p.title) = LOWER(play_history.title)
                    AND LOWER(p.artist) = LOWER(play_history.artist)
                    AND ABS(p.playedAt - play_history.playedAt) <= 1200000
              )
            """.trimIndent()
        )

        db.delete("tracks", null, null)
        db.execSQL(
            """
            INSERT INTO tracks (title, artist, playCount, totalDurationMs, lastPlayedAt)
            SELECT MIN(title), MIN(artist), SUM(isPlay), SUM(durationMs), MAX(playedAt)
            FROM play_history
            GROUP BY LOWER(title), LOWER(artist)
            HAVING SUM(isPlay) > 0
            """.trimIndent()
        )
    }

    private fun findByTitleAndArtistLocked(
        db: SQLiteDatabase,
        title: String,
        artist: String
    ): TrackEntity? {
        db.rawQuery(
            "SELECT id, title, artist, playCount, lastPlayedAt, totalDurationMs FROM tracks WHERE LOWER(title) = LOWER(?) AND LOWER(artist) = LOWER(?) LIMIT 1",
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
            SELECT MIN(artist),
                   SUM(playCount) AS totalPlays,
                   COUNT(*) AS trackCount,
                   MAX(lastPlayedAt) AS lastPlayedAt,
                   SUM(totalDurationMs) AS totalDurationMs
            FROM tracks
            GROUP BY LOWER(artist)
            ORDER BY totalPlays DESC, totalDurationMs DESC, trackCount DESC, MIN(artist) ASC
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
            if (trimmed.isEmpty() ||
                trimmed.equals("Artiste inconnu", ignoreCase = true) ||
                trimmed.equals("Unknown Artist", ignoreCase = true) ||
                trimmed.equals("Неизвестный исполнитель", ignoreCase = true)
            ) {
                return "Unknown Artist"
            }
            val separatorIndex = trimmed.indexOf(" - ")
            return if (separatorIndex > 0) {
                trimmed.substring(0, separatorIndex).trim().ifEmpty { "Unknown Artist" }
            } else {
                trimmed
            }
        }
    }
}
