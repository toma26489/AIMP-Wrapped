package com.example.aimpwrapped.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

interface TrackDao {
    suspend fun recordPlay(title: String, artist: String, timestamp: Long)
    suspend fun addListeningTime(title: String, artist: String, durationMs: Long, timestamp: Long)
    suspend fun recordCompletedPlay(title: String, artist: String, durationMs: Long, timestamp: Long)
    suspend fun recordCompletedPlayWithLocation(
        title: String,
        artist: String,
        durationMs: Long,
        timestamp: Long,
        latitude: Double?,
        longitude: Double?,
        placeName: String?
    ) {
        recordCompletedPlay(title, artist, durationMs, timestamp)
    }
    suspend fun getGeolocatedHistoryOnce(): List<PlayLogEntry> = emptyList()
    fun observeAllTracks(): Flow<List<TrackEntity>>
    fun observeTotalPlays(): Flow<Int>
    fun observeUniqueTrackCount(): Flow<Int>
    fun observeAllArtists(): Flow<List<ArtistStat>>
    fun observeStatsSince(sinceMs: Long): Flow<ListeningStatsSince>
    suspend fun getListeningHabits(): ListeningHabits
    suspend fun getEarliestPlayTimestamp(): Long?
    suspend fun getSummaryForRange(
        periodKey: String,
        periodLabel: String,
        startMs: Long,
        endMs: Long
    ): PeriodWrappedSummary
    suspend fun getAllTracksOnce(): List<TrackEntity>
    suspend fun getRecentPlays(limit: Int = 10): List<PlayLogEntry>
    suspend fun getAllHistoryOnce(): List<PlayLogEntry>
    suspend fun getHistorySinceOnce(sinceMs: Long): List<PlayLogEntry>
    suspend fun importBackup(
        tracks: List<TrackEntity>,
        history: List<PlayLogEntry>,
        replaceExisting: Boolean
    ): Int

    fun observeHistorySince(since: Long): Flow<List<PlayLogEntry>> =
        flow {
            observeTotalPlays().collect {
                val filtered = withContext(Dispatchers.IO) {
                    getHistorySinceOnce(since)
                }
                emit(filtered)
            }
        }
}
