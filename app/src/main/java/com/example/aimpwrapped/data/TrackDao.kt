package com.example.aimpwrapped.data

import kotlinx.coroutines.flow.Flow

interface TrackDao {
    suspend fun recordPlay(title: String, artist: String, timestamp: Long)
    suspend fun addListeningTime(title: String, artist: String, durationMs: Long, timestamp: Long)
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
    suspend fun getAllHistoryOnce(): List<PlayLogEntry>
    suspend fun importBackup(
        tracks: List<TrackEntity>,
        history: List<PlayLogEntry>,
        replaceExisting: Boolean
    ): Int


    fun observeHistorySince(since: Long): kotlinx.coroutines.flow.Flow<List<PlayLogEntry>> =
        kotlinx.coroutines.flow.flow {
            observeTotalPlays().collect {
                val filtered = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    getAllHistoryOnce().filter { entry -> entry.playedAt >= since }
                }
                emit(filtered)
            }
        }
}