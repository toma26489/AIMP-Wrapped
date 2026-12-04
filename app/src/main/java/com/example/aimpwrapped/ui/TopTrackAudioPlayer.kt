package com.example.aimpwrapped.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.example.aimpwrapped.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class AudioPlaybackUiState(
    val activeTrackKey: String? = null,
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val currentPositionMs: Int = 0,
    val durationMs: Int = 0
)

object TopTrackAudioPlayer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaPlayer: MediaPlayer? = null
    private var progressJob: Job? = null
    private var fadeJob: Job? = null

    val playbackStateFlow = MutableStateFlow(AudioPlaybackUiState())

    fun buildTrackKey(title: String, artist: String): String {
        return "${AppDatabase.sanitizeArtist(artist).lowercase()}|${title.trim().lowercase()}"
    }

    fun toggleTrack(
        context: Context,
        title: String,
        artist: String,
        startAtHook: Boolean = true
    ): Boolean {
        val key = buildTrackKey(title, artist)
        val current = playbackStateFlow.value

        if (current.activeTrackKey == key && mediaPlayer != null) {
            if (current.isPlaying) {
                pause()
            } else {
                resume()
            }
            return true
        }

        stop()
        val uri = LocalAudioArtResolver.findAudioUriForTrack(context, title, artist) ?: return false

        return runCatching {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(context.applicationContext, uri)
                setVolume(0f, 0f)
                setOnPreparedListener { mp ->
                    val total = mp.duration.coerceAtLeast(0)
                    if (startAtHook && total > 50_000) {
                        mp.seekTo(25_000)
                    }
                    mp.start()
                    playbackStateFlow.value = AudioPlaybackUiState(
                        activeTrackKey = key,
                        title = title,
                        artist = artist,
                        isPlaying = true,
                        currentPositionMs = mp.currentPosition,
                        durationMs = total
                    )
                    startFadeIn(mp)
                    startProgressUpdater(key, title, artist)
                }
                setOnCompletionListener {
                    stop()
                }
                setOnErrorListener { _, _, _ ->
                    stop()
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
            playbackStateFlow.value = AudioPlaybackUiState(
                activeTrackKey = key,
                title = title,
                artist = artist,
                isPlaying = true,
                currentPositionMs = 0,
                durationMs = 0
            )
            true
        }.getOrElse {
            stop()
            false
        }
    }

    fun pause() {
        val mp = mediaPlayer ?: return
        runCatching {
            if (mp.isPlaying) mp.pause()
        }
        progressJob?.cancel()
        playbackStateFlow.value = playbackStateFlow.value.copy(isPlaying = false)
    }

    fun resume() {
        val mp = mediaPlayer ?: return
        val current = playbackStateFlow.value
        val key = current.activeTrackKey ?: return
        runCatching {
            mp.start()
            playbackStateFlow.value = current.copy(isPlaying = true)
            startFadeIn(mp)
            startProgressUpdater(key, current.title, current.artist)
        }
    }

    fun seekTo(positionMs: Int) {
        val mp = mediaPlayer ?: return
        runCatching {
            mp.seekTo(positionMs)
            playbackStateFlow.value = playbackStateFlow.value.copy(currentPositionMs = positionMs)
        }
    }

    fun stop() {
        fadeJob?.cancel()
        fadeJob = null
        progressJob?.cancel()
        progressJob = null
        runCatching {
            mediaPlayer?.stop()
        }
        runCatching {
            mediaPlayer?.release()
        }
        mediaPlayer = null
        playbackStateFlow.value = AudioPlaybackUiState()
    }

    private fun startFadeIn(mp: MediaPlayer) {
        fadeJob?.cancel()
        fadeJob = scope.launch {
            val steps = 10
            for (i in 1..steps) {
                val vol = i / steps.toFloat()
                runCatching { mp.setVolume(vol, vol) }
                delay(45L)
            }
        }
    }

    private fun startProgressUpdater(key: String, title: String, artist: String) {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                val mp = mediaPlayer ?: break
                val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                if (!playing) break
                val pos = runCatching { mp.currentPosition }.getOrDefault(0)
                val dur = runCatching { mp.duration }.getOrDefault(0)
                playbackStateFlow.value = AudioPlaybackUiState(
                    activeTrackKey = key,
                    title = title,
                    artist = artist,
                    isPlaying = true,
                    currentPositionMs = pos,
                    durationMs = dur
                )
                delay(250L)
            }
        }
    }
}