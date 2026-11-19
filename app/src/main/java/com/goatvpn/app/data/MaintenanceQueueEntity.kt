package com.goatvpn.app.data

import androidx.room.Entity
import androidx.room.Index

/**
 * Durable bounded work queue. Removing a config from the in-memory process
 * never loses its pending maintenance item.
 */
@Entity(
    tableName = "maintenance_queue",
    primaryKeys = ["configId", "taskType"],
    indices = [Index(value = ["taskType", "enqueuedAt"])]
)
data class MaintenanceQueueEntity(
    val configId: String,
    val taskType: String,
    val enqueuedAt: Long = System.currentTimeMillis(),
    val attempts: Int = 0,
    val lastAttemptAt: Long? = null
)
