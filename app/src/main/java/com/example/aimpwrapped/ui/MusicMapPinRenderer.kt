package com.example.aimpwrapped.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.example.aimpwrapped.R
import com.example.aimpwrapped.data.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

object MusicMapPinRenderer {

    private val pinCache = LruCache<String, Bitmap>(150)

    fun clearCache() {
        pinCache.evictAll()
    }

    suspend fun getPinDrawable(
        context: Context,
        title: String,
        artist: String,
        playCount: Int
    ): BitmapDrawable = withContext(Dispatchers.Main) {
        val badgeText = when {
            playCount > 999 -> "999+"
            playCount > 1 -> playCount.toString()
            else -> ""
        }
        val key = "${AppDatabase.sanitizeArtist(artist).lowercase()}|${title.trim().lowercase()}|$badgeText"
        val cached = pinCache.get(key)
        if (cached != null && !cached.isRecycled) {
            return@withContext BitmapDrawable(context.resources, cached)
        }

        val root = LayoutInflater.from(context).inflate(R.layout.view_map_memory_pin, null, false)
        val ivCover = root.findViewById<ImageView>(R.id.ivPinCover)
        val tvBadge = root.findViewById<TextView>(R.id.tvPinCountBadge)

        if (badgeText.isEmpty()) {
            tvBadge.visibility = View.GONE
        } else {
            tvBadge.visibility = View.VISIBLE
            tvBadge.text = badgeText
        }

        val initialPlaceholder = ivCover.drawable
        AlbumArtStorage.bindTrackArt(ivCover, title, artist)

        // Attend jusqu'à 300 ms que la pochette disque soit appliquée sur l'ImageView
        var hasRealCover = false
        for (attempt in 0 until 10) {
            val current = ivCover.drawable
            if (current != null && current !== initialPlaceholder) {
                hasRealCover = true
                break
            }
            delay(30L)
        }

        val density = context.resources.displayMetrics.density
        val widthPx = (64f * density).toInt()
        val heightPx = (76f * density).toInt()

        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, widthPx, heightPx)

        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        root.draw(canvas)

        if (hasRealCover) {
            pinCache.put(key, bitmap)
        }
        BitmapDrawable(context.resources, bitmap)
    }
}