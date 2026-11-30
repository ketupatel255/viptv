package com.viptv.app.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "channels")
data class Channel(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val channelNumber: Int,
    val name: String,
    val tvgId: String,
    val logoUrl: String,
    val group: String,
    val streamUrl: String,
    val isFavorite: Boolean = false,
    val userAgent: String? = null,
    val drmType: String? = null,
    val drmLicenseUrl: String? = null,
    val drmKey: String? = null,
    val orderIndex: Int = 0,
    val providerId: Long = 1
)
