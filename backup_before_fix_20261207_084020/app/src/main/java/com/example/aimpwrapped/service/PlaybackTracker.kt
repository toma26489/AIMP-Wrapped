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
    private val onAddListeningTime: (title: String, artist: String, durationMs: Long) -> Unit,
    private val resolveTrackDurationMs: (title: String, artist: String) -> Long = { _, _ -> 0L }
) {
    private var activeTrackKey: String? = null
    private var activeTitle: String = ""
    private var activeArtist: String = ""
    private var activeTrackDurationMs: Long = 0L

    private var isCurrentlyPlaying: Boolean = false
    private var hasValidatedCurrentListen: Boolean = false

    private var lastAccountedRealtimeMs: Long = 0L
    private var currentSessionListenedMs: Long = 0L
    private var maxReachedPositionMs: Long = 0L

    private var tickerJob: Job? = null

    fun onTrackAndStateUpdate(
        title: String,
        artist: String,
        playbackState: PlaybackState?,
        trackDurationMs: Long = 0L
    ) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim().ifEmpty { "Artiste inconnu" }
        if (cleanTitle.isEmpty()) return

        val nowRealtime = SystemClock.elapsedRealtime()
        val newKey = buildTrackKey(cleanTitle, cleanArtist)
        val stateCode = playbackState?.state ?: PlaybackState.STATE_NONE
        val isPlaying = stateCode == PlaybackState.STATE_PLAYING
        val positionMs = playbackState?.position ?: -1L

        // 1. Changement de morceau : finaliser et valider le morceau précédent s'il a été écouté jusqu'au bout
        if (activeTrackKey != null && activeTrackKey != newKey) {
            if (isCurrentlyPlaying) {
                accumulateRealtime(nowRealtime)
            }
            evaluateAndCommitListenIfComplete()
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
                currentSessionListenedMs = 0L
                maxReachedPositionMs = if (positionMs > 0L) positionMs else 0L
            } else {
                if (isCurrentlyPlaying) {
                    accumulateRealtime(nowRealtime)
                }
                activeTitle = cleanTitle
                activeArtist = cleanArtist
                if (trackDurationMs > 5_000L && activeTrackDurationMs <= 5_000L) {
                    activeTrackDurationMs = trackDurationMs
                }

                // Détection d'une boucle (Repeat 1) après avoir terminé l'écoute précédente
                val restartedAfterCompletion = hasValidatedCurrentListen &&
                    positionMs in 0L..4_999L &&
                    maxReachedPositionMs >= 30_000L

                if (restartedAfterCompletion) {
                    hasValidatedCurrentListen = false
                    currentSessionListenedMs = 0L
                    maxReachedPositionMs = positionMs.coerceAtLeast(0L)
                } else if (positionMs > maxReachedPositionMs) {
                    maxReachedPositionMs = positionMs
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
            evaluateAndCommitListenIfComplete()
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
        evaluateAndCommitListenIfComplete()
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
        currentSessionListenedMs = 0L
        maxReachedPositionMs = 0L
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

    private fun evaluateAndCommitListenIfComplete() {
        if (hasValidatedCurrentListen || activeTrackKey == null || activeTitle.isBlank()) return

        if (activeTrackDurationMs <= 5_000L) {
            val resolved = resolveTrackDurationMs(activeTitle, activeArtist)
            if (resolved > 5_000L) {
                activeTrackDurationMs = resolved
            }
        }

        val effectiveProgressMs = maxOf(currentSessionListenedMs, maxReachedPositionMs)

        if (activeTrackDurationMs > 5_000L) {
            // Condition d'écoute complète : >= 80 % de la durée réelle du morceau
            val requiredMs = (activeTrackDurationMs * COMPLETION_RATIO).toLong().coerceAtLeast(10_000L)
            if (effectiveProgressMs >= requiredMs) {
                hasValidatedCurrentListen = true
                onRecordPlay(activeTitle, activeArtist)
                // Crédit exact de 100 % de la durée du titre (ex: 3 écoutes × 4 min = 12 min)
                onAddListeningTime(activeTitle, activeArtist, activeTrackDurationMs)
            }
        } else {
            // Repli uniquement si la durée du fichier est totalement introuvable (ex: flux radio)
            if (effectiveProgressMs >= FALLBACK_COMPLETE_MS) {
                hasValidatedCurrentListen = true
                onRecordPlay(activeTitle, activeArtist)
                onAddListeningTime(activeTitle, activeArtist, effectiveProgressMs)
            }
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