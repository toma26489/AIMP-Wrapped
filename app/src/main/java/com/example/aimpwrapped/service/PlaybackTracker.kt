package com.example.aimpwrapped.service

import android.media.session.PlaybackState
import android.os.SystemClock
import com.example.aimpwrapped.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

class PlaybackTracker(
    private val scope: CoroutineScope,
    private val onRecordPlay: (title: String, artist: String) -> Unit = { _, _ -> },
    private val onAddListeningTime: (title: String, artist: String, durationMs: Long) -> Unit = { _, _, _ -> },
    private val onRecordCompletedPlay: ((title: String, artist: String, durationMs: Long) -> Unit)? = null,
    private val resolveTrackDurationMs: (title: String, artist: String) -> Long = { _, _ -> 0L }
) {
    private var activeTrackKey: String? = null
    private var activeTitle: String = ""
    private var activeArtist: String = ""
    private var activeTrackDurationMs: Long = 0L

    private var isCurrentlyPlaying: Boolean = false
    private var hasValidatedCurrentListen: Boolean = false
    private var alreadyDispatchedDurationMs: Long = 0L

    private var lastAccountedRealtimeMs: Long = 0L
    private var currentSessionListenedMs: Long = 0L
    private var maxReachedPositionMs: Long = 0L
    private var lastObservedPositionMs: Long = -1L

    private var lastZeroTrackKey: String? = null
    private var lastZeroDurationMs: Long = 0L
    private var lastZeroRealtimeMs: Long = 0L

    private var tickerJob: Job? = null

    fun onTrackAndStateUpdate(
        title: String,
        artist: String,
        playbackState: PlaybackState?,
        trackDurationMs: Long = 0L
    ) {
        val cleanTitle = title.trim()
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        if (cleanTitle.isEmpty() || isBlockedSystemEntry(cleanTitle, cleanArtist)) {
            if (isCurrentlyPlaying) {
                accumulateRealtime(SystemClock.elapsedRealtime())
                isCurrentlyPlaying = false
            }
            finalizeCurrentSession()
            resetSessionState()
            stopTicker()
            return
        }

        val nowRealtime = SystemClock.elapsedRealtime()
        val effectiveArtist = if (
            activeTrackKey != null &&
            activeTitle.equals(cleanTitle, ignoreCase = true) &&
            cleanArtist.equals("Artiste inconnu", ignoreCase = true) &&
            activeArtist.isNotBlank() &&
            !activeArtist.equals("Artiste inconnu", ignoreCase = true)
        ) {
            activeArtist
        } else {
            cleanArtist
        }

        val newKey = buildTrackKey(cleanTitle, effectiveArtist)
        val stateCode = playbackState?.state ?: PlaybackState.STATE_NONE
        val isPlaying = stateCode == PlaybackState.STATE_PLAYING
        val positionMs = playbackState?.position ?: -1L

        if (activeTrackKey != null && activeTrackKey != newKey) {
            if (isCurrentlyPlaying) {
                accumulateRealtime(nowRealtime)
                isCurrentlyPlaying = false
            }
            finalizeCurrentSession()
            resetSessionState()
        }

        if (isPlaying) {
            if (activeTrackKey != newKey) {
                activeTrackKey = newKey
                activeTitle = cleanTitle
                activeArtist = effectiveArtist
                activeTrackDurationMs = if (trackDurationMs > 5_000L) {
                    trackDurationMs
                } else {
                    resolveTrackDurationMs(cleanTitle, effectiveArtist)
                }
                hasValidatedCurrentListen = false
                alreadyDispatchedDurationMs = 0L
                currentSessionListenedMs = 0L
                val safeStartPos = if (positionMs in 1L..10_000L) positionMs else 0L
                maxReachedPositionMs = safeStartPos
                lastObservedPositionMs = safeStartPos
            } else {
                if (isCurrentlyPlaying) {
                    accumulateRealtime(nowRealtime)
                }
                activeTitle = cleanTitle
                activeArtist = effectiveArtist
                if (trackDurationMs > 5_000L && activeTrackDurationMs <= 5_000L) {
                    activeTrackDurationMs = trackDurationMs
                }

                val jumpedBackToStart = positionMs in 0L..5_000L &&
                    lastObservedPositionMs > 15_000L &&
                    currentSessionListenedMs >= 15_000L

                if (hasValidatedCurrentListen && jumpedBackToStart) {
                    flushRemainingListeningTime(nowRealtime)
                    hasValidatedCurrentListen = false
                    alreadyDispatchedDurationMs = 0L
                    currentSessionListenedMs = 0L
                    val safePos = positionMs.coerceAtLeast(0L)
                    maxReachedPositionMs = safePos
                } else if (positionMs > maxReachedPositionMs && positionMs <= currentSessionListenedMs + 10_000L) {
                    maxReachedPositionMs = positionMs
                }

                if (positionMs >= 0L) {
                    lastObservedPositionMs = positionMs
                }
            }

            isCurrentlyPlaying = true
            lastAccountedRealtimeMs = nowRealtime
            evaluateAndCommitListenIfComplete()
            startTickerIfNeeded()
        } else {
            if (isCurrentlyPlaying) {
                accumulateRealtime(nowRealtime)
                isCurrentlyPlaying = false
                finalizeCurrentSession(nowRealtime)
            }
            if (positionMs >= 0L) {
                lastObservedPositionMs = positionMs
            }
            lastAccountedRealtimeMs = 0L
            stopTicker()
        }
    }

    fun onPlaybackStopped() {
        val nowRealtime = SystemClock.elapsedRealtime()
        if (isCurrentlyPlaying) {
            accumulateRealtime(nowRealtime)
            isCurrentlyPlaying = false
            finalizeCurrentSession(nowRealtime)
        }
        lastAccountedRealtimeMs = 0L
        stopTicker()
    }

    fun release() {
        onPlaybackStopped()
        resetSessionState()
    }

    private fun resetSessionState() {
        activeTrackKey = null
        activeTitle = ""
        activeArtist = ""
        activeTrackDurationMs = 0L
        hasValidatedCurrentListen = false
        alreadyDispatchedDurationMs = 0L
        currentSessionListenedMs = 0L
        maxReachedPositionMs = 0L
        lastObservedPositionMs = -1L
        lastAccountedRealtimeMs = 0L
    }

    private fun startTickerIfNeeded() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive && isCurrentlyPlaying) {
                delay(TICK_INTERVAL_MS)
                if (!isCurrentlyPlaying) break
                accumulateRealtime(SystemClock.elapsedRealtime())
                evaluateAndCommitListenIfComplete()
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun accumulateRealtime(nowRealtime: Long) {
        if (lastAccountedRealtimeMs <= 0L || activeTrackKey == null) {
            lastAccountedRealtimeMs = nowRealtime
            return
        }
        val rawDelta = nowRealtime - lastAccountedRealtimeMs
        lastAccountedRealtimeMs = nowRealtime

        if (rawDelta in MIN_SEGMENT_MS..MAX_SINGLE_FLUSH_MS) {
            currentSessionListenedMs += rawDelta
            maxReachedPositionMs += rawDelta
        }
    }

    private fun computeCappedRealDurationMs(): Long {
        val raw = currentSessionListenedMs.coerceAtLeast(0L)
        return if (activeTrackDurationMs > 5_000L) {
            minOf(raw, activeTrackDurationMs)
        } else {
            raw
        }
    }

    private fun evaluateAndCommitListenIfComplete() {
        if (hasValidatedCurrentListen || activeTrackKey == null || activeTitle.isBlank()) return

        if (activeTrackDurationMs <= 5_000L) {
            val resolved = resolveTrackDurationMs(activeTitle, activeArtist)
            if (resolved > 5_000L) {
                activeTrackDurationMs = resolved
            }
        }

        val effectiveProgressMs = currentSessionListenedMs

        if (activeTrackDurationMs > 5_000L) {
            val requiredMs = (activeTrackDurationMs * COMPLETION_RATIO).toLong().coerceAtLeast(MIN_VALID_PLAY_MS)
            if (effectiveProgressMs >= requiredMs) {
                hasValidatedCurrentListen = true
                lastZeroTrackKey = null
                lastZeroDurationMs = 0L
                val initialLoggedMs = computeCappedRealDurationMs()
                if (initialLoggedMs >= MIN_SEGMENT_MS) {
                    alreadyDispatchedDurationMs = initialLoggedMs
                    dispatchCompletedPlay(activeTitle, activeArtist, initialLoggedMs)
                }
            }
        } else if (effectiveProgressMs >= FALLBACK_COMPLETE_MS) {
            hasValidatedCurrentListen = true
            val initialLoggedMs = currentSessionListenedMs
            if (initialLoggedMs >= MIN_SEGMENT_MS) {
                alreadyDispatchedDurationMs = initialLoggedMs
                dispatchCompletedPlay(activeTitle, activeArtist, initialLoggedMs)
            }
        }
    }

    private fun flushRemainingListeningTime(nowRealtime: Long = SystemClock.elapsedRealtime()) {
        val trackKey = activeTrackKey ?: return
        if (!hasValidatedCurrentListen || activeTitle.isBlank()) return

        val totalCapped = computeCappedRealDurationMs()
        val extraMs = totalCapped - alreadyDispatchedDurationMs
        if (extraMs < MIN_RESIDUAL_FLUSH_MS) return

        val isDuplicateZero = lastZeroTrackKey == trackKey &&
            abs(lastZeroDurationMs - extraMs) <= 500L &&
            (nowRealtime - lastZeroRealtimeMs) <= DUPLICATE_ZERO_WINDOW_MS

        alreadyDispatchedDurationMs = totalCapped
        if (isDuplicateZero) return

        lastZeroTrackKey = trackKey
        lastZeroDurationMs = extraMs
        lastZeroRealtimeMs = nowRealtime
        onAddListeningTime(activeTitle, activeArtist, extraMs)
    }

    private fun finalizeCurrentSession(nowRealtime: Long = SystemClock.elapsedRealtime()) {
        evaluateAndCommitListenIfComplete()
        flushRemainingListeningTime(nowRealtime)
    }

    private fun dispatchCompletedPlay(title: String, artist: String, durationMs: Long) {
        val combined = onRecordCompletedPlay
        if (combined != null) {
            combined(title, artist, durationMs)
        } else {
            onRecordPlay(title, artist)
            onAddListeningTime(title, artist, durationMs)
        }
    }

    private fun buildTrackKey(title: String, artist: String): String {
        val normArtist = AppDatabase.sanitizeArtist(artist).lowercase()
        val normTitle = title.trim().lowercase()
        return "$normArtist|$normTitle"
    }

    companion object {
        private const val TICK_INTERVAL_MS = 3_000L
        private const val MIN_SEGMENT_MS = 50L
        private const val MIN_RESIDUAL_FLUSH_MS = 1_000L
        private const val MIN_VALID_PLAY_MS = 10_000L
        private const val COMPLETION_RATIO = 0.80
        private const val FALLBACK_COMPLETE_MS = 45_000L
        private const val MAX_SINGLE_FLUSH_MS = 30L * 60L * 1000L
        private const val DUPLICATE_ZERO_WINDOW_MS = 60_000L

        private val BLOCKED_PREFIXES = listOf("local://", "content://", "file://", "http://", "https://")
        private val BLOCKED_EXACT_TITLES = setOf("aimp")
        private val BLOCKED_SUBSTRING_TITLES = listOf(
            "mise à jour de la bibliothèque",
            "updating music library"
        )

        fun isBlockedSystemEntry(title: String, artist: String): Boolean {
            val lt = title.trim().lowercase()
            val la = artist.trim().lowercase()
            if (lt.isEmpty()) return true
            if (lt in BLOCKED_EXACT_TITLES) return true
            if (BLOCKED_PREFIXES.any { lt.startsWith(it) || la.startsWith(it) }) return true
            if (BLOCKED_SUBSTRING_TITLES.any { lt.contains(it) }) return true
            return false
        }
    }
}