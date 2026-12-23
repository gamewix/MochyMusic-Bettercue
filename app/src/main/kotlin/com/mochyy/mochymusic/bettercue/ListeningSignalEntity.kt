package com.mochyy.mochymusic.bettercue

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "listening_signals",
    indices = [
        Index(value = ["songId"]),
        Index(value = ["timestamp"]),
        Index(value = ["timeBucket"]),
    ],
)
data class ListeningSignalEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val songId: String,
    val artistIds: String,
    val artistNames: String,
    val genres: String,
    val completionRatio: Float,
    val isEarlySkip: Boolean,
    val isManualPick: Boolean,
    val timestamp: Long,
    val timeBucket: String,
)
