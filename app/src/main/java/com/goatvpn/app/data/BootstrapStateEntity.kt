package com.goatvpn.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Persistent source of truth for Bootstrap's two managed roles.
 *
 * A single row is used so Active and Reserve can be updated together.
 * A null ID means that role has not been assigned yet.
 */
@Entity(tableName = "bootstrap_state")
data class BootstrapStateEntity(
    @PrimaryKey
    val id: Int = 1,
    val activeConfigId: String? = null,
    val reserveConfigId: String? = null,
    val updatedAt: Long = System.currentTimeMillis()
)
