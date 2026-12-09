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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object OnlineCoverFetcher {

    private const val PREFS_NAME = "aimp_cover_cache_keys"
    private const val KEY_LAST_AUTO_SYNC_MS = "last_auto_cover_sync_ms"
    private const val SYNC_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val mbMutex = Mutex()
    private val lastMbRequestMs = AtomicLong(0L)

    @Volatile
    var lastSyncDiagnostic: String? = null
        private set

    fun onNotificationPostedHook(context: Context, sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName?.contains("aimp", ignoreCase = true) != true) return
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastSync = prefs.getLong(KEY_LAST_AUTO_SYNC_MS, 0L)
        if ((now - lastSync) < SYNC_INTERVAL_MS || syncMutex.isLocked) return

        syncScope.launch {
            val dao = AppDatabase.getInstance(appCtx).trackDao()
            runDailyAutoCoverSyncIfNeeded(appCtx, dao, force = false)
        }
    }

    fun getLastSyncLabel(context: Context): String {
        val lastMs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_AUTO_SYNC_MS, 0L)
        if (lastMs <= 0L) {
            return com.example.aimpwrapped.AppLocale.tr(
                "Auto sync (1x/24h): pending",
                "Synchro auto (1x/24h) : en attente",
                "Автосинхр. (1x/24ч): ожидание"
            )
        }
        val fmt = SimpleDateFormat(
            com.example.aimpwrapped.AppLocale.tr("MM/dd 'at' HH:mm", "dd/MM 'à' HH:mm", "dd.MM 'в' HH:mm"),
            com.example.aimpwrapped.AppLocale.locale()
        )
        return com.example.aimpwrapped.AppLocale.tr(
            "Auto sync (1x/24h): ${fmt.format(Date(lastMs))}",
            "Synchro auto (1x/24h) : ${fmt.format(Date(lastMs))}",
            "Автосинхр. (1x/24ч): ${fmt.format(Date(lastMs))}"
        )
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

        if (!force && ((now - lastSync) < SYNC_INTERVAL_MS || syncMutex.isLocked)) {
            return -1
        }

        return syncMutex.withLock {
            val recheckNow = System.currentTimeMillis()
            val recheckLast = prefs.getLong(KEY_LAST_AUTO_SYNC_MS, 0L)
            if (!force && (recheckNow - recheckLast) < SYNC_INTERVAL_MS) {
                return@withLock -1
            }

            lastSyncDiagnostic = null
            if (force) {
                val editor = prefs.edit()
                editor.putLong(KEY_LAST_AUTO_SYNC_MS, recheckNow)
                prefs.all.keys.filter { it.startsWith("miss_") }.forEach { editor.remove(it) }
                editor.apply()
            } else {
                prefs.edit().putLong(KEY_LAST_AUTO_SYNC_MS, recheckNow).apply()
            }

            val tracks = withContext(Dispatchers.IO) { trackDao.getAllTracksOnce() }
            if (tracks.isEmpty()) return@withLock 0

            val repairedArtists = withContext(Dispatchers.IO) {
                AlbumArtStorage.repairArtistCoversFromTracks(appCtx, tracks)
            }

            val fetched = fetchMissingCoversOnline(appCtx, tracks, forceAll = force)
            fetched + repairedArtists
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
        if (!forceOverwrite && AlbumArtStorage.hasCachedTrackArt(context, title, artist) &&
            !AlbumArtStorage.isCachedTrackArtPlaceholder(context, title, artist)
        ) {
            return false
        }

        val saved = withContext(Dispatchers.IO) {
            val ok = AlbumArtStorage.saveAlbumArtSync(context.applicationContext, title, artist, bitmap)
            if (ok) {
                AlbumArtStorage.artUpdatedFlow.update { it + 1 }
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
    ): Int = coroutineScope {
        val fetchedCount = AtomicInteger(0)
        val missingCount = AtomicInteger(0)
        val netErrors = ConcurrentHashMap.newKeySet<String>()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val artistBitmapCache = ConcurrentHashMap<String, Bitmap>()
        val failedArtists = ConcurrentHashMap.newKeySet<String>()
        val semaphore = Semaphore(2)

        val jobs = tracks.map { track ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val cleanArtist = AppDatabase.sanitizeArtist(track.artist).trim()
                    val primaryArtist = extractPrimaryArtist(cleanArtist)
                    val rawTitle = track.title.replace(Regex("[…\\.]{2,}$"), "").trim()
                    val simplifiedTitle = simplifyTrackTitle(rawTitle)
                    val normKey = "${cleanArtist.lowercase()}|${track.title.trim().lowercase()}"

                    if (prefs.getBoolean("custom_art_$normKey", false) &&
                        AlbumArtStorage.hasCachedTrackArt(context, track.title, track.artist)
                    ) {
                        return@withPermit
                    }

                    val hasValidArt = AlbumArtStorage.hasCachedTrackArt(context, track.title, track.artist) &&
                        !AlbumArtStorage.isCachedTrackArtPlaceholder(context, track.title, track.artist)
                    if (!forceAll && hasValidArt) {
                        return@withPermit
                    }
                    missingCount.incrementAndGet()

                    val lastMissMs = prefs.getLong("miss_$normKey", 0L)
                    if (!forceAll && lastMissMs > 0L && (now - lastMissMs) < SYNC_INTERVAL_MS) {
                        return@withPermit
                    }

                    // 1. Priorite absolue : fichier local (image integree ou miniature MediaStore de la piste)
                    val localBmp = EnhancedCoverFinder.findCoverBitmap(context, track.title, track.artist)
                    if (localBmp != null) {
                        if (saveBitmapToStorage(context, track.title, track.artist, localBmp, forceOverwrite = true)) {
                            fetchedCount.incrementAndGet()
                        }
                        return@withPermit
                    }

                    delay(180L)

                    // 2. Recherche en ligne stricte (verification titre + artiste pour eviter la mauvaise pochette d'album)
                    val onlineBmp = searchDeezerTrackCover(cleanArtist, rawTitle, netErrors)
                        ?: (if (primaryArtist != cleanArtist || simplifiedTitle != rawTitle) {
                            searchDeezerTrackCover(primaryArtist, simplifiedTitle, netErrors)
                        } else null)
                        ?: searchItunesTrackCover(primaryArtist, simplifiedTitle, netErrors)
                        ?: searchMusicBrainzCover(primaryArtist, simplifiedTitle, netErrors)

                    if (onlineBmp != null) {
                        if (saveBitmapToStorage(context, track.title, track.artist, onlineBmp, forceOverwrite = true)) {
                            fetchedCount.incrementAndGet()
                        }
                    } else {
                        // Sauvegarder la photo artiste UNIQUEMENT dans artist_<hash>.jpg (jamais dans track_<hash>.jpg)
                        if (primaryArtist.length >= 2 && !primaryArtist.equals("Unknown Artist", ignoreCase = true)) {
                            val artistKey = primaryArtist.lowercase()
                            if (!artistBitmapCache.containsKey(artistKey) && !failedArtists.contains(artistKey)) {
                                val fetchedArtist = searchDeezerArtistFallback(primaryArtist, netErrors)
                                    ?: searchItunesArtistFallback(primaryArtist, netErrors)
                                if (fetchedArtist != null) {
                                    artistBitmapCache[artistKey] = fetchedArtist
                                    AlbumArtStorage.saveArtistArtOnlySync(context.applicationContext, cleanArtist, fetchedArtist)
                                } else {
                                    failedArtists.add(artistKey)
                                }
                            }
                        }
                        prefs.edit().putLong("miss_$normKey", now).apply()
                    }
                }
            }
        }

        jobs.awaitAll()
        if (fetchedCount.get() == 0 && missingCount.get() > 0) {
            val errSummary = if (netErrors.isEmpty()) "No embedded/online cover matched" else netErrors.take(3).joinToString(" | ")
            lastSyncDiagnostic = "Tracks scanned: ${missingCount.get()}/${tracks.size}\nAudio perm: ${LocalAudioArtResolver.hasAudioPermission(context)}\nStatus: $errSummary"
        }
        fetchedCount.get()
    }

    private fun isCandidateMatch(expectedArtist: String, expectedTitle: String, gotArtist: String, gotTitle: String): Boolean {
        val expT = normalizeForMatch(expectedTitle)
        val gotT = normalizeForMatch(gotTitle)
        if (expT.isEmpty() || gotT.isEmpty()) return false
        val titleOk = gotT == expT || gotT.contains(expT) || expT.contains(gotT)
        if (!titleOk) return false

        val expA = normalizeForMatch(expectedArtist)
        val gotA = normalizeForMatch(gotArtist)
        if (expA.isEmpty() || expA == "unknown artist" || gotA.isEmpty()) return true
        return gotA == expA || gotA.contains(expA) || expA.contains(gotA)
    }

    private fun normalizeForMatch(raw: String): String {
        val nfd = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return nfd
            .replace(Regex("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]"), " ")
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun extractPrimaryArtist(artist: String): String {
        return artist
            .split(Regex("\\s*(?:;|,|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bvs\\.?\\b)\\s*", RegexOption.IGNORE_CASE))
            .firstOrNull()
            ?.trim()
            ?.ifBlank { artist }
            ?: artist
    }

    private fun simplifyTrackTitle(title: String): String {
        val noParens = title
            .replace(Regex("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]"), "")
            .replace(Regex("\\s+-\\s+.*$"), "")
            .trim()
        return if (noParens.length >= 2) noParens else title
    }

    private fun searchDeezerTrackCover(artist: String, title: String, errors: MutableSet<String>): Bitmap? {
        if (artist.isBlank() && title.isBlank()) return null
        val queries = listOfNotNull(
            if (artist.isNotBlank() && title.isNotBlank() && !artist.equals("Unknown Artist", ignoreCase = true)) {
                "artist:\"$artist\" track:\"$title\""
            } else null,
            if (!artist.equals("Unknown Artist", ignoreCase = true)) "$artist $title".trim() else title
        ).distinct()

        for (rawQ in queries) {
            val q = URLEncoder.encode(rawQ, "UTF-8")
            val jsonStr = httpGetText("https://api.deezer.com/search?q=$q&limit=6", errors) ?: continue
            val root = runCatching { JSONObject(jsonStr) }.getOrNull() ?: continue
            if (root.has("error")) {
                errors.add("Deezer API error: ${root.optJSONObject("error")?.optString("message")}")
                continue
            }
            val data = root.optJSONArray("data") ?: continue
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val gotTitle = item.optString("title")
                val gotArtist = item.optJSONObject("artist")?.optString("name").orEmpty()
                if (!isCandidateMatch(artist, title, gotArtist, gotTitle)) continue

                val album = item.optJSONObject("album") ?: continue
                val coverUrl = album.optString("cover_big")
                    .ifBlank { album.optString("cover_medium") }
                if (coverUrl.startsWith("http")) {
                    downloadBitmap(coverUrl, errors)?.let { return it }
                }
            }
        }
        return null
    }

    private fun searchDeezerArtistFallback(artist: String, errors: MutableSet<String>): Bitmap? {
        if (artist.length < 2) return null
        val q = URLEncoder.encode(artist, "UTF-8")
        val jsonStr = httpGetText("https://api.deezer.com/search/artist?q=$q&limit=2", errors) ?: return null
        val data = runCatching { JSONObject(jsonStr).optJSONArray("data") }.getOrNull() ?: return null
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val picUrl = item.optString("picture_big")
                .ifBlank { item.optString("picture_medium") }
            if (picUrl.startsWith("http") && !picUrl.contains("/artist//")) {
                downloadBitmap(picUrl, errors)?.let { return it }
            }
        }
        return null
    }

    private fun searchItunesTrackCover(artist: String, title: String, errors: MutableSet<String>): Bitmap? {
        if (artist.isBlank() && title.isBlank()) return null
        val term = if (artist.equals("Unknown Artist", ignoreCase = true)) title else "$artist $title".trim()
        val q = URLEncoder.encode(term, "UTF-8")
        val jsonStr = httpGetText("https://itunes.apple.com/search?term=$q&entity=song&limit=6", errors) ?: return null
        val results = runCatching { JSONObject(jsonStr).optJSONArray("results") }.getOrNull() ?: return null
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val gotTitle = item.optString("trackName")
            val gotArtist = item.optString("artistName")
            if (!isCandidateMatch(artist, title, gotArtist, gotTitle)) continue

            val art100 = item.optString("artworkUrl100")
            if (art100.startsWith("http")) {
                val art500 = art100.replace("100x100bb", "500x500bb")
                (downloadBitmap(art500, errors) ?: downloadBitmap(art100, errors))?.let { return it }
            }
        }
        return null
    }

    private fun searchItunesArtistFallback(artist: String, errors: MutableSet<String>): Bitmap? {
        if (artist.length < 2) return null
        val q = URLEncoder.encode(artist, "UTF-8")
        val jsonStr = httpGetText("https://itunes.apple.com/search?term=$q&entity=album&limit=2", errors) ?: return null
        val results = runCatching { JSONObject(jsonStr).optJSONArray("results") }.getOrNull() ?: return null
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val art100 = item.optString("artworkUrl100")
            if (art100.startsWith("http")) {
                val art500 = art100.replace("100x100bb", "500x500bb")
                (downloadBitmap(art500, errors) ?: downloadBitmap(art100, errors))?.let { return it }
            }
        }
        return null
    }

    private suspend fun searchMusicBrainzCover(artist: String, title: String, errors: MutableSet<String>): Bitmap? {
        if (title.isBlank()) return null
        mbMutex.withLock {
            val wait = 1100L - (System.currentTimeMillis() - lastMbRequestMs.get())
            if (wait > 0L) delay(wait)
            lastMbRequestMs.set(System.currentTimeMillis())
        }
        val rawQuery = if (artist.isNotBlank() && !artist.equals("Unknown Artist", ignoreCase = true)) {
            "recording:\"$title\" AND artist:\"$artist\""
        } else {
            "recording:\"$title\""
        }
        val q = URLEncoder.encode(rawQuery, "UTF-8")
        val jsonStr = httpGetText("https://musicbrainz.org/ws/2/recording?query=$q&fmt=json&limit=3", errors) ?: return null
        val recordings = runCatching { JSONObject(jsonStr).optJSONArray("recordings") }.getOrNull() ?: return null
        for (i in 0 until recordings.length()) {
            val rec = recordings.optJSONObject(i) ?: continue
            val releases = rec.optJSONArray("releases") ?: continue
            for (j in 0 until minOf(releases.length(), 2)) {
                val relId = releases.optJSONObject(j)?.optString("id").orEmpty()
                if (relId.isNotBlank()) {
                    downloadBitmap("https://coverartarchive.org/release/$relId/front-250", errors)?.let { return it }
                }
            }
        }
        return null
    }

    private fun toHttps(urlStr: String): String {
        return if (urlStr.startsWith("http://")) {
            "https://" + urlStr.removePrefix("http://")
        } else {
            urlStr
        }
    }

    private fun httpGetText(urlStr: String, errors: MutableSet<String>): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(toHttps(urlStr))
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "AIMPWrapped/1.2 (https://example.org/aimpwrapped)")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (code == 200) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                errors.add("${url.host}: HTTP $code")
                null
            }
        } catch (t: Throwable) {
            errors.add("${t.javaClass.simpleName}: ${t.message ?: "err"}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun downloadBitmap(urlStr: String, errors: MutableSet<String>): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(toHttps(urlStr))
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "AIMPWrapped/1.2 (https://example.org/aimpwrapped)")
                setRequestProperty("Accept", "image/*")
            }
            val code = conn.responseCode
            if (code != 200) {
                if (code != 404) errors.add("Img ${url.host}: HTTP $code")
                return null
            }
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
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return null
            var sampleSize = 1
            while (maxDim / sampleSize > 512) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (t: Throwable) {
            errors.add("Img ${t.javaClass.simpleName}")
            null
        } finally {
            conn?.disconnect()
        }
    }
}