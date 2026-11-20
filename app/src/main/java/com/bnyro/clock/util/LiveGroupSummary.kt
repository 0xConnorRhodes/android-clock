package com.bnyro.clock.util

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.Permission
import com.bnyro.clock.navigation.NotificationRouting

/**
 * App-owned group summary for the live timer/stopwatch notifications (fork divergence).
 *
 * With two or more live notifications Android AUTO-GROUPS them under a system-built
 * "Clock" summary card. That system summary has NO content intent: tapping the collapsed
 * card merely brings the task forward - MainActivity resumes on whatever tab it was on,
 * with no routing (the v37 phone bug report: timer + two stopwatches running, tap on the
 * Clock card, landed on the Alarm start tab). An app-posted group summary SUPPRESSES
 * autogrouping, and the system fires the SUMMARY's content intent on the collapsed-card
 * tap - so the summary carries a routed intent: soonest running (non-ringing) timer,
 * else the first running stopwatch, else a plain open.
 *
 * The summary posts only when BOTH services have live items (timer + stopwatch); a solo
 * live notification renders standalone (and promoted on API 36+) exactly as before, so
 * the single-notification paths are untouched. Children join [GROUP_KEY] via
 * `setGroup` so the system renders them as one group under this summary.
 *
 * TimerService and StopwatchService both live in the main process; they push their
 * current target here on every projection change and the summary is re-posted in place.
 */
object LiveGroupSummary {
    const val GROUP_KEY = "com.bnyro.clock.live"
    const val SUMMARY_TAG = "live_summary"

    /** Distinct notification id (stopwatch=1, timers use localIds, placeholder=71000). */
    private const val SUMMARY_ID = 20

    @Volatile
    private var timerTarget: NotificationRouting.Target.Timer? = null

    @Volatile
    private var timerTitle: CharSequence? = null

    @Volatile
    private var stopwatchTarget: NotificationRouting.Target.Stopwatch? = null

    @Volatile
    private var stopwatchTitle: CharSequence? = null

    fun setTimerEntry(context: Context, target: NotificationRouting.Target.Timer?, title: CharSequence?) {
        timerTarget = target
        timerTitle = title
        refresh(context)
    }

    fun setStopwatchEntry(context: Context, target: NotificationRouting.Target.Stopwatch?, title: CharSequence?) {
        stopwatchTarget = target
        stopwatchTitle = title
        refresh(context)
    }

    /** Timer wins: it is the time-critical surface (and the promoted one when solo). */
    fun resolveTarget(
        timer: NotificationRouting.Target.Timer?,
        stopwatch: NotificationRouting.Target.Stopwatch?
    ): NotificationRouting.Target? = timer ?: stopwatch

    private fun refresh(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        val liveCount = listOfNotNull(timerTarget, stopwatchTarget).size
        if (liveCount < 2) {
            // solo live notification renders (and promotes) standalone - no group card
            manager.cancel(SUMMARY_TAG, SUMMARY_ID)
            return
        }
        if (!Permission.NotificationPermission.hasPermission(context)) return

        val target = resolveTarget(timerTarget, stopwatchTarget)
        val text = when (target) {
            is NotificationRouting.Target.Timer -> timerTitle
            is NotificationRouting.Target.Stopwatch -> stopwatchTitle
            null -> null
        } ?: context.getString(R.string.app_name)
        val contentIntent = when (target) {
            is NotificationRouting.Target.Timer ->
                PendingIntent.getActivity(
                    context,
                    SUMMARY_ID,
                    NotificationRouting.timerTapIntent(context, target.id),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            is NotificationRouting.Target.Stopwatch ->
                PendingIntent.getActivity(
                    context,
                    SUMMARY_ID,
                    NotificationRouting.stopwatchTapIntent(context, target.id),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            null -> null
        }
        val builder = NotificationCompat.Builder(context, NotificationHelper.LIVE_SUMMARY_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
        contentIntent?.let { builder.setContentIntent(it) }
        manager.notify(SUMMARY_TAG, SUMMARY_ID, builder.build())
    }
}
