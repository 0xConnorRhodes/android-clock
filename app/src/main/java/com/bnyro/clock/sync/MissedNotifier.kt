package com.bnyro.clock.sync

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.domain.model.Permission
import com.bnyro.clock.navigation.NotificationRouting
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.ui.MainActivity
import com.bnyro.clock.util.NotificationHelper
import com.bnyro.clock.util.TimeHelper

/**
 * Silent "missed" notifications for rings this phone never got to play: a timer or alarm that
 * reached the phone (or was restored after process death) only after its ring time had passed.
 */
object MissedNotifier {
    private const val MISSED_TIMER_ID_OFFSET = 9000
    private const val MISSED_REMOTE_ALARM_ID_OFFSET = 8000

    @SuppressLint("MissingPermission")
    fun timer(context: Context, localId: Int, label: String?) {
        Telemetry.event("missed_timer", mapOf("label" to label))
        if (!Permission.NotificationPermission.hasPermission(context)) return
        val contentIntent = PendingIntent.getActivity(
            context,
            localId,
            // expired-while-away timer: same routing as a live timer notification - timer tab
            // with that timer's card focused
            NotificationRouting.timerTapIntent(context, localId)
                .setAction(AlarmClock.ACTION_SHOW_TIMERS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        NotificationManagerCompat.from(context).notify(
            MISSED_TIMER_ID_OFFSET + (localId and 0xffff),
            NotificationCompat.Builder(context, NotificationHelper.MISSED_ALARM_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setSilent(true)
                .setContentTitle(
                    label?.takeIf { it.isNotBlank() }
                        ?.let { context.getString(R.string.missed_named_timer, it) }
                        ?: context.getString(R.string.missed_timer)
                )
                .setContentText(context.getString(R.string.missed_timer_content))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build()
        )
    }

    @SuppressLint("MissingPermission")
    fun alarm(context: Context, alarm: Alarm) {
        Telemetry.event("missed_alarm", mapOf("alarm" to alarm.uuid))
        if (!Permission.NotificationPermission.hasPermission(context)) return
        val contentIntent = PendingIntent.getActivity(
            context,
            alarm.id.toInt(),
            Intent(context, MainActivity::class.java).setAction(AlarmClock.ACTION_SHOW_ALARMS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val time = TimeHelper.millisToFormatted(context, alarm.time)
        NotificationManagerCompat.from(context).notify(
            alarm.id.toInt() + MISSED_REMOTE_ALARM_ID_OFFSET,
            NotificationCompat.Builder(context, NotificationHelper.MISSED_ALARM_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setSilent(true)
                .setContentTitle(
                    alarm.label?.takeIf { it.isNotBlank() }
                        ?.let { context.getString(R.string.named_alarm_missed, it, time) }
                        ?: context.getString(R.string.alarm_missed, time)
                )
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build()
        )
    }
}
