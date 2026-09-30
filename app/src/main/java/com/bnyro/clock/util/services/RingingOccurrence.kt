package com.bnyro.clock.util.services

import android.content.Context
import com.bnyro.clock.App
import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.domain.model.OccurrenceStates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors

/**
 * Fork divergence (sync): the alarm occurrence [AlarmService] is ringing right now, so every way
 * of ending a ring (notification action, [com.bnyro.clock.presentation.screens.alarm.AlarmActivity],
 * volume keys, timeout, a remote dismiss/snooze) records the same `occurrence` doc.
 */
object RingingOccurrence {
    data class Current(val alarmId: Long, val alarmUuid: String, val at: Long) {
        @Volatile
        var resolved: Boolean = false

        @Volatile
        var lastLocalStamp: Long = 0L
    }

    @Volatile
    var current: Current? = null

    // single thread + fair mutex: ringing -> snoozed/dismissed writes must land in order
    private val scope = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    )
    private val writeLock = Mutex()

    fun start(context: Context, alarm: Alarm, at: Long): Current {
        val ringing = Current(alarm.id, alarm.uuid, at)
        current = ringing
        record(context, ringing, OccurrenceStates.RINGING)
        return ringing
    }

    /**
     * A local snooze of [alarm]. Records it on the ringing occurrence and returns that
     * occurrence's nominal instant, or null if [alarm] isn't the one ringing.
     */
    fun recordSnooze(context: Context, alarm: Alarm, snoozeUntil: Long): Long? {
        val ringing = current?.takeIf { it.alarmId == alarm.id && !it.resolved } ?: return null
        ringing.resolved = true
        record(context, ringing, OccurrenceStates.SNOOZED, snoozeUntil)
        return ringing.at
    }

    fun recordMissed(context: Context) {
        val ringing = current?.takeIf { !it.resolved } ?: return
        ringing.resolved = true
        record(context, ringing, OccurrenceStates.MISSED)
    }

    /** The ring ended without snooze/timeout/remote action: the user dismissed it. */
    fun finish(context: Context) {
        val ringing = current ?: return
        current = null
        if (ringing.resolved) return
        ringing.resolved = true
        record(context, ringing, OccurrenceStates.DISMISSED)
    }

    private fun record(context: Context, ringing: Current, status: String, snoozeUntil: Long? = null) {
        if (ringing.alarmUuid.isBlank()) return
        val repository = (context.applicationContext as App).container.occurrenceRepository
        scope.launch {
            writeLock.withLock {
                runCatching {
                    ringing.lastLocalStamp =
                        repository.record(ringing.alarmUuid, ringing.at, status, snoozeUntil)
                }
            }
        }
    }
}
