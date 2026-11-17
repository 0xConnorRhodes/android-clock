package com.bnyro.clock.remote

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.util.NotificationHelper
import kotlinx.coroutines.launch

/**
 * The remote front door (clock app v29): the launcher fires this activity
 * with the gadget `intent` command - component
 * `com.bnyro.clock/.remote.RemoteCommandActivity`, action [ACTION_COMMAND],
 * extra [EXTRA_CMD] (string, JSON command object; see RemoteCommands and
 * docs/launcher-intents.md). The command is a local write, exactly
 * like a UI tap; the app's own sync carries it to the server. This
 * replaces the old trigger route (clock API writes + the UnifiedPush wake;
 * the clock app no longer registers with any push distributor).
 *
 * Translucent trampoline: executes, shows the raw failure reason as a
 * notification when the command fails (Connor's rule: no sanitized
 * errors), finishes immediately. Runs fine behind the lock screen.
 */
class RemoteCommandActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cmdJson = intent?.getStringExtra(EXTRA_CMD) ?: ""
        lifecycleScope.launch {
            try {
                RemoteCommands.execute(this@RemoteCommandActivity, cmdJson)
                Log.i(TAG, "remote command ok (${summary(cmdJson)})")
            } catch (e: RemoteCommandException) {
                val reason = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "remote command failed: $reason")
                Telemetry.event("remote_command_fail", mapOf("error" to reason))
                notifyFailure(this@RemoteCommandActivity, reason)
            }
            finish()
        }
    }

    private fun summary(cmdJson: String): String =
        runCatching { org.json.JSONObject(cmdJson).optString("action", "?") }.getOrDefault("?")

    private fun notifyFailure(ctx: Context, reason: String) {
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

    companion object {
        private const val TAG = "RemoteCommand"
        private const val NOTIFICATION_ID = 4812

        /** The action the launcher's `intent` command fires. */
        const val ACTION_COMMAND = "com.bnyro.clock.remote.COMMAND"
        const val EXTRA_CMD = "cmd"

        fun intent(ctx: Context, cmd: org.json.JSONObject): Intent =
            Intent(ctx, RemoteCommandActivity::class.java).apply {
                setAction(ACTION_COMMAND)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
                putExtra(EXTRA_CMD, cmd.toString())
            }
    }
}
