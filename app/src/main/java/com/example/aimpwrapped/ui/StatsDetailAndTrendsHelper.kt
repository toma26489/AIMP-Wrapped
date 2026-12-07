package com.example.aimpwrapped.ui

import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.data.PlayLogEntry
import com.example.aimpwrapped.data.TrackEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class EntityDetailStats(
    val title: String,
    val subtitle: String,
    val totalPlays: Int,
    val totalDurationMs: Long,
    val firstListenLabel: String,
    val bestDayPrimaryLabel: String,
    val bestDayDateLabel: String,
    val rankedTracks: List<TrackEntity>
)

data class PeriodTrendInfo(
    val badgeText: String,
    val isPositive: Boolean,
    val isNeutral: Boolean,
    val artistRankDeltas: Map<String, String>,
    val trackRankDeltas: Map<String, String>
)

object StatsDetailAndTrendsHelper {

    private fun isPlayEvent(entry: PlayLogEntry): Boolean = entry.isPlay > 0

    fun buildArtistDetail(
        artistName: String,
        allTracks: List<TrackEntity>,
        allHistory: List<PlayLogEntry>,
        sortByDuration: Boolean,
        startMs: Long = 0L,
        endMs: Long = Long.MAX_VALUE
    ): EntityDetailStats {
        val targetKey = AppDatabase.sanitizeArtist(artistName).lowercase()
        val isFilteredRange = startMs > 0L || endMs < Long.MAX_VALUE

        val matchingTracks = allTracks.filter {
            AppDatabase.sanitizeArtist(it.artist).lowercase() == targetKey
        }
        val allArtistLogs = allHistory.filter {
            AppDatabase.sanitizeArtist(it.artist).lowercase() == targetKey
        }
        val matchingLogs = if (isFilteredRange) {
            allArtistLogs.filter { it.playedAt in startMs..endMs }
        } else {
            allArtistLogs
        }

        val sortedTracks: List<TrackEntity> = if (isFilteredRange) {
            val templateByTitle = matchingTracks.associateBy { it.title.trim().lowercase() }
            data class TrackPeriodAcc(
                val displayTitle: String,
                var plays: Int,
                var durationMs: Long,
                var lastTs: Long
            )
            val byTitle = LinkedHashMap<String, TrackPeriodAcc>()
            for (log in matchingLogs) {
                val tKey = log.title.trim().lowercase()
                val acc = byTitle[tKey]
                val playInc = if (isPlayEvent(log)) 1 else 0
                if (acc == null) {
                    byTitle[tKey] = TrackPeriodAcc(
                        displayTitle = templateByTitle[tKey]?.title ?: log.title,
                        plays = playInc,
                        durationMs = log.durationMs,
                        lastTs = log.playedAt
                    )
                } else {
                    acc.plays += playInc
                    acc.durationMs += log.durationMs
                    if (log.playedAt > acc.lastTs) acc.lastTs = log.playedAt
                }
            }

            val periodEntities = byTitle.map { (tKey, acc) ->
                val base = templateByTitle[tKey]
                TrackEntity(
                    id = base?.id ?: 0L,
                    title = acc.displayTitle,
                    artist = artistName,
                    playCount = acc.plays,
                    lastPlayedAt = acc.lastTs,
                    totalDurationMs = acc.durationMs
                )
            }

            if (sortByDuration) {
                periodEntities.sortedWith(
                    compareByDescending<TrackEntity> { it.totalDurationMs }
                        .thenByDescending { it.playCount }
                )
            } else {
                periodEntities.sortedWith(
                    compareByDescending<TrackEntity> { it.playCount }
                        .thenByDescending { it.totalDurationMs }
                )
            }
        } else {
            if (sortByDuration) {
                matchingTracks.sortedWith(
                    compareByDescending<TrackEntity> { it.totalDurationMs }
                        .thenByDescending { it.playCount }
                )
            } else {
                matchingTracks.sortedWith(
                    compareByDescending<TrackEntity> { it.playCount }
                        .thenByDescending { it.totalDurationMs }
                )
            }
        }

        val totalPlays = if (!isFilteredRange && matchingTracks.isNotEmpty()) {
            matchingTracks.sumOf { it.playCount }
        } else if (matchingLogs.isNotEmpty() || isFilteredRange) {
            matchingLogs.count { isPlayEvent(it) }
        } else {
            matchingTracks.sumOf { it.playCount }
        }

        val totalDurationMs = if (!isFilteredRange && matchingTracks.isNotEmpty()) {
            matchingTracks.sumOf { it.totalDurationMs }
        } else if (matchingLogs.isNotEmpty() || isFilteredRange) {
            matchingLogs.sumOf { it.durationMs }
        } else {
            matchingTracks.sumOf { it.totalDurationMs }
        }

        val (firstLabel, bestVal, bestDate) = computeTimelineStats(matchingLogs, totalPlays, totalDurationMs)
        val trackCount = sortedTracks.size
        val sub = if (com.example.aimpwrapped.AppLocale.isRussian()) "Прослушано треков: $trackCount" else if (trackCount <= 1) com.example.aimpwrapped.AppLocale.tr("$trackCount track played", "$trackCount titre écouté") else com.example.aimpwrapped.AppLocale.tr("$trackCount tracks played", "$trackCount titres écoutés")

        return EntityDetailStats(
            title = artistName,
            subtitle = sub,
            totalPlays = totalPlays,
            totalDurationMs = totalDurationMs,
            firstListenLabel = firstLabel,
            bestDayPrimaryLabel = bestVal,
            bestDayDateLabel = bestDate,
            rankedTracks = sortedTracks
        )
    }

    fun buildTrackDetail(
        title: String,
        artistName: String,
        allTracks: List<TrackEntity>,
        allHistory: List<PlayLogEntry>
    ): EntityDetailStats {
        val artistKey = AppDatabase.sanitizeArtist(artistName).lowercase()
        val titleKey = title.trim().lowercase()

        val trackEntity = allTracks.firstOrNull {
            AppDatabase.sanitizeArtist(it.artist).lowercase() == artistKey &&
                it.title.trim().lowercase() == titleKey
        }

        val matchingLogs = allHistory.filter {
            AppDatabase.sanitizeArtist(it.artist).lowercase() == artistKey &&
                it.title.trim().lowercase() == titleKey
        }

        val totalPlays = trackEntity?.playCount ?: matchingLogs.count { isPlayEvent(it) }
        val totalDurationMs = trackEntity?.totalDurationMs ?: matchingLogs.sumOf { it.durationMs }

        val (firstLabel, bestVal, bestDate) = computeTimelineStats(matchingLogs, totalPlays, totalDurationMs)

        return EntityDetailStats(
            title = trackEntity?.title ?: title,
            subtitle = trackEntity?.artist ?: artistName,
            totalPlays = totalPlays,
            totalDurationMs = totalDurationMs,
            firstListenLabel = firstLabel,
            bestDayPrimaryLabel = bestVal,
            bestDayDateLabel = bestDate,
            rankedTracks = listOfNotNull(trackEntity)
        )
    }

    private fun computeTimelineStats(
        logs: List<PlayLogEntry>,
        fallbackPlays: Int,
        fallbackDurationMs: Long
    ): Triple<String, String, String> {
        if (logs.isEmpty()) {
            val playsStr = if (com.example.aimpwrapped.AppLocale.isRussian()) "$fallbackPlays ${com.example.aimpwrapped.AppLocale.pluralRu(fallbackPlays, "прослушивание", "прослушивания", "прослушиваний")}" else if (fallbackPlays <= 1) com.example.aimpwrapped.AppLocale.tr("$fallbackPlays play", "$fallbackPlays écoute") else com.example.aimpwrapped.AppLocale.tr("$fallbackPlays plays", "$fallbackPlays écoutes")
            return Triple(
                "—",
                "$playsStr (${WrappedPeriodCalculator.formatDuration(fallbackDurationMs)})",
                com.example.aimpwrapped.AppLocale.tr("Detailed history unavailable", "Historique détaillé indisponible", "Подробная история недоступна")
            )
        }

        val dateFmt = SimpleDateFormat("d MMM yyyy", com.example.aimpwrapped.AppLocale.locale())
        val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        var earliestTs = Long.MAX_VALUE
        data class DayAcc(val sampleTs: Long, var plays: Int, var durationMs: Long)
        val byDay = HashMap<String, DayAcc>()

        for (entry in logs) {
            val ts = entry.playedAt
            val dur = entry.durationMs
            val playInc = if (isPlayEvent(entry)) 1 else 0
            if (ts in 1 until earliestTs) {
                earliestTs = ts
            }
            val dKey = dayKeyFmt.format(Date(ts))
            val acc = byDay[dKey]
            if (acc == null) {
                byDay[dKey] = DayAcc(ts, playInc, dur)
            } else {
                acc.plays += playInc
                acc.durationMs += dur
            }
        }

        val firstLabel = if (earliestTs != Long.MAX_VALUE) dateFmt.format(Date(earliestTs)) else "—"
        val bestDay = byDay.values.maxWithOrNull(
            compareBy<DayAcc> { it.plays }.thenBy { it.durationMs }
        )

        return if (bestDay != null) {
            val effectivePlays = if (bestDay.plays > 0) bestDay.plays else 1
            val playsStr = if (com.example.aimpwrapped.AppLocale.isRussian()) "$effectivePlays ${com.example.aimpwrapped.AppLocale.pluralRu(effectivePlays, "прослушивание", "прослушивания", "прослушиваний")}" else if (effectivePlays <= 1) com.example.aimpwrapped.AppLocale.tr("$effectivePlays play", "$effectivePlays écoute") else com.example.aimpwrapped.AppLocale.tr("$effectivePlays plays", "$effectivePlays écoutes")
            Triple(
                firstLabel,
                "$playsStr • ${WrappedPeriodCalculator.formatDuration(bestDay.durationMs)}",
                com.example.aimpwrapped.AppLocale.tr("on ${dateFmt.format(Date(bestDay.sampleTs))}", "le ${dateFmt.format(Date(bestDay.sampleTs))}", "${dateFmt.format(Date(bestDay.sampleTs))}")
            )
        } else {
            Triple(firstLabel, "—", "")
        }
    }

    fun computeTrends(
        items: List<WrappedPeriodItem>,
        sortByDuration: Boolean
    ): Map<String, PeriodTrendInfo> {
        val result = HashMap<String, PeriodTrendInfo>(items.size)
        val byCategory = items.groupBy { it.range.category }

        for ((category, group) in byCategory) {
            val chronological = group.sortedBy { it.range.startMs }
            val suffix = when (category) {
                PeriodCategory.MONTH -> com.example.aimpwrapped.AppLocale.tr("vs prev. month", "vs mois préc.", "к пред. месяцу")
                PeriodCategory.SEASON -> com.example.aimpwrapped.AppLocale.tr("vs prev. season", "vs saison préc.", "к пред. сезону")
                PeriodCategory.YEAR -> com.example.aimpwrapped.AppLocale.tr("vs prev. year", "vs année préc.", "к пред. году")
            }

            for (i in chronological.indices) {
                val current = chronological[i]
                val prev = if (i > 0) chronological[i - 1] else null

                if (current.summary.totalPlays == 0) continue

                if (prev == null || prev.summary.totalPlays == 0) {
                    result[current.range.key] = PeriodTrendInfo(
                        badgeText = com.example.aimpwrapped.AppLocale.tr("★ New", "★ Nouveau", "★ Новое"),
                        isPositive = true,
                        isNeutral = false,
                        artistRankDeltas = emptyMap(),
                        trackRankDeltas = emptyMap()
                    )
                    continue
                }

                val curMetric = if (current.summary.totalDurationMs > 0L || prev.summary.totalDurationMs > 0L) {
                    current.summary.totalDurationMs.toDouble()
                } else {
                    current.summary.totalPlays.toDouble()
                }
                val prevMetric = if (current.summary.totalDurationMs > 0L || prev.summary.totalDurationMs > 0L) {
                    prev.summary.totalDurationMs.toDouble()
                } else {
                    prev.summary.totalPlays.toDouble()
                }

                val pct = if (prevMetric > 0.0) {
                    (((curMetric - prevMetric) / prevMetric) * 100.0).roundToInt()
                } else {
                    100
                }

                val (badge, pos, neu) = when {
                    pct > 0 -> Triple("↗ +$pct % $suffix", true, false)
                    pct < 0 -> Triple("↘ $pct % $suffix", false, false)
                    else -> Triple("→ ${com.example.aimpwrapped.AppLocale.tr("Stable", "Stable", "Стабильно")} $suffix", false, true)
                }

                val prevArtistsOrdered = if (sortByDuration) {
                    prev.summary.topArtists.sortedWith(
                        compareByDescending<com.example.aimpwrapped.data.ArtistStat> { it.totalDurationMs }
                            .thenByDescending { it.totalPlays }
                    )
                } else {
                    prev.summary.topArtists
                }
                val prevArtistRankMap = HashMap<String, Int>()
                prevArtistsOrdered.forEachIndexed { idx, a ->
                    prevArtistRankMap[AppDatabase.sanitizeArtist(a.artist).lowercase()] = idx + 1
                }

                val curArtistsOrdered = if (sortByDuration) {
                    current.summary.topArtists.sortedWith(
                        compareByDescending<com.example.aimpwrapped.data.ArtistStat> { it.totalDurationMs }
                            .thenByDescending { it.totalPlays }
                    )
                } else {
                    current.summary.topArtists
                }
                val artistDeltas = HashMap<String, String>()
                curArtistsOrdered.forEachIndexed { idx, a ->
                    val key = AppDatabase.sanitizeArtist(a.artist).lowercase()
                    val curRank = idx + 1
                    val oldRank = prevArtistRankMap[key]
                    artistDeltas[key] = when {
                        oldRank == null -> com.example.aimpwrapped.AppLocale.tr("★ New", "★ Nouv.", "★ Нов.")
                        oldRank > curRank -> "▲ +${oldRank - curRank}"
                        oldRank < curRank -> "▼ -${curRank - oldRank}"
                        else -> "="
                    }
                }

                val prevTracksOrdered = if (sortByDuration) {
                    prev.summary.topTracks.sortedWith(
                        compareByDescending<TrackEntity> { it.totalDurationMs }
                            .thenByDescending { it.playCount }
                    )
                } else {
                    prev.summary.topTracks
                }
                val prevTrackRankMap = HashMap<String, Int>()
                prevTracksOrdered.forEachIndexed { idx, t ->
                    val tKey = "${AppDatabase.sanitizeArtist(t.artist).lowercase()}|${t.title.trim().lowercase()}"
                    prevTrackRankMap[tKey] = idx + 1
                }

                val curTracksOrdered = if (sortByDuration) {
                    current.summary.topTracks.sortedWith(
                        compareByDescending<TrackEntity> { it.totalDurationMs }
                            .thenByDescending { it.playCount }
                    )
                } else {
                    current.summary.topTracks
                }
                val trackDeltas = HashMap<String, String>()
                curTracksOrdered.forEachIndexed { idx, t ->
                    val tKey = "${AppDatabase.sanitizeArtist(t.artist).lowercase()}|${t.title.trim().lowercase()}"
                    val curRank = idx + 1
                    val oldRank = prevTrackRankMap[tKey]
                    trackDeltas[tKey] = when {
                        oldRank == null -> com.example.aimpwrapped.AppLocale.tr("★ New", "★ Nouv.", "★ Нов.")
                        oldRank > curRank -> "▲ +${oldRank - curRank}"
                        oldRank < curRank -> "▼ -${curRank - oldRank}"
                        else -> "="
                    }
                }

                result[current.range.key] = PeriodTrendInfo(
                    badgeText = badge,
                    isPositive = pos,
                    isNeutral = neu,
                    artistRankDeltas = artistDeltas,
                    trackRankDeltas = trackDeltas
                )
            }
        }
        return result
    }
}