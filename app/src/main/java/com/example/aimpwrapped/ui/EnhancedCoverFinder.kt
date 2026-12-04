package com.example.aimpwrapped.ui

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import java.io.File
import java.text.Normalizer
import java.util.Locale

object EnhancedCoverFinder {

    private data class AudioMatch(
        val uri: Uri,
        val albumId: Long,
        val filePath: String?,
        val score: Int
    )

    private val FOLDER_COVER_NAMES = setOf(
        "cover.jpg", "cover.jpeg", "cover.png", "cover.webp",
        "folder.jpg", "folder.jpeg", "folder.png", "folder.webp",
        "front.jpg", "front.jpeg", "front.png",
        "album.jpg", "album.jpeg", "album.png",
        "albumart.jpg", "albumart.jpeg", "albumart.png"
    )

    fun findAudioUri(context: Context, title: String, artist: String): Uri? {
        if (!LocalAudioArtResolver.hasAudioPermission(context)) return null
        return findBestAudioMatch(context, title, artist)?.uri
    }

    fun findCoverBitmap(context: Context, title: String, artist: String): Bitmap? {
        if (!LocalAudioArtResolver.hasAudioPermission(context)) return null
        val match = findBestAudioMatch(context, title, artist) ?: return null

        extractEmbeddedPictureFromUri(context, match.uri)?.let { return it }
        if (!match.filePath.isNullOrBlank()) {
            extractEmbeddedPictureFromPath(match.filePath)?.let { return it }
            extractFolderCoverBitmap(match.filePath)?.let { return it }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                context.contentResolver.loadThumbnail(match.uri, Size(512, 512), null)
            }.getOrNull()?.let { return it }
        }

        if (match.albumId > 0L) {
            val albumArtUri = ContentUris.withAppendedId(
                Uri.parse("content://media/external/audio/albumart"),
                match.albumId
            )
            runCatching {
                context.contentResolver.openInputStream(albumArtUri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            }.getOrNull()?.let { return it }
        }

        return null
    }

    private fun findBestAudioMatch(context: Context, rawTitle: String, rawArtist: String): AudioMatch? {
        return queryMediaStore(context, rawTitle, rawArtist, onlyMusic = true)
            ?: queryMediaStore(context, rawTitle, rawArtist, onlyMusic = false)
    }

    private fun queryMediaStore(
        context: Context,
        rawTitle: String,
        rawArtist: String,
        onlyMusic: Boolean
    ): AudioMatch? {
        val normTitle = normalize(rawTitle)
        val compactTitle = normalizeCompact(rawTitle)
        val normArtist = normalize(rawArtist)
        val compactArtist = normalizeCompact(rawArtist)
        if (normTitle.isEmpty() && compactTitle.isEmpty()) return null

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATA
        )

        val selection = if (onlyMusic) "${MediaStore.Audio.Media.IS_MUSIC} != 0" else null
        var bestMatch: AudioMatch? = null

        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val rowTitleRaw = cursor.getString(titleCol).orEmpty()
                    val rowArtistRaw = cursor.getString(artistCol).orEmpty()
                    val displayNameRaw = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                    val filePath = if (dataCol >= 0) cursor.getString(dataCol) else null
                    val albumId = if (albumCol >= 0) cursor.getLong(albumCol) else 0L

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

                    val titleExact = (normTitle.isNotEmpty() && rowTitle == normTitle) ||
                        (compactTitle.isNotEmpty() && rowCompactTitle == compactTitle)

                    val titlePartial = (normTitle.length >= 4 && (rowTitle.contains(normTitle) || normTitle.contains(rowTitle))) ||
                        (compactTitle.length >= 4 && (rowCompactTitle.contains(compactTitle) || compactTitle.contains(rowCompactTitle)))

                    val artistMatches = !isUnknownArtist && (
                        (normArtist.isNotEmpty() && (rowArtist == normArtist || rowArtist.contains(normArtist) || normArtist.contains(rowArtist))) ||
                            (compactArtist.isNotEmpty() && (rowCompactArtist == compactArtist || rowCompactArtist.contains(compactArtist)))
                        )

                    val fileHasTitle = (normTitle.isNotEmpty() && rowFile.contains(normTitle)) ||
                        (compactTitle.isNotEmpty() && rowCompactFile.contains(compactTitle))
                    val fileHasArtist = (normArtist.isNotEmpty() && rowFile.contains(normArtist)) ||
                        (compactArtist.isNotEmpty() && rowCompactFile.contains(compactArtist))

                    val score = when {
                        titleExact && artistMatches -> 100
                        titleExact && fileHasArtist -> 90
                        fileHasTitle && fileHasArtist -> 85
                        titlePartial && artistMatches -> 80
                        titleExact && isUnknownArtist && compactTitle.length >= 3 -> 72
                        (rowFile == normTitle || rowCompactFile == compactTitle) && compactTitle.length >= 3 -> 68
                        else -> 0
                    }

                    if (score > (bestMatch?.score ?: 0)) {
                        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        bestMatch = AudioMatch(uri, albumId, filePath, score)
                        if (score == 100) break
                    }
                }
            }
        }

        return bestMatch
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

    private fun extractFolderCoverBitmap(audioFilePath: String): Bitmap? {
        return runCatching {
            val audioFile = File(audioFilePath)
            val parentDir = audioFile.parentFile ?: return null
            if (!parentDir.exists() || !parentDir.isDirectory) return null

            val trackBaseName = audioFile.nameWithoutExtension.lowercase(Locale.ROOT)
            val candidates = parentDir.listFiles() ?: return null

            val matchedFile = candidates.firstOrNull { f ->
                f.isFile && f.name.lowercase(Locale.ROOT) in FOLDER_COVER_NAMES
            } ?: candidates.firstOrNull { f ->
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