package com.example.aimpwrapped.data

data class TrackEntity(
    val id: Long = 0L,
    val title: String,
    val artist: String,
    val playCount: Int,
    val lastPlayedAt: Long,
    val totalDurationMs: Long = 0L
)