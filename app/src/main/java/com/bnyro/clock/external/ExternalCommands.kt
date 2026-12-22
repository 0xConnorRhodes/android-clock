package com.bnyro.clock.external

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import com.bnyro.clock.AppContainer
import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.domain.model.TimerEntity
import com.bnyro.clock.domain.model.TimerStates
import com.bnyro.clock.domain.usecase.CreateUpdateDeleteAlarmUseCase
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.util.AlarmHelper
import com.bnyro.clock.util.services.AlarmService
import com.bnyro.clock.util.services.RingingOccurrence
import com.bnyro.clock.util.services.ServiceKicker
import java.util.UUID

/**
 * The standard Android AlarmClock intents: what the phone's default
 * digital assistant (the Muse app) sends this app. There is no custom
 * protocol and no other sender contract. SET_TIMER and SET_ALARM with
 * EXTRA_SKIP_UI are applied in the background with no dialog and no UI;
 * without EXTRA_SKIP_UI MainActivity keeps its picker dialogs. The
 * dismiss intents carry no identifier, so they act on the ringing item
 * or, for alarms, the next upcoming one, and for timers on every active
 * timer when nothing is ringing (the only identification-free reading).
 *
 * Commands from the Muse app that have no AlarmClock intent
 * (alarm.update as an in-place edit, alarm.dismiss_all as a distinct
 * operation) have no platform path and are not invented here: list
 * requests map to ACTION_SHOW_ALARMS / ACTION_SHOW_TIMERS, set maps to
 * the SET intents, cancel/dismiss map to the DISMISS intents.
 */
object ExternalCommands {

    fun isSilentSet(intent: Intent?): Boolean =
        intent != null &&
            intent.action in setOf(AlarmClock.ACTION_SET_TIMER, AlarmClock.ACTION_SET_ALARM) &&
            intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false)

    fun isDismiss(intent: Intent?): Boolean =
        intent?.action in setOf(AlarmClock.ACTION_DISMISS_ALARM, AlarmClock.ACTION_DISMISS_TIMER)

    /** Timer length in seconds from a SET_TIMER intent, or null when absent/invalid. */
    fun timerSeconds(intent: Intent): Int? =
        intent.getIntExtra(AlarmClock.EXTRA_LENGTH, 0).takeIf { it > 0 }

    fun timerLabel(intent: Intent): String? =
        intent.getStringExtra(AlarmClock.EXTRA_MESSAGE)?.takeIf { it.isNotBlank() }

    /** The alarm a SET_ALARM intent describes, enabled (a silent set must ring). */
    fun alarmFrom(intent: Intent, now: java.time.LocalDateTime = java.time.LocalDateTime.now()): Alarm {
        val hours = intent.getIntExtra(AlarmClock.EXTRA_HOUR, 0)
        val minutes = intent.getIntExtra(AlarmClock.EXTRA_MINUTES, 0)
        val days = intent.getIntArrayExtra(AlarmClock.EXTRA_DAYS)
            ?.map { it - 1 }
            ?.takeIf { it.isNotEmpty() }
        val ringingTone = intent.getStringExtra(AlarmClock.EXTRA_RINGTONE)
            .takeIf { it != AlarmClock.VALUE_RINGTONE_SILENT }
        // No EXTRA_DAYS means one-shot (the AlarmClock contract). It cannot
        // be modelled as all-weekdays with endOccurrences = 1: createAlarm
        // re-anchors the start date to the start of the current weekly run,
        // and the run's first day then counts as the single occurrence, so
        // an alarm set for later in the week lands disabled. Naming only
        // the next occurrence's weekday makes that day the run's first
        // (and only) occurrence under either anchoring.
        val oneShotDays = if (days == null) {
            val passed = now.toLocalTime().truncatedTo(java.time.temporal.ChronoUnit.MINUTES) >=
                java.time.LocalTime.of(hours, minutes)
            val nextDay = if (passed) now.toLocalDate().plusDays(1) else now.toLocalDate()
            listOf(nextDay.dayOfWeek.value % 7)
        } else {
            null
        }
        return Alarm(
            time = ((hours * 60 + minutes) * 60000).toLong(),
            label = intent.getStringExtra(AlarmClock.EXTRA_MESSAGE),
            enabled = true,
            days = days ?: oneShotDays!!,
            endOccurrences = 1.takeIf { days == null },
            soundUri = ringingTone,
            vibrate = intent.getBooleanExtra(AlarmClock.EXTRA_VIBRATE, false),
            soundEnabled = ringingTone != null
        )
    }

    /** Create and start a timer now: the same Room row a remote or UI start writes. */
    suspend fun createTimer(
        context: Context,
        container: AppContainer,
        seconds: Int,
        label: String? = null,
        now: Long = System.currentTimeMillis()
    ) {
        require(seconds > 0) { "timer length must be positive" }
        container.timerRepository.saveLocal(
            TimerEntity(
                uuid = UUID.randomUUID().toString(),
                localId = (now % Int.MAX_VALUE).toInt(),
                label = label,
                durationMs = seconds * 1000L,
                state = TimerStates.RUNNING,
                endsAt = now + seconds * 1000L,
                remainingMs = null,
                vibrate = true,
                updatedAt = SyncClock.now(),
            )
        )
        ServiceKicker.kickTimer(context)
    }

    suspend fun createAlarm(context: Context, container: AppContainer, alarm: Alarm) {
        CreateUpdateDeleteAlarmUseCase(context, container.alarmRepository).createAlarm(alarm)
    }

    /** Cancel timers: ringing ones first; if none ring, every active timer. Returns the count. */
    suspend fun dismissTimers(context: Context, container: AppContainer): Int {
        val active = container.timerRepository.getAll().filter { !it.deleted }
        val ringing = active.filter { it.state == TimerStates.RINGING }
        val targets = ringing.ifEmpty { active }
        targets.forEach {
            container.timerRepository.saveLocal(
                it.copy(deleted = true, updatedAt = SyncClock.now())
            )
        }
        if (targets.isNotEmpty()) ServiceKicker.kickTimer(context)
        return targets.size
    }

    /** The enabled alarm that rings next, or null when none is armed. */
    fun nextUpcomingAlarm(alarms: List<Alarm>): Alarm? =
        alarms.filter { it.enabled && !it.deleted }
            .minByOrNull { AlarmHelper.getAlarmTime(it) ?: Long.MAX_VALUE }

    /**
     * Dismiss an alarm: a ringing alarm is stopped through AlarmService's
     * dismiss action; otherwise the next upcoming alarm's next occurrence
     * is dismissed (skipped), exactly like the in-app dismiss-upcoming.
     * Returns true when something was dismissed.
     */
    suspend fun dismissAlarm(context: Context, container: AppContainer): Boolean {
        if (RingingOccurrence.current?.resolved == false) {
            context.sendBroadcast(
                Intent(AlarmService.ALARM_INTENT_ACTION)
                    .setPackage(context.packageName)
                    .putExtra(AlarmService.ACTION_EXTRA_KEY, AlarmService.DISMISS_ACTION)
            )
            return true
        }
        val next = nextUpcomingAlarm(container.alarmRepository.getAlarms()) ?: return false
        CreateUpdateDeleteAlarmUseCase(context, container.alarmRepository)
            .dismissUpcomingAlarm(next)
        return true
    }
}
