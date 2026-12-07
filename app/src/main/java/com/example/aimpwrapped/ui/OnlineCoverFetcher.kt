package com.example.aimpwrapped.ui

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.os.Build
import android.service.notification.StatusBarNotification
import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.data.TrackDao
import com.example.aimpwrapped.data.TrackEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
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
    private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var isSyncRunning = false

    fun onNotificationPostedHook(context: Context, sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName?.contains("aimp", ignoreCase = true) != true) return
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastSync = prefs.getLong(KEY_LAST_AUTO_SYNC_MS, 0L)
        if ((now - lastSync) < SYNC_INTERVAL_MS || isSyncRunning) return

        syncScope.launch {
            val dao = AppDatabase.getInstance(appCtx).trackDao()
            runDailyAutoCoverSyncIfNeeded(appCtx, dao, force = false)
        }
    }

    fun getLastSyncLabel(context: Context): String {
        val lastMs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_AUTO_SYNC_MS, 0L)
        if (lastMs <= 0L) return com.example.aimpwrapped.AppLocale.tr("Auto sync (1×/24h): pending", "Synchro auto (1×/24h) : en attente", "Автосинхр. (1×/24ч): ожидание")
        val fmt = SimpleDateFormat(com.example.aimpwrapped.AppLocale.tr("MM/dd 'at' HH:mm", "dd/MM à HH:mm", "dd.MM 'в' HH:mm"), com.example.aimpwrapped.AppLocale.locale())
        return com.example.aimpwrapped.AppLocale.tr("Auto sync (1×/24h): ${fmt.format(Date(lastMs))}", "Synchro auto (1×/24h) : ${fmt.format(Date(lastMs))}", "Автосинхр. (1×/24ч): ${fmt.format(Date(lastMs))}")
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
            if (force) {
                prefs.edit().clear().putLong(KEY_LAST_AUTO_SYNC_MS, now).apply()
            } else {
                prefs.edit().putLong(KEY_LAST_AUTO_SYNC_MS, now).apply()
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
        if (!forceOverwrite && prefs.getBoolean(savedKey, false) && AlbumArtStorage.hasCachedTrackArt(context, title, artist)) {
            return false
        }

        val saved = withContext(Dispatchers.IO) {
            val ok = AlbumArtStorage.saveAlbumArtSync(context.applicationContext, title, artist, bitmap)
            if (ok) {
                AlbumArtStorage.artUpdatedFlow.value = System.currentTimeMillis()
            }
            ok
        }

        if (saved) {
            prefs.edit()
                .putBoolean(savedKey, true)
                .remove("miss_$normKey")
                .apply()
        }
        return saved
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
            val w = drawable.intrinsicWidth.coerceIn(128, 512)
            val h = drawable.intrinsicHeight.coerceIn(128, 512)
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

            if (!forceAll && AlbumArtStorage.hasCachedTrackArt(context, track.title, track.artist)) {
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

    private fun toHttps(urlStr: String): String {
        return if (urlStr.startsWith("http://")) {
            "https://" + urlStr.removePrefix("http://")
        } else {
            urlStr
        }
    }

    private fun httpGetText(urlStr: String): String? {
        val conn = (URL(toHttps(urlStr)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            instanceFollowRedirects = true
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
        val conn = (URL(toHttps(urlStr)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "AIMPWrapped/1.0")
        }
        return try {
            if (conn.responseCode != 200) return null
            val bytes = conn.inputStream.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(chunk)
                    if (read == -1) break
                    total += read
                    if (total > MAX_IMAGE_BYTES) return null
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxDim / sampleSize > 512) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } finally {
            conn.disconnect()
        }
    }
}
