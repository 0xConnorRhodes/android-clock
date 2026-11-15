package com.bnyro.clock.domain.usecase

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.domain.repository.AlarmRepository
import com.bnyro.clock.util.AlarmHelper

class CreateUpdateDeleteAlarmUseCase(
    private val context: Context,
    private val alarmRepository: AlarmRepository
) {
    @RequiresApi(Build.VERSION_CODES.M)
    suspend fun createAlarm(alarm: Alarm) {
        alarm.dismissedAt = null
        // getLiveRepetitionStart: a one-shot created after the ring time had
        // already passed today armed on the spent run and self-disabled
        // before its first ring (see AlarmHelper.getLiveRepetitionStart).
        alarm.startDate = AlarmHelper.getLiveRepetitionStart(alarm)?.toEpochDay() ?: alarm.startDate
        if (AlarmHelper.hasRecurrenceEnded(alarm)) alarm.enabled = false
        val newId = alarmRepository.addAlarm(alarm)
        val alarmWithId = alarm.copy(id = newId)
        AlarmHelper.enqueue(context, alarmWithId)
    }

    @RequiresApi(Build.VERSION_CODES.M)
    suspend fun updateAlarm(alarm: Alarm) {
        alarm.dismissedAt = null
        // Re-enabling a spent-run alarm (a one-shot created late) must
        // re-anchor on the pending occurrence, same as createAlarm.
        alarm.startDate = AlarmHelper.getLiveRepetitionStart(alarm)?.toEpochDay() ?: alarm.startDate
        if (AlarmHelper.hasRecurrenceEnded(alarm)) alarm.enabled = false
        alarmRepository.updateAlarm(alarm)
        AlarmHelper.enqueue(context, alarm)
    }

    @RequiresApi(Build.VERSION_CODES.M)
    suspend fun dismissUpcomingAlarm(alarm: Alarm) {
        if (alarm.dismissedAt?.let { it > System.currentTimeMillis() } == true) return

        AlarmHelper.cancel(context, alarm)
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(alarm.id.toInt() + AlarmHelper.PRE_ALARM_ID_OFFSET)

        alarm.dismissedAt = AlarmHelper.getAlarmTime(alarm)
        if (AlarmHelper.hasRecurrenceEnded(alarm)) alarm.enabled = false
        alarmRepository.updateAlarm(alarm)
        AlarmHelper.enqueue(context, alarm)
    }

    /**
     * Fork divergence (sync): store an alarm doc from the server that won last-writer-wins and
     * (re)schedule it like a local edit. Unlike [updateAlarm] it keeps `dismissedAt` and
     * `startDate` as sent (that is how "dismiss upcoming" travels between devices) and only writes
     * back (as a local change) when the recurrence has ended, so re-applying never echoes.
     */
    @RequiresApi(Build.VERSION_CODES.M)
    suspend fun applyRemoteAlarm(remote: Alarm): Alarm {
        val previous = alarmRepository.findByUuid(remote.uuid)
        val stored = alarmRepository.saveRemote(remote)
        AlarmHelper.cancel(context, stored)

        val upcomingChanged = previous == null || stored.deleted || !stored.enabled ||
            previous.time != stored.time || previous.dismissedAt != stored.dismissedAt
        if (upcomingChanged) {
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.cancel(stored.id.toInt() + AlarmHelper.PRE_ALARM_ID_OFFSET)
        }
        if (stored.deleted) return stored

        if (stored.enabled && AlarmHelper.hasRecurrenceEnded(stored)) {
            stored.enabled = false
            alarmRepository.updateAlarm(stored)
        }
        AlarmHelper.enqueue(context, stored)
        return stored
    }

    suspend fun deleteAlarm(alarm: Alarm) {

        alarmRepository.deleteAlarm(alarm)
        AlarmHelper.cancel(context, alarm)
    }
}
