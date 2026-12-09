package com.example.aimpwrapped.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.LruCache
import android.widget.ImageView
import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.data.TrackEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

object AlbumArtStorage {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memoryCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    val artUpdatedFlow = MutableStateFlow(0L)

    fun purgeLegacyPlaceholderCacheIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences("aimp_wrapped_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("art_cache_v5_purged", false)) return

        val dir = File(context.filesDir, "album_art")
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
        }
        memoryCache.evictAll()
        prefs.edit().putBoolean("art_cache_v5_purged", true).apply()
        artUpdatedFlow.update { it + 1 }
    }

    fun hasCachedTrackArt(context: Context, title: String, artist: String): Boolean {
        val cleanTitle = title.trim()
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        val trackKey = "track_${sha256Short("${cleanArtist.lowercase()}|${cleanTitle.lowercase()}")}"
        val file = File(File(context.filesDir, "album_art"), "$trackKey.jpg")
        return file.exists() && file.length() > 0L
    }

    fun isCachedTrackArtPlaceholder(context: Context, title: String, artist: String): Boolean {
        val cleanTitle = title.trim()
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        val trackKey = "track_${sha256Short("${cleanArtist.lowercase()}|${cleanTitle.lowercase()}")}"
        val file = File(File(context.filesDir, "album_art"), "$trackKey.jpg")
        if (!file.exists() || file.length() == 0L) return true
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return true
        return isMonochromePlaceholder(bmp)
    }

    private fun isMonochromePlaceholder(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 32 || h < 32) return true
        val corner = bmp.getPixel(2, 2)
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
                if (maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b)) > 20) {
                    coloredPixels++
                }
            }
        }
        return total > 0 && coloredPixels == 0 && (sameAsCorner * 100 / total) >= 75
    }

    fun scanAllTracksArt(context: Context, tracks: List<TrackEntity>) {
        val appContext = context.applicationContext
        if (!LocalAudioArtResolver.hasAudioPermission(appContext)) return

        ioScope.launch {
            var updatedAny = false
            for (track in tracks) {
                if (!hasCachedTrackArt(appContext, track.title, track.artist)) {
                    val bmp = EnhancedCoverFinder.findCoverBitmap(appContext, track.title, track.artist)
                    if (bmp != null && saveAlbumArtSync(appContext, track.title, track.artist, bmp)) {
                        updatedAny = true
                    }
                }
            }
            if (updatedAny) {
                artUpdatedFlow.update { it + 1 }
            }
        }
    }

    fun toSoftwareBitmap(source: Bitmap?): Bitmap? {
        if (source == null || source.isRecycled || source.width <= 0 || source.height <= 0) {
            return null
        }
        return runCatching {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }.getOrNull()
    }

    fun drawableToSoftwareBitmap(drawable: Drawable?): Bitmap? {
        if (drawable == null) return null
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return toSoftwareBitmap(drawable.bitmap)
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: 256
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: 256
        return runCatching {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
    }

    fun saveAlbumArt(context: Context, title: String, artist: String, bitmap: Bitmap) {
        val appContext = context.applicationContext
        ioScope.launch {
            if (saveAlbumArtSync(appContext, title, artist, bitmap)) {
                artUpdatedFlow.update { it + 1 }
            }
        }
    }

    fun saveAlbumArtSync(context: Context, title: String, artist: String, bitmap: Bitmap): Boolean {
        val cleanTitle = title.trim()
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        if (cleanTitle.isEmpty()) return false
        val safeBitmap = toSoftwareBitmap(bitmap) ?: return false
        if (isMonochromePlaceholder(safeBitmap)) return false

        return runCatching {
            val scaled = scaleDownBitmap(safeBitmap, 320)
            val dir = File(context.filesDir, "album_art").apply {
                if (!exists()) mkdirs()
            }

            val trackKey = "track_${sha256Short("${cleanArtist.lowercase()}|${cleanTitle.lowercase()}")}"
            val trackFile = File(dir, "$trackKey.jpg")
            writeJpeg(scaled, trackFile)
            memoryCache.put(trackKey, scaled)

            val artistKey = "artist_${sha256Short(cleanArtist.lowercase())}"
            val artistFile = File(dir, "$artistKey.jpg")
            if (!artistFile.exists() || artistFile.length() == 0L) {
                writeJpeg(scaled, artistFile)
                memoryCache.put(artistKey, scaled)
            }
            true
        }.getOrDefault(false)
    }

    fun saveArtistArtOnly(context: Context, artist: String, bitmap: Bitmap) {
        val appContext = context.applicationContext
        ioScope.launch {
            if (saveArtistArtOnlySync(appContext, artist, bitmap)) {
                artUpdatedFlow.update { it + 1 }
            }
        }
    }

    fun saveArtistArtOnlySync(context: Context, artist: String, bitmap: Bitmap): Boolean {
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        val safeBitmap = toSoftwareBitmap(bitmap) ?: return false
        if (isMonochromePlaceholder(safeBitmap)) return false
        return runCatching {
            val scaled = scaleDownBitmap(safeBitmap, 320)
            val dir = File(context.filesDir, "album_art").apply {
                if (!exists()) mkdirs()
            }
            val artistKey = "artist_${sha256Short(cleanArtist.lowercase())}"
            val artistFile = File(dir, "$artistKey.jpg")
            writeJpeg(scaled, artistFile)
            memoryCache.put(artistKey, scaled)
            true
        }.getOrDefault(false)
    }

    suspend fun saveCustomArtFromUri(
        context: Context,
        title: String?,
        artist: String,
        uri: Uri
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxDim / sampleSize > 640) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return@runCatching false

            val saved = if (!title.isNullOrBlank()) {
                val ok = saveAlbumArtSync(context.applicationContext, title, artist, decoded)
                if (ok) {
                    val normKey = "${AppDatabase.sanitizeArtist(artist).lowercase()}|${title.trim().lowercase()}"
                    context.applicationContext
                        .getSharedPreferences("aimp_cover_cache_keys", Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean("custom_art_$normKey", true)
                        .apply()
                }
                ok
            } else {
                saveArtistArtOnlySync(context.applicationContext, artist, decoded)
            }
            if (saved) {
                artUpdatedFlow.update { it + 1 }
            }
            saved
        }.getOrDefault(false)
    }

    suspend fun saveResolvedBitmap(
        context: Context,
        title: String?,
        artist: String,
        bitmap: Bitmap
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val saved = if (!title.isNullOrBlank()) {
                saveAlbumArtSync(context.applicationContext, title, artist, bitmap)
            } else {
                saveArtistArtOnlySync(context.applicationContext, artist, bitmap)
            }
            if (saved) {
                artUpdatedFlow.update { it + 1 }
            }
            saved
        }.getOrDefault(false)
    }

    fun bindTrackArt(imageView: ImageView, title: String, artist: String) {
        val cleanTitle = title.trim()
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        val trackKey = "track_${sha256Short("${cleanArtist.lowercase()}|${cleanTitle.lowercase()}")}"
        val artistKey = "artist_${sha256Short(cleanArtist.lowercase())}"
        bindKeys(imageView, listOf(trackKey, artistKey))
    }

    fun bindArtistArt(imageView: ImageView, artist: String) {
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        val artistKey = "artist_${sha256Short(cleanArtist.lowercase())}"
        bindKeys(imageView, listOf(artistKey))
    }

    private fun bindKeys(imageView: ImageView, keys: List<String>) {
        val primaryTag = keys.first()
        imageView.tag = primaryTag

        for (key in keys) {
            val cached = memoryCache.get(key)
            if (cached != null && !cached.isRecycled) {
                imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                imageView.setImageBitmap(cached)
                return
            }
        }

        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageView.setImageResource(android.R.drawable.ic_media_play)
        val appContext = imageView.context.applicationContext

        ioScope.launch {
            var loaded: Bitmap? = null
            for (key in keys) {
                val file = File(File(appContext.filesDir, "album_art"), "$key.jpg")
                if (file.exists() && file.length() > 0L) {
                    val bmp = BitmapFactory.decodeFile(file.absolutePath)
                    if (bmp != null) {
                        memoryCache.put(key, bmp)
                        loaded = bmp
                        break
                    }
                }
            }
            if (loaded != null) {
                withContext(Dispatchers.Main) {
                    if (imageView.tag == primaryTag) {
                        imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                        imageView.setImageBitmap(loaded)
                    }
                }
            }
        }
    }

    private fun scaleDownBitmap(source: Bitmap, maxDimension: Int): Bitmap {
        val width = source.width
        val height = source.height
        if (width <= maxDimension && height <= maxDimension) {
            return source
        }
        val ratio = width.toFloat() / height.toFloat()
        val targetW: Int
        val targetH: Int
        if (width >= height) {
            targetW = maxDimension
            targetH = (maxDimension / ratio).toInt().coerceAtLeast(1)
        } else {
            targetH = maxDimension
            targetW = (maxDimension * ratio).toInt().coerceAtLeast(1)
        }
        return Bitmap.createScaledBitmap(source, targetW, targetH, true)
    }

    private fun writeJpeg(bitmap: Bitmap, file: File) {
        val tmpFile = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmpFile).use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                throw IllegalStateException("JPEG compression failed")
            }
            out.flush()
        }
        if (tmpFile.exists() && tmpFile.length() > 0L) {
            if (file.exists()) file.delete()
            if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
        } else {
            tmpFile.delete()
        }
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun repairArtistCoversFromTracks(context: Context, tracks: List<TrackEntity>): Int {
        val dir = File(context.filesDir, "album_art")
        if (!dir.exists()) return 0
        var repaired = 0
        for (track in tracks) {
            val cleanTitle = track.title.trim()
            val cleanArtist = AppDatabase.sanitizeArtist(track.artist)
            if (cleanTitle.isEmpty() || cleanArtist.equals("Unknown Artist", ignoreCase = true)) continue

            val artistKey = "artist_${sha256Short(cleanArtist.lowercase())}"
            val artistFile = File(dir, "$artistKey.jpg")
            if (artistFile.exists() && artistFile.length() > 0L) continue

            val trackKey = "track_${sha256Short("${cleanArtist.lowercase()}|${cleanTitle.lowercase()}")}"
            val trackFile = File(dir, "$trackKey.jpg")
            if (trackFile.exists() && trackFile.length() > 0L) {
                runCatching {
                    trackFile.copyTo(artistFile, overwrite = true)
                    BitmapFactory.decodeFile(artistFile.absolutePath)?.let { memoryCache.put(artistKey, it) }
                    repaired++
                }
            }
        }
        if (repaired > 0) {
            artUpdatedFlow.update { it + 1 }
        }
        return repaired
    }

    suspend fun forceRescanAllTracksArt(context: Context, tracks: List<TrackEntity>) {
        memoryCache.evictAll()
        scanAllTracksArt(context, tracks)
    }
}