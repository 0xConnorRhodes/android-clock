package com.bnyro.clock.util

import android.os.Build
import android.text.format.DateUtils
import androidx.core.app.NotificationCompat
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.TimerObject
import com.bnyro.clock.domain.model.WatchState

/**
 * Selection + builder helpers for stopwatch/timer Live Updates.
 *
 * the platform clock's status-bar chip and the large shade time are SystemUI's
 * promoted ongoing template. The system only assigns
 * [android.app.Notification.FLAG_PROMOTED_ONGOING] when the notification
 * has promotable characteristics: ongoing, a title, a standard style,
 * [NotificationCompat.Builder.setRequestPromotedOngoing], not colorized,
 * not a group summary, and **no custom RemoteViews**. A custom chronometer
 * layout is ineligible, so it cannot be the chip, and theme attributes in
 * that layout resolve against the app theme - on a dark shade the time and
 * the Pause/Lap labels come out dark-on-dark.
 *
 * The chronometer therefore stays the platform one (`setUsesChronometer` +
 * `setWhen`). While it is running the system draws the ticking time in the
 * chip and, when it promotes the notification, large on the shade card.
 * Actions are platform actions so their labels use the shade's own colors.
 *
 * Multiple timers: the chip follows the running timer with the least time
 * remaining (soonest [TimerObject.endsAt]). Multiple stopwatches: the chip
 * follows the first *running* row in list order
 * ([StopwatchEntity.sortOrder]).
 */
object LiveActivities {
    /**
     * First running stopwatch in the user's list (lowest
     * [StopwatchEntity.sortOrder] among [StopwatchStates.RUNNING] rows).
     * Paused/idle rows never become the live activity.
     */
    fun featuredStopwatch(rows: List<StopwatchEntity>): StopwatchEntity? =
        rows.filter { it.state == StopwatchStates.RUNNING }
            .minWithOrNull(compareBy(StopwatchEntity::sortOrder, StopwatchEntity::id))

    /**
     * Running, non-ringing timer that will finish soonest. Null if nothing is
     * counting down - paused/ringing timers never take the chip.
     */
    fun featuredTimer(timers: List<TimerObject>): TimerObject? =
        timers.filter { !it.ringing && it.state.value == WatchState.RUNNING }
            .minByOrNull { it.endsAt }

    /**
     * Platform chronometer Live Update. [running] posts a ticking count-up
     * (stopwatch) or count-down (timer, [countDown] = true) from [whenMs].
     * Paused notifications stay ongoing, show a frozen time as content text,
     * and are not promoted.
     *
     * Callers add platform [NotificationCompat.Action]s themselves. This
     * method does not set a custom content view.
     */
    fun NotificationCompat.Builder.applyLiveChronometer(
        title: CharSequence,
        running: Boolean,
        countDown: Boolean,
        whenMs: Long
    ): NotificationCompat.Builder {
        setOngoing(true)
        setOnlyAlertOnce(true)
        setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        setColorized(false)
        setContentTitle(title)
        // Custom views and a non-standard style both disqualify promotion.
        setStyle(null)
        setCustomContentView(null)
        setCustomBigContentView(null)
        setCustomHeadsUpContentView(null)
        if (running) {
            setWhen(whenMs)
            setShowWhen(true)
            setUsesChronometer(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                setChronometerCountDown(countDown)
            }
            setContentText(null)
            setRequestPromotedOngoing(true)
        } else {
            setUsesChronometer(false)
            setShowWhen(false)
            setRequestPromotedOngoing(false)
            val seconds = if (countDown) {
                ((whenMs - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            } else {
                ((System.currentTimeMillis() - whenMs) / 1000).coerceAtLeast(0)
            }
            setContentText(DateUtils.formatElapsedTime(seconds))
        }
        return this
    }
}
