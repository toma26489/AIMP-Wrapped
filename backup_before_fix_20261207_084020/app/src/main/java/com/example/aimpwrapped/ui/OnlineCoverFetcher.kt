package com.example.aimpwrapped.ui

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.net.Uri
import android.os.Build
import android.service.notification.StatusBarNotification
import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.data.TrackDao
import com.example.aimpwrapped.data.TrackEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object OnlineCoverFetcher {

    private const val PREFS_NAME = "aimp_cover_cache_keys"
    private const val KEY_LAST_AUTO_SYNC_MS = "last_auto_cover_sync_ms"
    private const val SYNC_INTERVAL_MS = 24L * 60L * 60L * 1000L

    @Volatile
    private var isSyncRunning = false

    fun onNotificationPostedHook(context: Context, sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName?.contains("aimp", ignoreCase = true) != true) return
        val appCtx = context.applicationContext
        val extras = sbn.notification?.extras
        val notifTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val notifArtist = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val notifArt = extractNotificationArtwork(appCtx, sbn)

        CoroutineScope(Dispatchers.IO).launch {
            if (notifTitle.isNotEmpty() && notifArtist.isNotEmpty() && notifArt != null) {
                saveBitmapToStorage(appCtx, notifTitle, notifArtist, notifArt, forceOverwrite = false)
            }
            val dao = AppDatabase.getInstance(appCtx).trackDao()
            runDailyAutoCoverSyncIfNeeded(appCtx, dao, force = false)
        }
    }

    fun getLastSyncLabel(context: Context): String {
        val lastMs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_AUTO_SYNC_MS, 0L)
        if (lastMs <= 0L) return "Synchro auto (1×/24h) : en attente"
        val fmt = SimpleDateFormat("dd/MM à HH:mm", Locale.FRENCH)
        return "Synchro auto (1×/24h) : ${fmt.format(Date(lastMs))}"
    }

    suspend fun runDailyAutoCoverSyncIfNeeded(
        context: Context,
        trackDao: TrackDao,
        force: Boolean = false
    ): Int {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastSync = prefs.getLong(KEY_LAST_AUTO_SYNC_MS, 0L)

        if (!force && (now - lastSync) < SYNC_INTERVAL_MS) {
            return -1
        }
        if (isSyncRunning) {
            return -1
        }

        isSyncRunning = true
        return try {
            prefs.edit().putLong(KEY_LAST_AUTO_SYNC_MS, now).apply()

            if (force) {
                // Lors d'un rescan manuel, on purge les marqueurs pour re-vérifier chaque titre
                prefs.edit().clear().putLong(KEY_LAST_AUTO_SYNC_MS, now).apply()
            }

            val tracks = withContext(Dispatchers.IO) { trackDao.getAllTracksOnce() }
            if (tracks.isEmpty()) return 0

            if (LocalAudioArtResolver.hasAudioPermission(appCtx)) {
                AlbumArtStorage.scanAllTracksArt(appCtx, tracks)
            }

            fetchMissingCoversOnline(appCtx, tracks, forceAll = force)
        } finally {
            isSyncRunning = false
        }
    }

    suspend fun saveBitmapToStorage(
        context: Context,
        title: String,
        artist: String,
        bitmap: Bitmap,
        forceOverwrite: Boolean = false
    ): Boolean {
        val normKey = "${AppDatabase.sanitizeArtist(artist).lowercase()}|${title.trim().lowercase()}"
        val savedKey = "saved_$normKey"
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!forceOverwrite && prefs.getBoolean(savedKey, false) && hasTrackCoverFile(context, title, artist)) {
            return false
        }

        val saved = withContext(Dispatchers.IO) {
            runCatching {
                val tmpFile = File(context.cacheDir, "tmp_art_${System.nanoTime()}.png")
                FileOutputStream(tmpFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
                }
                val ok = AlbumArtStorage.saveCustomArtFromUri(
                    context.applicationContext,
                    title,
                    artist,
                    Uri.fromFile(tmpFile)
                )
                tmpFile.delete()
                ok
            }.getOrDefault(false)
        }

        if (saved) {
            prefs.edit()
                .putBoolean(savedKey, true)
                .remove("miss_$normKey")
                .apply()
        }
        return saved
    }

    private fun hasTrackCoverFile(context: Context, title: String, artist: String): Boolean {
        return runCatching {
            val dirs = listOf(context.filesDir, context.cacheDir)
            val cleanArtist = AppDatabase.sanitizeArtist(artist).lowercase()
            val cleanTitle = title.trim().lowercase()
            dirs.any { base ->
                base.walkTopDown().maxDepth(3).any { f ->
                    f.isFile && f.length() > 512L &&
                        (f.name.lowercase().contains(cleanTitle.take(10)) ||
                            f.name.lowercase().contains(cleanArtist.take(8)))
                }
            }
        }.getOrDefault(false)
    }

    fun extractNotificationArtwork(context: Context, sbn: StatusBarNotification): Bitmap? {
        val extras = sbn.notification?.extras ?: return null

        val token: MediaSession.Token? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION)
        }

        if (token != null) {
            runCatching {
                val controller = MediaController(context, token)
                val meta = controller.metadata
                val art = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                if (art != null && art.width >= 64 && art.height >= 64) {
                    return art
                }
            }
        }

        val largeIcon = sbn.notification?.getLargeIcon() ?: return null
        return runCatching {
            val drawable = largeIcon.loadDrawable(context) ?: return null
            val w = drawable.intrinsicWidth.coerceAtLeast(128)
            val h = drawable.intrinsicHeight.coerceAtLeast(128)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(canvas)
            bmp
        }.getOrNull()
    }

    suspend fun fetchMissingCoversOnline(
        context: Context,
        tracks: List<TrackEntity>,
        forceAll: Boolean = false
    ): Int {
        var fetchedCount = 0
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val artistBitmapCache = HashMap<String, Bitmap?>()

        for (track in tracks) {
            val cleanArtist = AppDatabase.sanitizeArtist(track.artist).trim()
            val cleanTitle = track.title
                .replace(Regex("[…\\.]{2,}$"), "")
                .trim()
            val normKey = "${cleanArtist.lowercase()}|${track.title.trim().lowercase()}"

            if (!forceAll && prefs.getBoolean("saved_$normKey", false) && hasTrackCoverFile(context, track.title, track.artist)) {
                continue
            }

            val lastMissMs = prefs.getLong("miss_$normKey", 0L)
            if (!forceAll && lastMissMs > 0L && (now - lastMissMs) < SYNC_INTERVAL_MS) continue

            val localBmp = withContext(Dispatchers.IO) {
                EnhancedCoverFinder.findCoverBitmap(context, track.title, track.artist)
            }
            if (localBmp != null) {
                if (saveBitmapToStorage(context, track.title, track.artist, localBmp, forceOverwrite = true)) {
                    fetchedCount++
                }
                continue
            }

            var onlineBmp = withContext(Dispatchers.IO) {
                searchDeezerTrackCover(cleanArtist, cleanTitle)
                    ?: searchItunesTrackCover(cleanArtist, cleanTitle)
            }

            if (onlineBmp == null && cleanArtist.length >= 2) {
                val artistKey = cleanArtist.lowercase()
                val cachedArtistBmp = if (artistBitmapCache.containsKey(artistKey)) {
                    artistBitmapCache[artistKey]
                } else {
                    val fetchedArtist = withContext(Dispatchers.IO) {
                        searchDeezerArtistFallback(cleanArtist)
                            ?: searchItunesArtistFallback(cleanArtist)
                    }
                    artistBitmapCache[artistKey] = fetchedArtist
                    fetchedArtist
                }
                onlineBmp = cachedArtistBmp
            }

            if (onlineBmp != null) {
                if (saveBitmapToStorage(context, track.title, track.artist, onlineBmp, forceOverwrite = true)) {
                    fetchedCount++
                }
            } else {
                prefs.edit().putLong("miss_$normKey", now).apply()
            }
        }
        return fetchedCount
    }

    private fun searchDeezerTrackCover(artist: String, title: String): Bitmap? {
        if (artist.isBlank() && title.isBlank()) return null
        return runCatching {
            val queries = listOfNotNull(
                if (artist.isNotBlank() && title.isNotBlank()) "artist:\"$artist\" track:\"$title\"" else null,
                "$artist $title".trim()
            )
            for (rawQ in queries) {
                val q = URLEncoder.encode(rawQ, "UTF-8")
                val jsonStr = httpGetText("https://api.deezer.com/search?q=$q&limit=3") ?: continue
                val data = JSONObject(jsonStr).optJSONArray("data") ?: continue
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val album = item.optJSONObject("album") ?: continue
                    val coverUrl = album.optString("cover_big")
                        .ifBlank { album.optString("cover_medium") }
                    if (coverUrl.startsWith("http")) {
                        downloadBitmap(coverUrl)?.let { return it }
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun searchDeezerArtistFallback(artist: String): Bitmap? {
        if (artist.length < 2) return null
        return runCatching {
            val q = URLEncoder.encode(artist, "UTF-8")
            val jsonStr = httpGetText("https://api.deezer.com/search/artist?q=$q&limit=2") ?: return null
            val data = JSONObject(jsonStr).optJSONArray("data") ?: return null
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val picUrl = item.optString("picture_big")
                    .ifBlank { item.optString("picture_medium") }
                if (picUrl.startsWith("http") && !picUrl.contains("/artist//")) {
                    downloadBitmap(picUrl)?.let { return it }
                }
            }
            null
        }.getOrNull()
    }

    private fun searchItunesTrackCover(artist: String, title: String): Bitmap? {
        if (artist.isBlank() && title.isBlank()) return null
        return runCatching {
            val q = URLEncoder.encode("$artist $title".trim(), "UTF-8")
            val jsonStr = httpGetText("https://itunes.apple.com/search?term=$q&entity=song&limit=3") ?: return null
            val results = JSONObject(jsonStr).optJSONArray("results") ?: return null
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val art100 = item.optString("artworkUrl100")
                if (art100.startsWith("http")) {
                    val art500 = art100.replace("100x100bb", "500x500bb")
                    downloadBitmap(art500)?.let { return it }
                }
            }
            null
        }.getOrNull()
    }

    private fun searchItunesArtistFallback(artist: String): Bitmap? {
        if (artist.length < 2) return null
        return runCatching {
            val q = URLEncoder.encode(artist, "UTF-8")
            val jsonStr = httpGetText("https://itunes.apple.com/search?term=$q&entity=album&limit=2") ?: return null
            val results = JSONObject(jsonStr).optJSONArray("results") ?: return null
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val art100 = item.optString("artworkUrl100")
                if (art100.startsWith("http")) {
                    val art500 = art100.replace("100x100bb", "500x500bb")
                    downloadBitmap(art500)?.let { return it }
                }
            }
            null
        }.getOrNull()
    }

    private fun httpGetText(urlStr: String): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("User-Agent", "AIMPWrapped/1.0")
        }
        return try {
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("User-Agent", "AIMPWrapped/1.0")
        }
        return try {
            if (conn.responseCode == 200) {
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } else null
        } finally {
            conn.disconnect()
        }
    }
}