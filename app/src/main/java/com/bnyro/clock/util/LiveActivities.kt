package com.bnyro.clock.util

import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.TimerObject
import com.bnyro.clock.domain.model.WatchState

/**
 * Selection + builder helpers for stopwatch/timer notifications that match
 * the platform clock on Android 16: an ongoing chronometer requested as a Live
 * Update (promoted card at the top of the shade + status-bar chip), with
 * the elapsed/remaining time drawn large on the card.
 *
 * The large time is a custom RemoteViews Chronometer. SystemUI's promoted
 * header (app name left, huge time right) only applies when the system
 * assigns FLAG_PROMOTED_ONGOING; that flag is off for third-party apps on
 * several Android 16 builds (including the google_apis AVD and crDroid
 * unless the user enabled Live Updates), so the standard template keeps
 * the tiny `Title · 00:17` when-slot. Custom views are the layout we
 * actually control, and they match the platform clock's card: "Clock" in the
 * system header, large `00:08` on the right, title underneath, Pause/Lap.
 *
 * Promotion extras are still set so a ROM that does promote us can show
 * the status-bar chip. Live Update eligibility otherwise: ongoing, a
 * content title, not colorized, not a group summary, channel importance
 * above MIN, POST_PROMOTED_NOTIFICATIONS in the manifest, and
 * [NotificationCompat.Builder.setRequestPromotedOngoing].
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
     * counting down - paused/ringing timers never take the chip.
     */
    fun featuredTimer(timers: List<TimerObject>): TimerObject? =
        timers.filter { !it.ringing && it.state.value == WatchState.RUNNING }
            .minByOrNull { it.endsAt }

    /**
     * ElapsedRealtime base for a RemoteViews Chronometer whose zero is
     * wall-clock [whenMs] (start for a stopwatch, end for a countdown).
     */
    fun chronometerBase(
        whenMs: Long,
        nowWall: Long = System.currentTimeMillis(),
        nowElapsed: Long = SystemClock.elapsedRealtime()
    ): Long = nowElapsed + (whenMs - nowWall)

    /**
     * Chronometer + the platform clock card layout. [running] posts a ticking
     * count-up (stopwatch) or count-down (timer, [countDown] = true) from
     * [whenMs]; paused notifications stay ongoing but are not promoted.
     */
    fun NotificationCompat.Builder.applyLiveChronometer(
        context: Context,
        title: CharSequence,
        running: Boolean,
        countDown: Boolean,
        whenMs: Long,
        actions: List<Pair<CharSequence, PendingIntent>> = emptyList()
    ): NotificationCompat.Builder {
        setOngoing(true)
        setOnlyAlertOnce(true)
        setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        setColorized(false)
        setContentTitle(title)
        // Header must not also show the tiny `· 00:17` when-slot; the large
        // Chronometer in the custom view is the time.
        setShowWhen(false)
        setUsesChronometer(false)
        val views = liveRemoteViews(context, title, running, countDown, whenMs, actions)
        setStyle(NotificationCompat.DecoratedCustomViewStyle())
        setCustomContentView(views)
        setCustomBigContentView(views)
        if (running) {
            setWhen(whenMs)
            setRequestPromotedOngoing(true)
        } else {
            setRequestPromotedOngoing(false)
        }
        return this
    }

    fun liveRemoteViews(
        context: Context,
        title: CharSequence,
        running: Boolean,
        countDown: Boolean,
        whenMs: Long,
        actions: List<Pair<CharSequence, PendingIntent>> = emptyList()
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.notification_live_chronometer)
        views.setTextViewText(R.id.live_title, title)
        val base = chronometerBase(whenMs)
        if (running) {
            views.setChronometer(R.id.live_chronometer, base, null, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                views.setChronometerCountDown(R.id.live_chronometer, countDown)
            }
        } else {
            views.setChronometer(R.id.live_chronometer, base, null, false)
            val seconds = if (countDown) {
                ((whenMs - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            } else {
                ((System.currentTimeMillis() - whenMs) / 1000).coerceAtLeast(0)
            }
            views.setTextViewText(R.id.live_chronometer, DateUtils.formatElapsedTime(seconds))
        }
        views.bindActions(actions)
        return views
    }

    private fun RemoteViews.bindActions(actions: List<Pair<CharSequence, PendingIntent>>) {
        val slots = listOf(R.id.live_action_1, R.id.live_action_2)
        if (actions.isEmpty()) {
            setViewVisibility(R.id.live_actions, View.GONE)
            return
        }
        setViewVisibility(R.id.live_actions, View.VISIBLE)
        slots.forEachIndexed { i, id ->
            val action = actions.getOrNull(i)
            if (action == null) {
                setViewVisibility(id, View.GONE)
            } else {
                setViewVisibility(id, View.VISIBLE)
                setTextViewText(id, action.first)
                setOnClickPendingIntent(id, action.second)
            }
        }
    }
}
