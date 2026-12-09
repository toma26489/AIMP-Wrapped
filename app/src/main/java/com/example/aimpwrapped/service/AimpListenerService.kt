package com.example.aimpwrapped.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.os.BundleCompat
import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.ui.AlbumArtStorage
import com.example.aimpwrapped.ui.LocalAudioArtResolver
import com.example.aimpwrapped.ui.OnlineCoverFetcher
import com.example.aimpwrapped.ui.TrackDurationCorrector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AimpListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dbScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var playbackTracker: PlaybackTracker
    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null

    private var lastNotificationTitle: String? = null
    private var lastNotificationArtist: String? = null
    private var lastResolvedArtKey: String? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            syncCurrentPlayback(state)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            syncCurrentPlayback(activeController?.playbackState)
        }

        override fun onSessionDestroyed() {
            detachController()
            playbackTracker.onPlaybackStopped()
        }
    }

    private val activeSessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            val aimpController = controllers?.firstOrNull { it.packageName == AIMP_PACKAGE }
            if (aimpController != null) {
                attachController(aimpController)
            }
        }

    override fun onCreate() {
        super.onCreate()
        val trackDao = AppDatabase.getInstance(applicationContext).trackDao()
        playbackTracker = PlaybackTracker(
            scope = serviceScope,
            onAddListeningTime = { title, artist, durationMs ->
                val now = System.currentTimeMillis()
                dbScope.launch {
                    trackDao.addListeningTime(title, artist, durationMs, now)
                }
            },
            onRecordCompletedPlay = { title, artist, durationMs ->
                val now = System.currentTimeMillis()
                dbScope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        val loc = LocationCaptureHelper.captureCurrentLocation(applicationContext)
                        trackDao.recordCompletedPlayWithLocation(
                            title = title,
                            artist = artist,
                            durationMs = durationMs,
                            timestamp = now,
                            latitude = loc?.latitude,
                            longitude = loc?.longitude,
                            placeName = loc?.placeName
                        )
                    }
                }
            },
            resolveTrackDurationMs = { title, artist ->
                TrackDurationCorrector.getKnownDuration(applicationContext, title, artist)
            }
        )
        mediaSessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isServiceConnected = true
        registerSessionListener()
        refreshFromActiveSessions()
        scanExistingAimpNotification()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != AIMP_PACKAGE) return
        OnlineCoverFetcher.onNotificationPostedHook(applicationContext, sbn)

        val extras = sbn.notification.extras
        if (extras != null) {
            val token = BundleCompat.getParcelable(
                extras,
                Notification.EXTRA_MEDIA_SESSION,
                MediaSession.Token::class.java
            )
            val isMediaNotification = token != null ||
                sbn.notification.category == Notification.CATEGORY_TRANSPORT

            if (!isMediaNotification) return

            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
            val artist = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()

            if (!title.isNullOrEmpty() && !PlaybackTracker.isBlockedSystemEntry(title, artist.orEmpty())) {
                lastNotificationTitle = title
                lastNotificationArtist = artist?.ifEmpty { "Artiste inconnu" } ?: "Artiste inconnu"
            }

            if (token != null) {
                if (activeController?.sessionToken != token) {
                    attachController(MediaController(this, token))
                }
            } else {
                refreshFromActiveSessions()
            }
        }

        syncCurrentPlayback(activeController?.playbackState)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn?.packageName != AIMP_PACKAGE) return

        val hasRemainingAimpNotif = try {
            activeNotifications?.any { it.packageName == AIMP_PACKAGE } == true
        } catch (_: SecurityException) {
            false
        }

        if (!hasRemainingAimpNotif &&
            activeController?.playbackState?.state != PlaybackState.STATE_PLAYING
        ) {
            playbackTracker.onPlaybackStopped()
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isServiceConnected = false
        unregisterSessionListener()
        detachController()
        playbackTracker.onPlaybackStopped()
    }

    override fun onDestroy() {
        isServiceConnected = false
        unregisterSessionListener()
        detachController()
        playbackTracker.release()
        serviceScope.cancel()
        dbScope.cancel()
        super.onDestroy()
    }

    private fun syncCurrentPlayback(state: PlaybackState?) {
        val metadata = activeController?.metadata
        val metaTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()
        val metaArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.trim()

        val title: String
        val artist: String
        if (!metaTitle.isNullOrEmpty()) {
            title = metaTitle
            artist = metaArtist?.takeIf { it.isNotEmpty() }
                ?: lastNotificationArtist?.takeIf { lastNotificationTitle.equals(metaTitle, ignoreCase = true) }
                ?: "Artiste inconnu"
        } else {
            title = lastNotificationTitle ?: return
            artist = lastNotificationArtist ?: "Artiste inconnu"
        }

        if (PlaybackTracker.isBlockedSystemEntry(title, artist)) return

        resolveAlbumArt(metadata, title, artist)

        val metaDurationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        if (metaDurationMs > 5_000L) {
            TrackDurationCorrector.saveKnownDuration(applicationContext, title, artist, metaDurationMs)
        }

        playbackTracker.onTrackAndStateUpdate(
            title = title,
            artist = artist,
            playbackState = state,
            trackDurationMs = metaDurationMs
        )
    }

    private fun resolveAlbumArt(metadata: MediaMetadata?, title: String, artist: String) {
        if (title.isBlank()) return
        val artKey = "${AppDatabase.sanitizeArtist(artist).lowercase()}|${title.trim().lowercase()}"

        if (AlbumArtStorage.hasCachedTrackArt(applicationContext, title, artist)) {
            lastResolvedArtKey = artKey
            return
        }

        val metaBitmap = extractFromMetadata(metadata)
        if (metaBitmap != null) {
            val safe = AlbumArtStorage.toSoftwareBitmap(metaBitmap)
            if (safe != null && !isAimpPlaceholderIcon(safe)) {
                lastResolvedArtKey = artKey
                AlbumArtStorage.saveAlbumArt(applicationContext, title, artist, safe)
                return
            }
        }

        if (lastResolvedArtKey == artKey) return
        lastResolvedArtKey = artKey

        dbScope.launch {
            if (AlbumArtStorage.hasCachedTrackArt(applicationContext, title, artist)) return@launch
            val localCover = com.example.aimpwrapped.ui.EnhancedCoverFinder.findCoverBitmap(applicationContext, title, artist)
                ?: LocalAudioArtResolver.findCoverForTrack(applicationContext, title, artist)
            if (localCover != null && !AlbumArtStorage.hasCachedTrackArt(applicationContext, title, artist)) {
                AlbumArtStorage.saveAlbumArt(applicationContext, title, artist, localCover)
            }
        }
    }

    private fun extractFromMetadata(metadata: MediaMetadata?): Bitmap? {
        if (metadata == null) return null
        val directBitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
        if (directBitmap != null) return directBitmap

        val uriString = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ART_URI)
        return loadBitmapFromUriString(uriString)
    }

    private fun isAimpPlaceholderIcon(bmp: Bitmap): Boolean {
        if (bmp.width < 64 || bmp.height < 64) return true
        val w = bmp.width
        val h = bmp.height
        val corner = bmp.getPixel(2, 2)
        if (bmp.getPixel(w - 3, 2) != corner ||
            bmp.getPixel(2, h - 3) != corner ||
            bmp.getPixel(w - 3, h - 3) != corner
        ) {
            return false
        }
        var sameAsCorner = 0
        var coloredPixels = 0
        var total = 0
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)
        for (y in 0 until h step stepY) {
            for (x in 0 until w step stepX) {
                val p = bmp.getPixel(x, y)
                total++
                if (p == corner) sameAsCorner++
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b)) > 18) {
                    coloredPixels++
                }
            }
        }
        return total > 0 && coloredPixels == 0 && (sameAsCorner * 100 / total) >= 80
    }

    private fun loadBitmapFromUriString(uriString: String?): Bitmap? {
        if (uriString.isNullOrBlank()) return null
        return runCatching {
            val uri = Uri.parse(uriString)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "content" && scheme != "android.resource") return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxDim / sampleSize > 512) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull()
    }

    private fun registerSessionListener() {
        try {
            mediaSessionManager?.addOnActiveSessionsChangedListener(
                activeSessionsListener,
                ComponentName(this, AimpListenerService::class.java)
            )
        } catch (_: SecurityException) {
        }
    }

    private fun unregisterSessionListener() {
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(activeSessionsListener)
        } catch (_: SecurityException) {
        }
    }

    private fun refreshFromActiveSessions() {
        try {
            val controllers = mediaSessionManager?.getActiveSessions(
                ComponentName(this, AimpListenerService::class.java)
            )
            val aimpController = controllers?.firstOrNull { it.packageName == AIMP_PACKAGE }
            if (aimpController != null) {
                attachController(aimpController)
            }
        } catch (_: SecurityException) {
        }
    }

    private fun scanExistingAimpNotification() {
        try {
            val existing = activeNotifications?.firstOrNull { it.packageName == AIMP_PACKAGE }
            if (existing != null) {
                onNotificationPosted(existing)
            }
        } catch (_: SecurityException) {
        }
    }

    private fun attachController(controller: MediaController) {
        if (activeController?.sessionToken == controller.sessionToken) return
        detachController()
        activeController = controller
        controller.registerCallback(controllerCallback)
        syncCurrentPlayback(controller.playbackState)
    }

    private fun detachController() {
        activeController?.unregisterCallback(controllerCallback)
        activeController = null
    }

    companion object {
        const val AIMP_PACKAGE = "com.aimp.player"

        @Volatile
        var isServiceConnected: Boolean = false
    }
}