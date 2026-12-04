package com.example.aimpwrapped.service

import android.media.session.PlaybackState
import android.os.SystemClock
import com.example.aimpwrapped.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class PlaybackTracker(
    private val scope: CoroutineScope,
    private val onRecordPlay: (title: String, artist: String) -> Unit,
    private val onAddListeningTime: (title: String, artist: String, durationMs: Long) -> Unit
) {
    private data class TrackKey(val title: String, val artist: String)

    private var currentTrack: TrackKey? = null
    private var recordedForCurrentSession: Boolean = false
    private var wasPlaying: Boolean = false
    private var lastTickElapsedMs: Long = 0L
    private var lastKnownPositionMs: Long = 0L
    private var lastUpdateElapsedMs: Long = 0L

    private var thirtySecJob: Job? = null
    private var tickerJob: Job? = null

    fun onTrackAndStateUpdate(
        title: String,
        artist: String,
        playbackState: PlaybackState?,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        val cleanArtist = AppDatabase.sanitizeArtist(artist)

        val key = TrackKey(cleanTitle, cleanArtist)
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING

        val reportedPos = playbackState?.position ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN
        val hasValidPos = reportedPos != PlaybackState.PLAYBACK_POSITION_UNKNOWN && reportedPos >= 0L
        val effectivePos = if (hasValidPos && playbackState != null) {
            if (isPlaying && playbackState.lastPositionUpdateTime > 0L) {
                val delta = (nowElapsedMs - playbackState.lastPositionUpdateTime).coerceAtLeast(0L)
                val speed = if (playbackState.playbackSpeed > 0f) playbackState.playbackSpeed else 1f
                reportedPos + (delta * speed).toLong()
            } else {
                reportedPos
            }
        } else {
            0L
        }

        if (currentTrack != key) {
            flushElapsedTime(nowElapsedMs)
            cancelJobs()
            currentTrack = key
            recordedForCurrentSession = false
            wasPlaying = isPlaying
            lastTickElapsedMs = if (isPlaying) nowElapsedMs else 0L
            lastKnownPositionMs = if (hasValidPos) effectivePos else 0L
            lastUpdateElapsedMs = nowElapsedMs

            if (isPlaying) {
                startThirtySecondJob(key)
                startTickerJob()
            }
            return
        }

        val previousEstimatedPos = if (wasPlaying) {
            lastKnownPositionMs + (nowElapsedMs - lastUpdateElapsedMs).coerceAtLeast(0L)
        } else {
            lastKnownPositionMs
        }

        val restartedFromBeginning = hasValidPos &&
            effectivePos <= RESTART_START_THRESHOLD_MS &&
            previousEstimatedPos >= RESTART_MIN_PREVIOUS_POS_MS &&
            effectivePos < previousEstimatedPos - RESTART_MIN_DROP_MS

        if (restartedFromBeginning) {
            flushElapsedTime(nowElapsedMs)
            thirtySecJob?.cancel()
            thirtySecJob = null
            recordedForCurrentSession = false
        }

        lastKnownPositionMs = if (hasValidPos) effectivePos else previousEstimatedPos
        lastUpdateElapsedMs = nowElapsedMs

        if (isPlaying) {
            if (!wasPlaying) {
                wasPlaying = true
                lastTickElapsedMs = nowElapsedMs
            }
            if (!recordedForCurrentSession && thirtySecJob?.isActive != true) {
                startThirtySecondJob(key)
            }
            if (tickerJob?.isActive != true) {
                startTickerJob()
            }
        } else {
            if (wasPlaying) {
                flushElapsedTime(nowElapsedMs)
                wasPlaying = false
            }
            lastTickElapsedMs = 0L
            cancelJobs()
        }
    }

    fun onPlaybackStopped() {
        flushElapsedTime(SystemClock.elapsedRealtime())
        wasPlaying = false
        lastTickElapsedMs = 0L
        cancelJobs()
    }

    fun release() {
        flushElapsedTime(SystemClock.elapsedRealtime())
        wasPlaying = false
        lastTickElapsedMs = 0L
        cancelJobs()
    }

    private fun flushElapsedTime(nowElapsedMs: Long) {
        val track = currentTrack ?: return
        if (!wasPlaying || lastTickElapsedMs <= 0L) return
        val delta = (nowElapsedMs - lastTickElapsedMs).coerceAtLeast(0L)
        lastTickElapsedMs = nowElapsedMs
        if (delta in 1L..MAX_SINGLE_CHUNK_MS) {
            onAddListeningTime(track.title, track.artist, delta)
        }
    }

    private fun startThirtySecondJob(targetKey: TrackKey) {
        thirtySecJob?.cancel()
        thirtySecJob = scope.launch {
            delay(REQUIRED_CONSECUTIVE_PLAY_MS)
            if (currentTrack == targetKey && wasPlaying && !recordedForCurrentSession) {
                recordedForCurrentSession = true
                onRecordPlay(targetKey.title, targetKey.artist)
            }
        }
    }

    private fun startTickerJob() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                delay(FLUSH_INTERVAL_MS)
                flushElapsedTime(SystemClock.elapsedRealtime())
            }
        }
    }

    private fun cancelJobs() {
        thirtySecJob?.cancel()
        thirtySecJob = null
        tickerJob?.cancel()
        tickerJob = null
    }

    companion object {
        private const val REQUIRED_CONSECUTIVE_PLAY_MS = 30_000L
        private const val FLUSH_INTERVAL_MS = 5_000L
        private const val MAX_SINGLE_CHUNK_MS = 60_000L
        private const val RESTART_START_THRESHOLD_MS = 3_500L
        private const val RESTART_MIN_PREVIOUS_POS_MS = 10_000L
        private const val RESTART_MIN_DROP_MS = 5_000L
    }
}