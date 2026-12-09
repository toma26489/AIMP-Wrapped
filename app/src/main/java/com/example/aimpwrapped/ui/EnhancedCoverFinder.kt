package com.example.aimpwrapped.ui

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.Normalizer
import java.util.Locale

object EnhancedCoverFinder {

    private data class AudioMatch(
        val uri: Uri?,
        val filePath: String?,
        val score: Int
    )

    private data class LocalFileEntry(
        val file: File,
        val normName: String,
        val compactName: String
    )

    @Volatile
    private var cachedLocalFiles: List<LocalFileEntry>? = null

    @Volatile
    private var cachedLocalFilesAtMs: Long = 0L

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma", "alac", "ape", "wv"
    )

    fun invalidateLocalCache() {
        cachedLocalFiles = null
        cachedLocalFilesAtMs = 0L
    }

    fun getIndexedAudioCount(context: Context): Int {
        if (!LocalAudioArtResolver.hasAudioPermission(context)) return -1
        var count = 0
        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID),
                null,
                null,
                null
            )?.use { count = it.count }
        }
        val directCount = getDirectAudioFiles().size
        return maxOf(count, directCount)
    }

    fun findAudioUri(context: Context, title: String, artist: String): Uri? {
        if (!LocalAudioArtResolver.hasAudioPermission(context)) return null
        val match = findAllAudioMatches(context, title, artist).firstOrNull() ?: return null
        if (match.uri != null) return match.uri
        val path = match.filePath ?: return null
        val f = File(path)
        return if (f.exists()) Uri.fromFile(f) else null
    }

    fun findCoverBitmap(context: Context, title: String, artist: String): Bitmap? {
        if (!LocalAudioArtResolver.hasAudioPermission(context)) return null
        val matches = findAllAudioMatches(context, title, artist)
        if (matches.isEmpty()) return null

        // Uniquement l'image integree au fichier audio lui-meme ou un fichier image portant le meme nom exact
        // (aucun appel a loadThumbnail / album_id MediaStore qui melange les pochettes d'un meme dossier)
        for (match in matches) {
            if (match.uri != null) {
                extractEmbeddedPictureFromUri(context, match.uri)?.let { return it }
            }
            if (!match.filePath.isNullOrBlank()) {
                extractEmbeddedPictureFromPath(match.filePath)?.let { return it }
                extractExactTrackSidecarBitmap(match.filePath)?.let { return it }
            }
        }
        return null
    }

    private fun findAllAudioMatches(context: Context, rawTitle: String, rawArtist: String): List<AudioMatch> {
        val candidates = ArrayList<AudioMatch>()
        val seenPaths = HashSet<String>()

        for (m in queryMediaStoreMatches(context, rawTitle, rawArtist)) {
            candidates.add(m)
            if (!m.filePath.isNullOrBlank()) seenPaths.add(m.filePath)
        }
        for (m in searchDirectStorageMatches(rawTitle, rawArtist)) {
            if (m.filePath == null || seenPaths.add(m.filePath)) {
                candidates.add(m)
            }
        }
        return candidates.sortedByDescending { it.score }.take(6)
    }

    private fun queryMediaStoreMatches(
        context: Context,
        rawTitle: String,
        rawArtist: String
    ): List<AudioMatch> {
        val normTitle = normalize(rawTitle)
        val compactTitle = normalizeCompact(rawTitle)
        val normArtist = normalize(rawArtist)
        val compactArtist = normalizeCompact(rawArtist)
        if (normTitle.isEmpty() && compactTitle.isEmpty()) return emptyList()

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATA
        )

        val results = ArrayList<AudioMatch>()

        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val nameCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val rowTitleRaw = cursor.getString(titleCol).orEmpty()
                    val rowArtistRaw = cursor.getString(artistCol).orEmpty()
                    val displayNameRaw = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                    val filePath = if (dataCol >= 0) cursor.getString(dataCol) else null

                    val score = computeMatchScore(
                        normTitle, compactTitle, normArtist, compactArtist,
                        rowTitleRaw, rowArtistRaw, displayNameRaw
                    )

                    if (score >= 60) {
                        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        results.add(AudioMatch(uri, filePath, score))
                    }
                }
            }
        }

        return results
    }

    private fun searchDirectStorageMatches(rawTitle: String, rawArtist: String): List<AudioMatch> {
        val normTitle = normalize(rawTitle)
        val compactTitle = normalizeCompact(rawTitle)
        val normArtist = normalize(rawArtist)
        val compactArtist = normalizeCompact(rawArtist)
        if (normTitle.isEmpty() && compactTitle.isEmpty()) return emptyList()

        val results = ArrayList<AudioMatch>()
        for (entry in getDirectAudioFiles()) {
            val parentName = entry.file.parentFile?.name.orEmpty()
            val score = computeMatchScore(
                normTitle, compactTitle, normArtist, compactArtist,
                entry.file.nameWithoutExtension, parentName, entry.file.name
            )
            if (score >= 60) {
                results.add(AudioMatch(null, entry.file.absolutePath, score))
            }
        }
        return results
    }

    private fun getDirectAudioFiles(): List<LocalFileEntry> {
        val now = System.currentTimeMillis()
        val existing = cachedLocalFiles
        if (existing != null && (now - cachedLocalFilesAtMs) < 30_000L) {
            return existing
        }

        val list = ArrayList<LocalFileEntry>()
        val ignoredRoots = setOf("android", "dcim", "pictures", "movies", "alarms", "notifications", "ringtones", "lost.dir")
        val roots = ArrayList<File>()
        Environment.getExternalStorageDirectory()?.let { roots.add(it) }
        File("/storage").listFiles()?.forEach { sub ->
            if (sub.isDirectory && sub.name != "emulated" && sub.name != "self" && sub.canRead()) {
                roots.add(sub)
            }
        }

        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            root.listFiles()?.forEach { topDir ->
                if (!topDir.isDirectory || topDir.name.startsWith(".") || topDir.name.lowercase(Locale.ROOT) in ignoredRoots) {
                    return@forEach
                }
                runCatching {
                    topDir.walkTopDown().maxDepth(6).forEach { f ->
                        if (f.isFile && f.extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS) {
                            val base = f.nameWithoutExtension
                            list.add(LocalFileEntry(f, normalize(base), normalizeCompact(base)))
                        }
                    }
                }
            }
        }

        cachedLocalFiles = list
        cachedLocalFilesAtMs = now
        return list
    }

    private fun computeMatchScore(
        normTitle: String,
        compactTitle: String,
        normArtist: String,
        compactArtist: String,
        rowTitleRaw: String,
        rowArtistRaw: String,
        displayNameRaw: String
    ): Int {
        val rowTitle = normalize(rowTitleRaw)
        val rowCompactTitle = normalizeCompact(rowTitleRaw)
        val rowArtist = normalize(rowArtistRaw)
        val rowCompactArtist = normalizeCompact(rowArtistRaw)
        val baseFileName = displayNameRaw.substringBeforeLast('.')
        val rowFile = normalize(baseFileName)
        val rowCompactFile = normalizeCompact(baseFileName)

        val isUnknownArtist = rowArtist.isEmpty() ||
            rowArtist == "unknown" ||
            rowArtist == "unknown artist" ||
            rowArtist == "artiste inconnu"

        val titleExact = (normTitle.isNotEmpty() && (rowTitle == normTitle || rowFile == normTitle)) ||
            (compactTitle.isNotEmpty() && (rowCompactTitle == compactTitle || rowCompactFile == compactTitle))

        val titlePartial = (normTitle.length >= 4 && (rowTitle.contains(normTitle) || normTitle.contains(rowTitle) || rowFile.contains(normTitle))) ||
            (compactTitle.length >= 4 && (rowCompactTitle.contains(compactTitle) || compactTitle.contains(rowCompactTitle) || rowCompactFile.contains(compactTitle)))

        val artistMatches = !isUnknownArtist && (
            (normArtist.isNotEmpty() && (rowArtist == normArtist || rowArtist.contains(normArtist) || normArtist.contains(rowArtist))) ||
                (compactArtist.isNotEmpty() && (rowCompactArtist == compactArtist || rowCompactArtist.contains(compactArtist)))
            )

        val fileHasArtist = (normArtist.isNotEmpty() && rowFile.contains(normArtist)) ||
            (compactArtist.isNotEmpty() && rowCompactFile.contains(compactArtist))

        return when {
            titleExact && (artistMatches || fileHasArtist) -> 100
            titlePartial && (artistMatches || fileHasArtist) -> 85
            titleExact && compactTitle.length >= 3 -> 75
            titlePartial && compactTitle.length >= 4 -> 60
            else -> 0
        }
    }

    private fun extractEmbeddedPictureFromUri(context: Context, uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val bytes = retriever.embeddedPicture
            if (bytes != null && bytes.isNotEmpty()) decodeSampledBitmap(bytes, 512) else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractEmbeddedPictureFromPath(path: String): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val bytes = retriever.embeddedPicture
            if (bytes != null && bytes.isNotEmpty()) decodeSampledBitmap(bytes, 512) else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractExactTrackSidecarBitmap(audioFilePath: String): Bitmap? {
        return runCatching {
            val audioFile = File(audioFilePath)
            val parentDir = audioFile.parentFile ?: return null
            if (!parentDir.exists() || !parentDir.isDirectory) return null

            val trackBaseName = audioFile.nameWithoutExtension
            val matchedFile = parentDir.listFiles()?.firstOrNull { f ->
                f.isFile && (
                    f.name.equals("$trackBaseName.jpg", ignoreCase = true) ||
                        f.name.equals("$trackBaseName.jpeg", ignoreCase = true) ||
                        f.name.equals("$trackBaseName.png", ignoreCase = true)
                    )
            } ?: return null

            decodeSampledFile(matchedFile.absolutePath, 512)
        }.getOrNull()
    }

    private fun decodeSampledBitmap(data: ByteArray, maxDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        opts.inSampleSize = calculateInSampleSize(opts.outWidth, opts.outHeight, maxDim)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    }

    private fun decodeSampledFile(path: String, maxDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        opts.inSampleSize = calculateInSampleSize(opts.outWidth, opts.outHeight, maxDim)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var inSampleSize = 1
        if (height > maxDim || width > maxDim) {
            val halfH = height / 2
            val halfW = width / 2
            while ((halfH / inSampleSize) >= maxDim && (halfW / inSampleSize) >= maxDim) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private fun normalize(raw: String): String {
        if (raw.isBlank()) return ""
        var s = raw.lowercase(Locale.ROOT)
        s = s.replace(Regex("^\\d{1,3}[\\s._-]+"), "")
        s = s.replace(Regex("\\s*[\\(\\[](?:feat\\.?|ft\\.?|official|remaster|lyric|audio|video|live)[^\\)\\]]*[\\)\\]]"), " ")
        s = s.replace(Regex("\\b(?:feat\\.?|ft\\.?)\\s+.*$"), " ")
        s = Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        s = s.replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun normalizeCompact(raw: String): String {
        return normalize(raw).replace(" ", "")
    }
}