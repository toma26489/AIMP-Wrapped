package com.example.aimpwrapped.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat

object LocalAudioArtResolver {

    fun findAudioUriForTrack(context: Context, title: String, artist: String): Uri? {
        return EnhancedCoverFinder.findAudioUri(context, title, artist)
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
        return EnhancedCoverFinder.findCoverBitmap(context, title, artist)
    }
}