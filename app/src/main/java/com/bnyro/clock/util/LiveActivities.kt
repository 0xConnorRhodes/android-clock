package com.bnyro.clock.util

import android.app.Notification
import android.os.Build
import android.text.format.DateUtils
import androidx.core.app.NotificationBuilderWithBuilderAccessor
import androidx.core.app.NotificationCompat
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.TimerObject
import com.bnyro.clock.domain.model.WatchState

/**
 * Selection + builder helpers for stopwatch/timer Live Updates.
 *
 * the platform clock's shade card is a promoted [Notification.MetricStyle]. The
 * large time on the right of the "Clock" header is a chronometer metric;
 * the status-bar chip shows that same metric when the framework's metric
 * renderer is on. Pause and Lap are platform actions, so the shade draws
 * them as its own pills and colors the labels for night mode.
 *
 * androidx's [NotificationCompat.MetricStyle] only calls the platform style
 * on API 37+. This app calls [Notification.MetricStyle] directly so API 36
 * (the phone) can attach it. The call is hidden on images that compiled the
 * API out; the catch leaves the platform chronometer in place.
 *
 * A custom RemoteViews chronometer is ineligible for
 * [android.app.Notification.FLAG_PROMOTED_ONGOING], and its theme colors
 * resolve against the app theme (dark-on-dark on the phone's shade).
 * Devices whose framework does not expose MetricStyle keep the platform
 * chronometer (`setUsesChronometer` + `setWhen`) instead.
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
     * Live Update for a running stopwatch ([countDown] false, [whenMs] is the
     * start) or timer ([countDown] true, [whenMs] is the end). Paused
     * notifications stay ongoing, show a frozen time, and are not promoted.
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
        setCustomContentView(null)
        setCustomBigContentView(null)
        setCustomHeadsUpContentView(null)
        // Chronometer extras are the fallback when MetricStyle is unavailable.
        // A successful metric style turns them off so the shade does not also
        // draw the small "Clock · 00:08" slot.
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
        setStyle(LiveTimeStyle(running, countDown, whenMs, title))
        return this
    }

    /**
     * DeskClock's stopwatch/timer card: one chronometer metric. The label is
     * the feature name ("Stopwatch"), which the promoted template places
     * under the app name while the metric value is the large time.
     */
    private class LiveTimeStyle(
        private val running: Boolean,
        private val countDown: Boolean,
        private val whenMs: Long,
        private val label: CharSequence
    ) : NotificationCompat.Style() {
        override fun apply(builder: NotificationBuilderWithBuilderAccessor) {
            if (Build.VERSION.SDK_INT < 36) return
            try {
                builder.builder.setStyle(metricStyle())
            } catch (_: Throwable) {
                // Hidden or unmocked on this image. The chronometer extras remain.
                return
            }
            // The header chronometer is the chip on images whose SystemUI
            // ignores MetricStyle. Drop it only when that renderer is on, or
            // the shade shows both the huge time and "Clock · 00:08".
            if (!metricRendererEnabled()) return
            val appName = mBuilder?.mContext?.getText(R.string.app_name)
            if (!appName.isNullOrEmpty()) builder.builder.setContentTitle(appName)
            builder.builder.setContentText(null)
            builder.builder.setShowWhen(false)
            builder.builder.setUsesChronometer(false)
        }

        private fun metricStyle(): Notification.Style {
            val timeClass = Class.forName("android.app.Notification\$Metric\$TimeDifference")
            val format = timeClass.getField("FORMAT_CHRONOMETER").getInt(null)
            // Core-library desugaring rewrites java.time.* to j$.time.*, which is
            // not the framework method's parameter type. Use the long
            // elapsedRealtime factories, and the platform Duration class by name.
            val value = if (running) {
                val elapsed = android.os.SystemClock.elapsedRealtime() -
                    (System.currentTimeMillis() - whenMs)
                val name = if (countDown) "forTimer" else "forStopwatch"
                timeClass.getMethod(name, java.lang.Long.TYPE, java.lang.Integer.TYPE)
                    .invoke(null, elapsed, format)
            } else {
                val millis = if (countDown) {
                    (whenMs - System.currentTimeMillis()).coerceAtLeast(0)
                } else {
                    (System.currentTimeMillis() - whenMs).coerceAtLeast(0)
                }
                val durationClass = Class.forName("java.time.Duration")
                val duration = durationClass.getMethod("ofMillis", java.lang.Long.TYPE)
                    .invoke(null, millis)
                val name = if (countDown) "forPausedTimer" else "forPausedStopwatch"
                timeClass.getMethod(name, durationClass, java.lang.Integer.TYPE)
                    .invoke(null, duration, format)
            }
            val metricClass = Class.forName("android.app.Notification\$Metric")
            val valueClass = Class.forName("android.app.Notification\$Metric\$MetricValue")
            val metric = metricClass.getConstructor(valueClass, CharSequence::class.java)
                .newInstance(value, label)
            val style = Class.forName("android.app.Notification\$MetricStyle")
                .getConstructor().newInstance()
            style.javaClass.getMethod("addMetric", metricClass).invoke(style, metric)
            return style as Notification.Style
        }

        private fun metricRendererEnabled(): Boolean = try {
            val method = Class.forName("android.app.Flags").getDeclaredMethod("apiMetricStyle")
            method.invoke(null) as? Boolean == true
        } catch (_: Throwable) {
            false
        }
    }
}
