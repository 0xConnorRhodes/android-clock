package com.bnyro.clock.util

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import com.bnyro.clock.R
import com.bnyro.clock.util.receivers.DeleteNotificationChannelReceiver

object NotificationHelper {
    /**
     * Ongoing stopwatch/timer channels. New ids: existing `stopwatch`/`timer`
     * channels were IMPORTANCE_LOW (Silent section) and importance cannot be
     * raised. DEFAULT + no sound matches the platform clock: prominent, not noisy.
     * Live Updates require importance above MIN.
     */
    const val STOPWATCH_CHANNEL = "stopwatch_live"
    const val TIMER_CHANNEL = "timer_live"
    const val TIMER_FINISHED_CHANNEL = "timer_finished"
    const val LIVE_SUMMARY_CHANNEL = "live_summary"
    const val ALARM_CHANNEL = "alarm"
    const val MISSED_ALARM_CHANNEL = "missed_alarm"
    const val SYNC_CHANNEL = "sync"
    const val REMOTE_COMMANDS_CHANNEL = "remote_commands"

    val vibrationPattern = longArrayOf(1000, 1000, 1000, 1000, 1000)

    val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /**
     * Create a temporary dynamic notification channel.
     *
     * The returned intent must be called when the notification is dismissed to delete the channel!
     */
    fun createDynamicChannel(
        context: Context,
        @StringRes nameRes: Int,
        channelId: String,
        ringtoneUri: Uri?,
        vibrationPattern: LongArray?
    ): Intent {
        val nManager = NotificationManagerCompat.from(context)

        val channel = NotificationChannelCompat.Builder(
            channelId,
            NotificationManagerCompat.IMPORTANCE_MAX
        )
            .setName(context.getString(nameRes))

        if (ringtoneUri != null) channel.setSound(ringtoneUri, audioAttributes)
        if (vibrationPattern != null) channel.setVibrationPattern(vibrationPattern)
        channel.setVibrationEnabled(vibrationPattern != null)

        nManager.createNotificationChannel(channel.build())

        return Intent(context, DeleteNotificationChannelReceiver::class.java)
            .putExtra(
                DeleteNotificationChannelReceiver.NOTIFICATION_CHANNEL_ID_EXTRA,
                channelId
            )
    }

    fun createStaticNotificationChannels(context: Context) {
        val nManager = NotificationManagerCompat.from(context)

        val channels = listOf(
            NotificationChannelCompat.Builder(
                STOPWATCH_CHANNEL,
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            )
                .setName(context.getString(R.string.stopwatch))
                .setSound(null, null)
                .setVibrationEnabled(false)
                .build(),
            NotificationChannelCompat.Builder(
                TIMER_CHANNEL,
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            )
                .setName(context.getString(R.string.timer))
                .setSound(null, null)
                .setVibrationEnabled(false)
                .build(),
            NotificationChannelCompat.Builder(
                TIMER_FINISHED_CHANNEL,
                NotificationManagerCompat.IMPORTANCE_MAX
            )
                .setName(context.getString(R.string.timer_finished))
                .build(),
            // App-owned live group summary (suppresses autogrouping so the collapsed
            // "Clock" card fires a routed intent). MIN: silent, no status-bar icon.
            NotificationChannelCompat.Builder(
                LIVE_SUMMARY_CHANNEL,
                NotificationManagerCompat.IMPORTANCE_MIN
            )
                .setName(context.getString(R.string.live_summary_channel))
                .build(),
            NotificationChannelCompat.Builder(
                ALARM_CHANNEL,
                NotificationManagerCompat.IMPORTANCE_MAX
            )
                .setName(context.getString(R.string.alarm))
                .build(),
            NotificationChannelCompat.Builder(
                MISSED_ALARM_CHANNEL,
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            )
                .setName(context.getString(R.string.missed_alarms))
                .build(),
            NotificationChannelCompat.Builder(
                SYNC_CHANNEL,
                NotificationManagerCompat.IMPORTANCE_MIN
            )
                .setName(context.getString(R.string.sync_channel))
                .build(),
            NotificationChannelCompat.Builder(
                REMOTE_COMMANDS_CHANNEL,
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            )
                .setName(context.getString(R.string.remote_commands_channel))
                .setSound(null, null)
                .setVibrationEnabled(false)
                .build()
        )

        nManager.createNotificationChannelsCompat(channels)
    }
}
