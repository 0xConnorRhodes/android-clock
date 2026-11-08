package com.bnyro.clock.domain.model

import androidx.room.Entity
import androidx.room.PrimaryKey
import kotlin.math.max

/*
 * Fork divergence: state that upstream kept only in memory (running timers, the stopwatch)
 * or in SharedPreferences (timer presets), persisted so it survives process death and can be
 * synced with api.example.invalid/clock. Wire format: apps/api-example-com/docs/clock-sync-protocol.md.
 *
 * Instants in these rows are LOCAL wall-clock epoch ms; sync/SyncDocs converts them to server time
 * at the wire boundary. `updatedAt` is the exception: it is always server time (the LWW key).
 */

object TimerStates {
    const val RUNNING = "running"
    const val PAUSED = "paused"
    const val RINGING = "ringing"
}

/**
 * A running, paused or ringing timer. [localId] is the Int id [TimerService] uses for
 * notifications and PendingIntents; [uuid] is the synced id.
 */
@Entity(tableName = "timers")
data class TimerEntity(
    @PrimaryKey val uuid: String,
    val localId: Int,
    val label: String? = null,
    val durationMs: Long,
    val state: String,
    val endsAt: Long? = null,
    val remainingMs: Long? = null,
    // local only, never synced
    val ringtone: String? = null,
    val vibrate: Boolean = false,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
    val dirty: Boolean = false,
    val originDevice: String = "",
)

object StopwatchStates {
    const val IDLE = "idle"
    const val RUNNING = "running"
    const val PAUSED = "paused"
}

/**
 * One stopwatch. Historically a singleton row with the fixed id "stopwatch" (the legacy
 * unnamed default the legacy `POST /clock/stopwatch/{action}` API endpoints operate on);
 * since the multi-stopwatch support any number of rows can exist, created locally or by
 * the API with optional [label]s, ids are uuids. [laps] is a comma separated list of
 * total elapsed ms.
 */
@Entity(tableName = "stopwatch")
data class StopwatchEntity(
    @PrimaryKey val id: String = ID,
    val label: String? = null,
    val state: String = StopwatchStates.IDLE,
    val startedAt: Long? = null,
    val accumulatedMs: Long = 0,
    val laps: String = "",
    /** List position: 0 is the top of the list and the live-activity stopwatch. */
    val sortOrder: Int = 0,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
    val dirty: Boolean = false,
    val originDevice: String = "",
) {
    /** Wall-clock elapsed ms: accumulated time + the current run's span. */
    fun elapsed(now: Long): Long {
        val run = if (state == StopwatchStates.RUNNING && startedAt != null) now - startedAt else 0L
        return accumulatedMs + max(0L, run)
    }

    companion object {
        const val ID = "stopwatch"
        fun lapsToString(laps: List<Long>) = laps.joinToString(",")
        fun lapsFromString(laps: String) = laps.split(",").mapNotNull { it.toLongOrNull() }
    }
}

/** A timer quick-selection preset (replaces the upstream SharedPreferences CSV). */
@Entity(tableName = "presets")
data class PresetEntity(
    @PrimaryKey val uuid: String,
    val seconds: Int,
    val sortOrder: Int = 0,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
    val dirty: Boolean = false,
    val originDevice: String = "",
)

object OccurrenceStates {
    const val RINGING = "ringing"
    const val SNOOZED = "snoozed"
    const val DISMISSED = "dismissed"
    const val MISSED = "missed"
}

/**
 * Ring state of one alarm occurrence. [id] is "<alarmUuid>.<at>" where [at] is the nominal
 * (pre-snooze) ring instant, so phone and server derive the same id independently.
 */
@Entity(tableName = "occurrences")
data class OccurrenceEntity(
    @PrimaryKey val id: String,
    val alarmId: String,
    val at: Long,
    val status: String,
    val snoozeUntil: Long? = null,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
    val dirty: Boolean = false,
    val originDevice: String = "",
) {
    companion object {
        fun idOf(alarmUuid: String, at: Long) = "$alarmUuid.$at"
    }
}
