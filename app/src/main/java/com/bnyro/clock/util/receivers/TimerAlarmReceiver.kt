package com.bnyro.clock.util.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.bnyro.clock.telemetry.Telemetry

class TimerAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(TimerService.ID_EXTRA_KEY, 0)
        val isRingCheck = intent.action == TimerService.ACTION_RING_CHECK
        // isAlive is still false when this broadcast restarted a dead process
        // (the service is created asynchronously), so it doubles as restart evidence
        Telemetry.event(
            if (isRingCheck) "timer_ring_check" else "timer_alarm",
            mapOf("id" to id, "alive" to TimerService.isAlive)
        )
        val serviceIntent = Intent(context, TimerService::class.java).apply {
            action = if (isRingCheck) TimerService.ACTION_RING_CHECK else TimerService.ACTION_TIMER_EXPIRED
            putExtra(TimerService.ID_EXTRA_KEY, id)
        }
        runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
            .onFailure { Log.e("TimerAlarmReceiver", "starting TimerService failed", it) }
    }
}
