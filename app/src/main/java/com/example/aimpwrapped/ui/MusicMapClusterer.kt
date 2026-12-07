package com.example.aimpwrapped.ui

import android.graphics.Point
import com.example.aimpwrapped.data.AppDatabase
import com.example.aimpwrapped.data.PlayLogEntry
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import java.util.Locale
import kotlin.math.hypot

data class PlaceTrackSummary(
    val title: String,
    val artist: String,
    val playCount: Int,
    val totalDurationMs: Long,
    val lastPlayedAt: Long
)

data class MemoryMapCluster(
    val id: String,
    val center: GeoPoint,
    val totalPlays: Int,
    val totalDurationMs: Long,
    val placeLabel: String,
    val topTrackTitle: String,
    val topTrackArtist: String,
    val tracks: List<PlaceTrackSummary>,
    val entries: List<PlayLogEntry>
)

object MusicMapClusterer {

    fun clusterEntries(
        mapView: MapView,
        entries: List<PlayLogEntry>,
        clusterRadiusPx: Float
    ): List<MemoryMapCluster> {
        if (entries.isEmpty()) return emptyList()
        val projection = mapView.projection ?: return emptyList()

        data class ProjectedPoint(
            val entry: PlayLogEntry,
            val screenPt: Point
        )

        val projected = entries.mapNotNull { e ->
            val lat = e.latitude ?: return@mapNotNull null
            val lon = e.longitude ?: return@mapNotNull null
            if (lat == 0.0 && lon == 0.0) return@mapNotNull null
            val pt = projection.toPixels(GeoPoint(lat, lon), null)
            ProjectedPoint(e, pt)
        }

        val used = BooleanArray(projected.size)
        val clusters = ArrayList<MemoryMapCluster>()

        for (i in projected.indices) {
            if (used[i]) continue
            used[i] = true
            val seed = projected[i]
            val group = ArrayList<PlayLogEntry>()
            group.add(seed.entry)

            for (j in (i + 1) until projected.size) {
                if (used[j]) continue
                val candidate = projected[j]
                val dist = hypot(
                    (seed.screenPt.x - candidate.screenPt.x).toDouble(),
                    (seed.screenPt.y - candidate.screenPt.y).toDouble()
                )
                if (dist <= clusterRadiusPx) {
                    used[j] = true
                    group.add(candidate.entry)
                }
            }

            clusters.add(buildClusterSummary(i, group))
        }

        return clusters
    }

    private fun buildClusterSummary(index: Int, group: List<PlayLogEntry>): MemoryMapCluster {
        var sumLat = 0.0
        var sumLon = 0.0
        var totalDur = 0L
        val placeCounts = HashMap<String, Int>()

        data class TrackAcc(
            val title: String,
            val artist: String,
            var plays: Int,
            var durMs: Long,
            var lastTs: Long
        )

        val trackMap = LinkedHashMap<String, TrackAcc>()

        for (e in group) {
            sumLat += e.latitude ?: 0.0
            sumLon += e.longitude ?: 0.0
            totalDur += e.durationMs

            val place = e.placeName?.trim().orEmpty()
            if (place.isNotEmpty()) {
                placeCounts[place] = (placeCounts[place] ?: 0) + 1
            }

            val cleanArtist = AppDatabase.sanitizeArtist(e.artist)
            val key = "${cleanArtist.lowercase()}|${e.title.trim().lowercase()}"
            val acc = trackMap[key]
            if (acc == null) {
                trackMap[key] = TrackAcc(e.title.trim(), cleanArtist, 1, e.durationMs, e.playedAt)
            } else {
                acc.plays += 1
                acc.durMs += e.durationMs
                if (e.playedAt > acc.lastTs) acc.lastTs = e.playedAt
            }
        }

        val sortedTracks = trackMap.values
            .sortedWith(compareByDescending<TrackAcc> { it.plays }.thenByDescending { it.durMs }.thenByDescending { it.lastTs })
            .map { PlaceTrackSummary(it.title, it.artist, it.plays, it.durMs, it.lastTs) }

        val topTrack = sortedTracks.first()
        val bestPlace = placeCounts.maxByOrNull { it.value }?.key
            ?: String.format(Locale.US, "%.3f, %.3f", sumLat / group.size, sumLon / group.size)

        return MemoryMapCluster(
            id = "cluster_${index}_${group.size}",
            center = GeoPoint(sumLat / group.size, sumLon / group.size),
            totalPlays = group.size,
            totalDurationMs = totalDur,
            placeLabel = bestPlace,
            topTrackTitle = topTrack.title,
            topTrackArtist = topTrack.artist,
            tracks = sortedTracks,
            entries = group
        )
    }
}