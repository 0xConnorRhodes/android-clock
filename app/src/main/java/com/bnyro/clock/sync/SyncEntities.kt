package com.bnyro.clock.sync

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Singleton row (id = 0) with the sync cursor and bookkeeping. */
@Entity(tableName = "sync_state")
data class SyncState(
    @PrimaryKey val id: Int = 0,
    val deviceId: String = "",
    val cursor: String? = null,
    val offsetMs: Long = 0,
    val lastSyncedAt: Long? = null,
    val lastAttemptAt: Long? = null,
    val lastError: String? = null,
    val pushEndpoint: String? = null,
)

/** A doc version this phone applied from a pull or a push; sent as `acks` on the next sync. */
@Entity(tableName = "sync_acks", primaryKeys = ["type", "id"])
data class SyncAck(
    val type: String,
    val id: String,
    val updatedAt: Long,
)
