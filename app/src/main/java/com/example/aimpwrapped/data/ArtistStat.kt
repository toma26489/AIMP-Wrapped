package com.example.aimpwrapped.data

data class ArtistStat(
    val artist: String,
    val totalPlays: Int,
    val trackCount: Int,
    val lastPlayedAt: Long,
    val totalDurationMs: Long = 0L
)