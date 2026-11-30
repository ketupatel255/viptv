package com.viptv.app.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "epg_programs",
    indices = [
        Index(value = ["channelTvgId", "startTime", "endTime"]),
        Index(value = ["channelNumber", "startTime", "endTime"])
    ]
)
data class EPGProgram(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val channelTvgId: String,
    val channelNumber: Int = 0,
    val title: String,
    val description: String = "",
    val category: String = "",
    val startTime: Long, // Epoch millis (UTC)
    val endTime: Long    // Epoch millis (UTC)
)
