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
    private var initialPositionMs: Long = 0L
    private var maxReachedPositionMs: Long = 0L
    private var lastObservedPositionMs: Long = -1L

    private var tickerJob: Job? = null

    fun onTrackAndStateUpdate(
        title: String,
        artist: String,
        playbackState: PlaybackState?,
        trackDurationMs: Long = 0L
    ) {
        val cleanTitle = title.trim()
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        if (cleanTitle.isEmpty()) return

        val nowRealtime = SystemClock.elapsedRealtime()
        val newKey = buildTrackKey(cleanTitle, cleanArtist)
        val stateCode = playbackState?.state ?: PlaybackState.STATE_NONE
        val isPlaying = stateCode == PlaybackState.STATE_PLAYING
        val positionMs = playbackState?.position ?: -1L

        // 1. Changement de morceau : finaliser le morceau précédent et vider le reliquat de durée
        if (activeTrackKey != null && activeTrackKey != newKey) {
            if (isCurrentlyPlaying) {
                accumulateRealtime(nowRealtime)
            }
            finalizeCurrentSession()
            resetSessionState()
        }

        if (isPlaying) {
            if (activeTrackKey != newKey) {
                activeTrackKey = newKey
                activeTitle = cleanTitle
                activeArtist = cleanArtist
                activeTrackDurationMs = if (trackDurationMs > 5_000L) {
                    trackDurationMs
                } else {
                    resolveTrackDurationMs(cleanTitle, cleanArtist)
                }
                hasValidatedCurrentListen = false
                alreadyDispatchedDurationMs = 0L
                currentSessionListenedMs = 0L
                val safeStartPos = if (positionMs > 0L) positionMs else 0L
                initialPositionMs = safeStartPos
                maxReachedPositionMs = safeStartPos
                lastObservedPositionMs = positionMs
            } else {
                if (isCurrentlyPlaying) {
                    accumulateRealtime(nowRealtime)
                }
                activeTitle = cleanTitle
                activeArtist = cleanArtist
                if (trackDurationMs > 5_000L && activeTrackDurationMs <= 5_000L) {
                    activeTrackDurationMs = trackDurationMs
                }

                // Détection d'une boucle (Repeat 1) uniquement après avoir dépassé >= 75 % de la piste
                val nearEndThreshold = if (activeTrackDurationMs > 10_000L) {
                    (activeTrackDurationMs * 0.75).toLong()
                } else {
                    25_000L
                }
                val jumpedBackToStart = positionMs in 0L..5_000L &&
                    maxReachedPositionMs >= nearEndThreshold &&
                    currentSessionListenedMs >= nearEndThreshold

                if (hasValidatedCurrentListen && jumpedBackToStart) {
                    flushRemainingListeningTime()
                    hasValidatedCurrentListen = false
                    alreadyDispatchedDurationMs = 0L
                    currentSessionListenedMs = 0L
                    val safePos = positionMs.coerceAtLeast(0L)
                    initialPositionMs = safePos
                    maxReachedPositionMs = safePos
                } else if (positionMs > maxReachedPositionMs) {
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
            }
            if (positionMs > maxReachedPositionMs) {
                maxReachedPositionMs = positionMs
            }
            if (positionMs >= 0L) {
                lastObservedPositionMs = positionMs
            }
            finalizeCurrentSession()
            lastAccountedRealtimeMs = 0L
            stopTicker()
        }
    }

    fun onPlaybackStopped() {
        val nowRealtime = SystemClock.elapsedRealtime()
        if (isCurrentlyPlaying) {
            accumulateRealtime(nowRealtime)
            isCurrentlyPlaying = false
        }
        finalizeCurrentSession()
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
        initialPositionMs = 0L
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

        if (rawDelta in 250L..MAX_SINGLE_FLUSH_MS) {
            currentSessionListenedMs += rawDelta
            if (maxReachedPositionMs >= 0L) {
                maxReachedPositionMs += rawDelta
            }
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

        val boundedPositionProgress = minOf(
            maxReachedPositionMs,
            initialPositionMs + currentSessionListenedMs + 5_000L
        )
        val effectiveProgressMs = maxOf(currentSessionListenedMs, boundedPositionProgress)

        if (activeTrackDurationMs > 5_000L) {
            val requiredMs = (activeTrackDurationMs * COMPLETION_RATIO).toLong().coerceAtLeast(10_000L)
            if (effectiveProgressMs >= requiredMs) {
                hasValidatedCurrentListen = true
                val initialLoggedMs = computeCappedRealDurationMs()
                alreadyDispatchedDurationMs = initialLoggedMs
                dispatchCompletedPlay(activeTitle, activeArtist, initialLoggedMs)
            }
        } else if (effectiveProgressMs >= FALLBACK_COMPLETE_MS) {
            hasValidatedCurrentListen = true
            val initialLoggedMs = currentSessionListenedMs.coerceAtLeast(effectiveProgressMs)
            alreadyDispatchedDurationMs = initialLoggedMs
            dispatchCompletedPlay(activeTitle, activeArtist, initialLoggedMs)
        }
    }

    private fun flushRemainingListeningTime() {
        if (!hasValidatedCurrentListen || activeTrackKey == null || activeTitle.isBlank()) return
        val totalCapped = computeCappedRealDurationMs()
        val extraMs = totalCapped - alreadyDispatchedDurationMs
        if (extraMs >= 1_000L) {
            alreadyDispatchedDurationMs = totalCapped
            onAddListeningTime(activeTitle, activeArtist, extraMs)
        }
    }

    private fun finalizeCurrentSession() {
        evaluateAndCommitListenIfComplete()
        flushRemainingListeningTime()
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
        private const val COMPLETION_RATIO = 0.80
        private const val FALLBACK_COMPLETE_MS = 45_000L
        private const val MAX_SINGLE_FLUSH_MS = 30L * 60L * 1000L
    }
}