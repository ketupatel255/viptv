package com.viptv.app.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "providers")
data class Provider(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val name: String,
    val m3uUrl: String,
    val epgUrl: String? = null,
    val isEnabled: Boolean = true,
    val isMain: Boolean = false,
    val channelCount: Int = 0,
    val lastSyncTime: Long = 0
)
