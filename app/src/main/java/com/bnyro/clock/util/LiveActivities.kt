package com.bnyro.clock.util

import androidx.core.app.NotificationCompat
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.TimerObject
import com.bnyro.clock.domain.model.WatchState

/**
 * Selection + builder helpers for stopwatch/timer notifications that match
 * the platform clock on Android 16: an ongoing chronometer requested as a Live
 * Update (promoted card at the top of the shade + status-bar chip).
 *
 * Live Update eligibility (see Android's live-update docs): ongoing, a
 * content title, no custom RemoteViews, not colorized, not a group summary,
 * channel importance above MIN, POST_PROMOTED_NOTIFICATIONS in the manifest,
 * and [NotificationCompat.Builder.setRequestPromotedOngoing]. The system
 * then renders the chronometer as the large time on the promoted card and
 * as the status-bar chip while the value is positive.
 *
 * Multiple timers: the chip/card follows the running timer with the least
 * time remaining (soonest [TimerObject.endsAt]). Multiple stopwatches: the
 * chip/card follows the first *running* row in list order
 * ([StopwatchEntity.sortOrder]); paused rows stay in place but do not take
 * the chip, so dragging a running stopwatch above the others picks it.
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
     * counting down - paused/ringing timers never take the live chip.
     */
    fun featuredTimer(timers: List<TimerObject>): TimerObject? =
        timers.filter { !it.ringing && it.state.value == WatchState.RUNNING }
            .minByOrNull { it.endsAt }

    /**
     * Chronometer + Live Update flags. [running] posts a ticking count-up
     * (stopwatch) or count-down (timer, [countDown] = true) from [whenMs];
     * paused notifications stay ongoing but are not promoted.
     */
    fun NotificationCompat.Builder.applyLiveChronometer(
        running: Boolean,
        countDown: Boolean,
        whenMs: Long
    ): NotificationCompat.Builder {
        setOngoing(true)
        setOnlyAlertOnce(true)
        setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        setColorized(false)
        if (running) {
            setUsesChronometer(true)
            setChronometerCountDown(countDown)
            setWhen(whenMs)
            setShowWhen(true)
            setRequestPromotedOngoing(true)
        } else {
            setUsesChronometer(false)
            setShowWhen(false)
            setRequestPromotedOngoing(false)
        }
        return this
    }
}
