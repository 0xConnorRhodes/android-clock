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
import android.text.format.DateUtils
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
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.ui.MainActivity
import com.bnyro.clock.util.LiveActivities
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
            8,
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

        // project the table: current rows first (restores after process death), then follow sync
        runCatching { runBlocking(Dispatchers.IO) { stopwatchRepository.getAll() } }
            .getOrNull()?.let { project(it) }
        scope.launch {
            stopwatchRepository.stream().collect { project(it) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isAlive = false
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
                .setShowWhen(false)
                .build()
        return singleNotification(row)
    }

    /**
     * the platform clock layout: app name "Clock", title "Stopwatch" (or the
     * stopwatch's name), large ticking chronometer via Live Update promotion.
     * When several run, the top-of-list row is the one promoted; others are
     * named in the subtitle.
     */
    @SuppressLint("DefaultLocale")
    private fun singleNotification(row: StopwatchEntity): Notification {
        val state = row.watchState()
        val elapsed = row.elapsed(System.currentTimeMillis())
        val title = row.label?.takeIf { it.isNotBlank() } ?: getString(R.string.stopwatch)
        val running = state == WatchState.RUNNING
        return NotificationCompat.Builder(this, NotificationHelper.STOPWATCH_CHANNEL)
            .setContentTitle(title)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(contentIntent)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setGroup("clock-stopwatch")
            .apply {
                if (rows.size > 1) {
                    setContentText(getString(R.string.n_stopwatches_running, rows.size))
                } else if (state == WatchState.PAUSED) {
                    setContentText(
                        getString(R.string.paused) + " · " +
                            DateUtils.formatElapsedTime(elapsed / 1000)
                    )
                } else if (state == WatchState.IDLE) {
                    setContentText(getText(R.string.stopwatch))
                }
                if (state != WatchState.IDLE) {
                    addAction(stopAction(row.id))
                    addAction(pauseResumeAction(state, row.id))
                    if (running) addAction(lapAction(row.id))
                }
            }
            .applyLiveChronometer(
                running = running,
                countDown = false,
                whenMs = System.currentTimeMillis() - elapsed
            )
            .build()
    }

    private fun StopwatchEntity.watchState(): WatchState = when (state) {
        StopwatchStates.RUNNING -> WatchState.RUNNING
        StopwatchStates.PAUSED -> WatchState.PAUSED
        else -> WatchState.IDLE
    }

    private fun getAction(title: String, requestCode: Int, action: String, id: String) =
        NotificationCompat.Action.Builder(
            null,
            title,
            PendingIntent.getBroadcast(
                this,
                requestCode,
                Intent(STOPWATCH_INTENT_ACTION).setPackage(packageName)
                    .putExtra(ACTION_EXTRA_KEY, action)
                    .putExtra(ID_EXTRA_KEY, id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        ).build()

    private fun stopAction(id: String) =
        getAction(getString(R.string.stop), STOP_ACTION_REQUEST_CODE, ACTION_STOP, id)

    private fun pauseResumeAction(state: WatchState, id: String): NotificationCompat.Action {
        val text =
            if (state == WatchState.RUNNING) getString(R.string.pause) else getString(R.string.resume)
        return getAction(text, PAUSE_RESUME_ACTION_REQUEST_CODE, ACTION_PAUSE_RESUME, id)
    }

    private fun lapAction(id: String) =
        getAction(getString(R.string.lap), LAP_ACTION_REQUEST_CODE, ACTION_LAP, id)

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
