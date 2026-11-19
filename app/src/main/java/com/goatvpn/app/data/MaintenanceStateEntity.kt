package com.goatvpn.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Persistent progress marker for deferred maintenance and backend paging.
 * The cursor is opaque and is only advanced when the server returns it.
 */
@Entity(tableName = "maintenance_state")
data class MaintenanceStateEntity(
    @PrimaryKey
    val id: Int = 1,
    val apiCursor: String? = null,
    val lastApiSyncAt: Long? = null,
    val lastGeneralScanAt: Long? = null,
    val updatedAt: Long = System.currentTimeMillis()
)
