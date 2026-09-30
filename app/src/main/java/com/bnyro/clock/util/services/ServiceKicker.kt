package com.bnyro.clock.util.services

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.bnyro.clock.telemetry.Telemetry

/**
 * Fork divergence (sync): starts [TimerService] / [StopwatchService] after a remote change
 * arrived while the app was in the background.
 *
 * Android 12+ refuses foreground-service starts from the background, and a UnifiedPush message is
 * not one of the exemptions (the FCM exemption belongs to the distributor app). An exact alarm is:
 * its broadcast may start a foreground service. So on refusal we fire an exact alarm ~1 s out
 * whose receiver ([KickReceiver]) starts the service.
 */
object ServiceKicker {
    const val TARGET_EXTRA = "kick_target"
    const val TARGET_TIMER = "timer"
    const val TARGET_STOPWATCH = "stopwatch"
    private const val TAG = "ServiceKicker"

    fun kickTimer(context: Context) = kick(context, TARGET_TIMER)

    fun kickStopwatch(context: Context) = kick(context, TARGET_STOPWATCH)

    private fun kick(context: Context, target: String) {
        try {
            startTarget(context, target)
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException (API 31+) or IllegalStateException
            Log.w(TAG, "direct start of $target refused, falling back to an exact alarm", e)
            Telemetry.event("kick_fallback", mapOf("target" to target, "error" to e.javaClass.simpleName))
            scheduleKick(context, target)
        }
    }

    fun startTarget(context: Context, target: String) {
        val intent = when (target) {
            TARGET_TIMER -> Intent(context, TimerService::class.java)
                .setAction(TimerService.ACTION_SYNC)

            else -> Intent(context, StopwatchService::class.java)
                .setAction(StopwatchService.ACTION_SYNC)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    @SuppressLint("ScheduleExactAlarm")
    private fun scheduleKick(context: Context, target: String) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            if (target == TARGET_TIMER) KICK_TIMER_REQUEST_CODE else KICK_STOPWATCH_REQUEST_CODE,
            Intent(context, KickReceiver::class.java).putExtra(TARGET_EXTRA, target),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 1000L,
                pendingIntent
            )
        }.onFailure { Log.e(TAG, "could not schedule kick for $target", it) }
    }

    private const val KICK_TIMER_REQUEST_CODE = 71_001
    private const val KICK_STOPWATCH_REQUEST_CODE = 71_002
}

class KickReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val target = intent.getStringExtra(ServiceKicker.TARGET_EXTRA) ?: return
        runCatching { ServiceKicker.startTarget(context, target) }
            .onFailure { Log.e("KickReceiver", "kick of $target failed", it) }
    }
}
