package com.bnyro.clock.util.services

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.bnyro.clock.App
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.WatchState
import com.bnyro.clock.navigation.NotificationRouting
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.ui.MainActivity
import com.bnyro.clock.util.LiveActivities
import com.bnyro.clock.util.LiveGroupSummary
import com.bnyro.clock.util.LiveActivities.applyLiveChronometer
import com.bnyro.clock.util.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Fork divergence (sync): stopwatches are persisted in Room (the `stopwatch` table, one row per
 * stopwatch - the fixed id "stopwatch" row is the legacy unnamed default) and this service is a
 * projection of that table, like [TimerService] is for timers. It owns no stopwatch state and
 * does not tick: running rows carry a wall-clock [StopwatchEntity.startedAt], so the UI and the
 * notification compute elapsed time on demand (the notification's chronometer updates itself).
 * Local actions come from the UI / the receiver as repository writes; rows written by sync (or
 * restored after process death) arrive through the table stream and just re-project.
 */
class StopwatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stopwatchRepository by lazy { (application as App).container.stopwatchRepository }

    private var rows: List<StopwatchEntity> = emptyList()
    private var isForeground = false

    private lateinit var notificationManager: NotificationManagerCompat
    private var notificationPermission = true
    private lateinit var contentIntent: PendingIntent

    /**
     * Plain open-the-app intent for the degenerate no-row notification; the featured row's
     * notification rebuilds its routed intent on every projection via [rowTapIntent].
     */

    /** Actions target the extra id, falling back to the featured (top-of-list) stopwatch. */
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getStringExtra(ID_EXTRA_KEY)
                ?: LiveActivities.featuredStopwatch(rows)?.id
                ?: return
            when (intent.getStringExtra(ACTION_EXTRA_KEY)) {
                ACTION_PAUSE_RESUME -> scope.launch { pauseResume(id) }
                ACTION_STOP -> scope.launch { stop(id) }
                ACTION_LAP -> scope.launch { lap(id) }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isAlive = true
        notificationManager = NotificationManagerCompat.from(this)

        contentIntent = PendingIntent.getActivity(
            this,
            7,
            // requestCode 7: kept DISTINCT from rowTapIntent's 8 - same action would collide
            // under FLAG_UPDATE_CURRENT and leak routed extras into the degenerate fallback
            Intent(this, MainActivity::class.java).setAction(MainActivity.SHOW_STOPWATCH_ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission = ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(STOPWATCH_INTENT_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // project the table: current rows first (restores after process death), then follow sync.
        // An EMPTY projection must not run here: project() stops the service before
        // onStartCommand's startForeground() runs, which is a guaranteed
        // ForegroundServiceDidNotStartInTimeException crash (it killed the
        // process - and any ringing timer - on release builds started with an
        // empty table, 2026-11-16). onStartCommand's ACTION_SYNC branch
        // handles the empty case cleanly after startForeground.
        runCatching { runBlocking(Dispatchers.IO) { stopwatchRepository.getAll() } }
            .getOrNull()?.let { rows -> if (rows.isNotEmpty()) project(rows) }
        scope.launch {
            stopwatchRepository.stream().collect { project(it) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isAlive = false
        LiveGroupSummary.setStopwatchEntry(this, null, null)
        scope.cancel()
        notificationManager.cancel(NOTIFICATION_ID)
        unregisterReceiver(receiver)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, getNotification())
        isForeground = true
        if (intent?.action == ACTION_SYNC && rows.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isForeground = false
            stopSelf()
        }
        return START_STICKY
    }

    /* ======================= projection ======================= */

    private fun project(newRows: List<StopwatchEntity>) {
        rows = newRows
        updateLiveSummary()
        if (rows.isEmpty()) {
            if (isForeground) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                isForeground = false
                notificationManager.cancel(NOTIFICATION_ID)
            }
            stopSelf()
            return
        }
        updateNotification()
        ensureForeground()
    }

    /**
     * Push the current live-stopwatch target into the shared group summary (see
     * [LiveGroupSummary]). Same selection the notification shows: the featured running
     * row, falling back to the first row in list order.
     */
    private fun updateLiveSummary() {
        val featured = LiveActivities.featuredStopwatch(rows)
        val target = featured ?: rows.minWithOrNull(compareBy(StopwatchEntity::sortOrder, StopwatchEntity::id))
        val title = target?.label?.takeIf { it.isNotBlank() } ?: getString(R.string.stopwatch)
        LiveGroupSummary.setStopwatchEntry(
            this,
            target?.let { NotificationRouting.Target.Stopwatch(it.id) },
            title
        )
    }

    private fun ensureForeground() {
        if (isForeground) return
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, StopwatchService::class.java).setAction(ACTION_SYNC)
            )
        }.onFailure { ServiceKicker.kickStopwatch(this) }
    }

    /* ======================= local actions ======================= */

    private suspend fun rowNow(id: String): StopwatchEntity? {
        val row = stopwatchRepository.findByUuid(id) ?: return null
        return when (row.state) {
            StopwatchStates.RUNNING -> row.copy(
                state = StopwatchStates.PAUSED,
                startedAt = null,
                accumulatedMs = row.elapsed(System.currentTimeMillis())
            )
            StopwatchStates.PAUSED -> row.copy(
                state = StopwatchStates.RUNNING,
                startedAt = System.currentTimeMillis()
            )
            else -> null
        }
    }

    private suspend fun pauseResume(id: String) {
        rowNow(id)?.let { save(it) }
    }

    private suspend fun stop(id: String) {
        val row = stopwatchRepository.findByUuid(id) ?: return
        save(row.copy(state = StopwatchStates.IDLE, startedAt = null, deleted = true))
    }

    private suspend fun lap(id: String) {
        val row = stopwatchRepository.findByUuid(id) ?: return
        if (row.state == StopwatchStates.IDLE) return
        save(
            row.copy(
                laps = StopwatchEntity.lapsToString(
                    StopwatchEntity.lapsFromString(row.laps) + row.elapsed(System.currentTimeMillis())
                )
            )
        )
    }

    private suspend fun save(row: StopwatchEntity) {
        val stamp = SyncClock.now()
        runCatching { stopwatchRepository.saveLocal(row.copy(updatedAt = stamp)) }
            .onFailure { Log.e("StopwatchService", "persisting stopwatch failed", it) }
    }

    /* ======================= notification ======================= */

    @SuppressLint("MissingPermission")
    private fun updateNotification() {
        if (notificationPermission && isForeground) {
            notificationManager.notify(NOTIFICATION_ID, getNotification())
        }
    }

    @SuppressLint("DefaultLocale")
    private fun getNotification(): Notification {
        val featured = LiveActivities.featuredStopwatch(rows)
        val row = featured
            ?: rows.minWithOrNull(compareBy(StopwatchEntity::sortOrder, StopwatchEntity::id))
            ?: return NotificationCompat.Builder(this, NotificationHelper.STOPWATCH_CHANNEL)
                .setContentTitle(getText(R.string.stopwatch))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(contentIntent)
                .setGroup(LiveGroupSummary.GROUP_KEY)
                .setShowWhen(false)
                .build()
        return singleNotification(row)
    }

    /**
     * Tap destination for the row this notification currently shows: the stopwatch tab with
     * that row's card scrolled to and highlighted. Same requestCode (8) for every projection,
     * so a featured-row change updates the PendingIntent's extras in place.
     */
    private fun rowTapIntent(row: StopwatchEntity): PendingIntent =
        PendingIntent.getActivity(
            this,
            8,
            NotificationRouting.stopwatchTapIntent(this, row.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * Platform Live Update: title is "Stopwatch" (or the row's name), the
     * elapsed time is the system chronometer (status-bar chip + promoted
     * shade card). Pause + Lap while running. No custom view - that blocks
     * promotion and paints dark text on the dark shade.
     */
    @SuppressLint("DefaultLocale")
    private fun singleNotification(row: StopwatchEntity): Notification {
        val state = row.watchState()
        val elapsed = row.elapsed(System.currentTimeMillis())
        val title = row.label?.takeIf { it.isNotBlank() } ?: getString(R.string.stopwatch)
        val running = state == WatchState.RUNNING
        val actions = when (state) {
            WatchState.RUNNING -> listOf(
                getString(R.string.pause) to actionIntent(
                    PAUSE_RESUME_ACTION_REQUEST_CODE, ACTION_PAUSE_RESUME, row.id
                ),
                getString(R.string.lap) to actionIntent(
                    LAP_ACTION_REQUEST_CODE, ACTION_LAP, row.id
                )
            )
            WatchState.PAUSED -> listOf(
                getString(R.string.resume) to actionIntent(
                    PAUSE_RESUME_ACTION_REQUEST_CODE, ACTION_PAUSE_RESUME, row.id
                ),
                getString(R.string.stop) to actionIntent(
                    STOP_ACTION_REQUEST_CODE, ACTION_STOP, row.id
                )
            )
            else -> emptyList()
        }
        val builder = NotificationCompat.Builder(this, NotificationHelper.STOPWATCH_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(rowTapIntent(row))
            .setGroup(LiveGroupSummary.GROUP_KEY)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .applyLiveChronometer(
                title = title,
                running = running,
                countDown = false,
                whenMs = System.currentTimeMillis() - elapsed
            )
        actions.forEach { (label, intent) ->
            builder.addAction(NotificationCompat.Action.Builder(null, label, intent).build())
        }
        return builder.build()
    }

    private fun StopwatchEntity.watchState(): WatchState = when (state) {
        StopwatchStates.RUNNING -> WatchState.RUNNING
        StopwatchStates.PAUSED -> WatchState.PAUSED
        else -> WatchState.IDLE
    }

    private fun actionIntent(requestCode: Int, action: String, id: String) =
        PendingIntent.getBroadcast(
            this,
            requestCode,
            Intent(STOPWATCH_INTENT_ACTION).setPackage(packageName)
                .putExtra(ACTION_EXTRA_KEY, action)
                .putExtra(ID_EXTRA_KEY, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private val binder = LocalBinder()
    override fun onBind(intent: Intent) = binder

    inner class LocalBinder : Binder() {
        fun getService() = this@StopwatchService
    }

    companion object {
        const val STOPWATCH_INTENT_ACTION = "com.bnyro.clock.STOPWATCH_ACTION"
        const val ACTION_EXTRA_KEY = "action"
        const val ID_EXTRA_KEY = "id"
        const val ACTION_PAUSE_RESUME = "pause_resume"
        const val ACTION_STOP = "stop"
        const val ACTION_LAP = "lap"

        /** Started by sync / the kicker to project stopwatches started elsewhere. */
        const val ACTION_SYNC = "com.bnyro.clock.STOPWATCH_SYNC"

        const val STOP_ACTION_REQUEST_CODE = 6
        const val PAUSE_RESUME_ACTION_REQUEST_CODE = 7
        const val LAP_ACTION_REQUEST_CODE = 9

        private const val NOTIFICATION_ID = 1

        /** Whether an instance exists (it follows the stopwatch table itself while alive). */
        @Volatile
        var isAlive = false
            private set
    }
}
