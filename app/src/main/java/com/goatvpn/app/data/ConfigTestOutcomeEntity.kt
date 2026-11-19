package com.goatvpn.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "config_test_outcomes",
    indices = [
        Index(value = ["configId", "testedAt"])
    ]
)
data class ConfigTestOutcomeEntity(

    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    val configId: String,

    // PASS, SLOW, FAIL, INCONCLUSIVE
    val status: String,

    val testedAt: Long
)
