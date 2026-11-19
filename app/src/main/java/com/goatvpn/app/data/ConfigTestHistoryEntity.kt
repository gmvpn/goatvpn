package com.goatvpn.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "config_test_history",
    indices = [
        Index(value = ["configId", "testedAt"])
    ]
)
data class ConfigTestHistoryEntity(

    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    val configId: String,

    val pingMs: Long?,

    val downloadSpeedKbps: Double,

    val testedAt: Long
)
