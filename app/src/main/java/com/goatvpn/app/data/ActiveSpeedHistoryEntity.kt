package com.goatvpn.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "active_speed_history",
    indices = [
        Index(value = ["configId", "testedAt"])
    ]
)
data class ActiveSpeedHistoryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val configId: String,
    val downloadSpeedKbps: Double,
    val testedAt: Long
)
