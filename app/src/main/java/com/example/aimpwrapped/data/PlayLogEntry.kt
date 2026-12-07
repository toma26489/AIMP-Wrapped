package com.example.aimpwrapped.data

data class PlayLogEntry(
    val id: Long = 0L,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val playedAt: Long,
    val isPlay: Int = 1,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val placeName: String? = null
)

data class ListeningStatsSince(
    val totalDurationMs: Long,
    val playCount: Int
)

data class PeriodWrappedSummary(
    val periodKey: String,
    val periodLabel: String,
    val totalPlays: Int,
    val uniqueTracks: Int,
    val totalDurationMs: Long,
    val topTracks: List<TrackEntity>,
    val topArtists: List<ArtistStat>
)

data class ListeningHabits(
    val hasData: Boolean,
    val chronotypeTitle: String,
    val chronotypeSubtitle: String,
    val peakHourLabel: String,
    val favoriteDayLabel: String,
    val bestSingleDayLabel: String,
    val slotDurationsMs: List<Long>,
    val dayOfWeekDurationsMs: List<Long>
)