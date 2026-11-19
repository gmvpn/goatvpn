package com.goatvpn.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "test_traffic_stats")
data class TestTrafficStatsEntity(

    @PrimaryKey
    val id: Int = 1,

    @ColumnInfo(defaultValue = "0")
    val activeDirectBytes: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val activeProxyBytes: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val activeTestCount: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val activeRetryCount: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val standbyDirectBytes: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val standbyProxyBytes: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val standbyTestCount: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val standbyRetryCount: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val generalDirectBytes: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val generalProxyBytes: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val generalTestCount: Long = 0L,

    @ColumnInfo(defaultValue = "0")
    val generalRetryCount: Long = 0L
)