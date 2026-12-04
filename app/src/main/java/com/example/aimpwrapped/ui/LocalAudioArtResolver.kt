package com.example.aimpwrapped.ui

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.ContextCompat
import com.example.aimpwrapped.data.AppDatabase
import java.io.File

object LocalAudioArtResolver {

    fun findAudioUriForTrack(context: Context, title: String, artist: String): Uri? {
        EnhancedCoverFinder.findAudioUri(context, title, artist)?.let { return it }

if (!hasAudioPermission(context)) return null
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val cleanArtist = AppDatabase.sanitizeArtist(artist)
        return queryMatchingAudioFiles(context, cleanTitle, cleanArtist).firstOrNull()?.contentUri
    }

    fun hasAudioPermission(context: Context): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun findCoverForTrack(context: Context, title: String, artist: String): Bitmap? {
        EnhancedCoverFinder.findCoverBitmap(context, title, artist)?.let { return it }

if (!hasAudioPermission(context)) return null
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val cleanArtist = AppDatabase.sanitizeArtist(artist)

        val candidates = queryMatchingAudioFiles(context, cleanTitle, cleanArtist)
        for (candidate in candidates) {
            val embedded = extractEmbeddedBitmap(context, candidate.contentUri)
            if (embedded != null) return embedded

            val thumbnail = extractSystemThumbnail(context, candidate.contentUri, candidate.albumId)
            if (thumbnail != null) return thumbnail

            val folderArt = extractFolderCover(candidate.filePath)
            if (folderArt != null) return folderArt
        }
        return null
    }

    private data class AudioCandidate(
        val contentUri: Uri,
        val albumId: Long,
        val filePath: String?,
        val artistMatches: Boolean
    )

    private fun queryMatchingAudioFiles(
        context: Context,
        cleanTitle: String,
        cleanArtist: String
    ): List<AudioCandidate> {
        val results = ArrayList<AudioCandidate>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DATA
        )

        val shortTitle = cleanTitle.substringBefore(" - ").trim().ifEmpty { cleanTitle }
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND (" +
            "LOWER(${MediaStore.Audio.Media.TITLE}) = ? OR " +
            "LOWER(${MediaStore.Audio.Media.TITLE}) LIKE ? OR " +
            "LOWER(${MediaStore.Audio.Media.DISPLAY_NAME}) LIKE ?)"
        val args = arrayOf(
            cleanTitle.lowercase(),
            "%${shortTitle.lowercase()}%",
            "%${shortTitle.lowercase()}%"
        )

        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val rowArtist = cursor.getString(artistCol).orEmpty()
                    val albumId = cursor.getLong(albumCol)
                    val path = if (dataCol >= 0) cursor.getString(dataCol) else null

                    val matchesArtist = cleanArtist.equals("Artiste inconnu", ignoreCase = true) ||
                        rowArtist.contains(cleanArtist, ignoreCase = true) ||
                        cleanArtist.contains(rowArtist, ignoreCase = true)

                    val uri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    results.add(AudioCandidate(uri, albumId, path, matchesArtist))
                }
            }
        }

        return results.sortedByDescending { it.artistMatches }
    }

    private fun extractEmbeddedBitmap(context: Context, uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val bytes = retriever.embeddedPicture ?: return null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractSystemThumbnail(context: Context, contentUri: Uri, albumId: Long): Bitmap? {
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val thumb = runCatching {
                context.contentResolver.loadThumbnail(contentUri, Size(320, 320), null)
            }.getOrNull()
            if (thumb != null) return thumb
        }

        if (albumId > 0L) {
            val albumArtUri = ContentUris.withAppendedId(
                Uri.parse("content://media/external/audio/albumart"),
                albumId
            )
            return runCatching {
                context.contentResolver.openInputStream(albumArtUri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            }.getOrNull()
        }
        return null
    }

    private fun extractFolderCover(filePath: String?): Bitmap? {
        if (filePath.isNullOrBlank()) return null
        return runCatching {
            val parent = File(filePath).parentFile ?: return@runCatching null
            val coverNames = listOf(
                "cover.jpg", "cover.jpeg", "cover.png",
                "folder.jpg", "folder.jpeg", "folder.png",
                "front.jpg", "album.jpg"
            )
            val match = parent.listFiles()?.firstOrNull { file ->
                file.isFile && coverNames.any { it.equals(file.name, ignoreCase = true) }
            } ?: return@runCatching null
            BitmapFactory.decodeFile(match.absolutePath)
        }.getOrNull()
    }
}