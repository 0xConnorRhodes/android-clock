package com.bnyro.clock.util.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.os.UserManagerCompat
import com.bnyro.clock.App
import com.bnyro.clock.util.AlarmHelper
import com.bnyro.clock.util.services.ServiceKicker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val isValidAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED || action == Intent.ACTION_BOOT_COMPLETED
        } else {
            action == Intent.ACTION_BOOT_COMPLETED
        } || action == Intent.ACTION_MY_PACKAGE_REPLACED

        if (!isValidAction) return
        val source = if (action == Intent.ACTION_MY_PACKAGE_REPLACED) "update" else "boot"
        val safeContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (UserManagerCompat.isUserUnlocked(context)) {
                context
            } else {
                context.createDeviceProtectedStorageContext()
            }
        } else {
            context
        }

        runBlocking(Dispatchers.IO) {
            try {
                AlarmHelper.rescheduleAll(safeContext, source)
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // resume timers persisted in Room: the service reschedules running ones
            // and re-rings a RINGING row within its restore grace window
            runCatching {
                ServiceKicker.startTarget(safeContext, ServiceKicker.TARGET_TIMER)
            }
        }
    }
}