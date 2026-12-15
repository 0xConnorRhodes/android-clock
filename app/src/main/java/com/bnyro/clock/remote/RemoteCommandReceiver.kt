package com.bnyro.clock.remote

import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.util.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The remote front door since v33 (was a translucent activity through
 * v32): the launcher app BROADCASTS to this exported receiver with the
 * gadget `intent` command - component
 * `com.bnyro.clock/.remote.RemoteCommandReceiver`, action [ACTION_COMMAND],
 * extra [EXTRA_CMD] (string, JSON command object; see RemoteCommands and
 * the launcher intent contract).
 *
 * Why a receiver and not the old activity: starting an activity always
 * brings the app to the foreground - Connor saw Clock surface on every
 * command (2026-11-16). A broadcast is delivered entirely in the
 * background, needs no draw-over-apps grant on the launcher side, and
 * never shows UI. The sender's payload shape is otherwise unchanged (same
 * action, same `cmd` extra).
 *
 * goAsync() keeps the receiver alive ~10 s while the command runs on a
 * background thread (local write + sync poke are fast; the executor's
 * sync request is fire-and-enqueue). Failures surface exactly as the
 * activity did: a notification with the raw reason (no sanitizing).
 */
class RemoteCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cmdJson = intent.getStringExtra(EXTRA_CMD) ?: ""
        val result = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                execute(appContext, cmdJson)
                Log.i(TAG, "remote command ok (${RemoteCommands.summary(cmdJson)})")
            } catch (e: Exception) {
                // anything here (refusal or unexpected) surfaces raw - a
                // swallowed failure would look like a silently dead command
                val reason = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "remote command failed: $reason")
                Telemetry.event("remote_command_fail", mapOf("error" to reason))
                notifyFailure(appContext, reason)
            } finally {
                result.finish()
            }
        }
    }

    companion object {
        private const val TAG = "RemoteCommand"
        private const val NOTIFICATION_ID = 4812

        /** Test seam: Robolectric's application is not [com.bnyro.clock.App],
         *  so receiver tests inject the executor with their own container. */
        internal var execute: suspend (Context, String) -> Unit =
            { ctx, cmd -> RemoteCommands.execute(ctx, cmd) }

        /** The action the launcher's `intent` command fires. */
        const val ACTION_COMMAND = "com.bnyro.clock.remote.COMMAND"
        const val EXTRA_CMD = "cmd"

        fun notifyFailure(ctx: Context, reason: String) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            val notification: Notification = NotificationCompat.Builder(ctx, NotificationHelper.REMOTE_COMMANDS_CHANNEL)
                .setSmallIcon(com.bnyro.clock.R.drawable.ic_notification)
                .setContentTitle(ctx.getString(com.bnyro.clock.R.string.remote_command_failed))
                .setContentText(reason)
                .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
                .setAutoCancel(true)
                .build()
            runCatching { nm.notify(NOTIFICATION_ID, notification) }
        }
    }
}
