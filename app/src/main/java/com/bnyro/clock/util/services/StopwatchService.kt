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
import com.bnyro.clock.util.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Timer
import java.util.TimerTask

/**
 * Fork divergence (sync): the stopwatch is persisted in Room (`stopwatch` row) as
 * state + wall-clock start + accumulated time + laps, and this service is a projection of it:
 * local actions write the row, rows written by sync (or restored after process death) are applied
 * like the matching local action. Elapsed time is wall-clock based (was elapsedRealtime) so a run
 * started on another device continues seamlessly.
 */
class StopwatchService : Service() {
    private val notificationId = 1
    var currentPosition = 0L
        private set
    var state = WatchState.IDLE
        private set

    /** Total elapsed ms at each lap. */
    var laps: List<Long> = emptyList()
        private set

    private val timer = Timer()
    private var startedAt = 0L
    private var accumulatedMs = 0L
    private var updatedAt = 0L
    private var isForeground = false

    private lateinit var contentIntent: PendingIntent
    private lateinit var notificationManager: NotificationManagerCompat
    private var notificationPermission = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stopwatchRepository by lazy { (application as App).container.stopwatchRepository }

    var onPositionChange: (Long) -> Unit = {}
    var onStateChange: (WatchState) -> Unit = {}
    var onLapsChange: (List<Long>) -> Unit = {}

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val extra = intent.getStringExtra(ACTION_EXTRA_KEY)
            Log.d("Stopwatch Actions", extra.toString())
            when (extra) {
                ACTION_START -> start()
                ACTION_STOP -> stop()
                ACTION_PAUSE_RESUME -> {
                    if (state == WatchState.PAUSED) resume() else pause()
                }
                ACTION_LAP -> lap()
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

        // restore a stopwatch that was running before the process died, then follow sync
        runCatching { runBlocking(Dispatchers.IO) { stopwatchRepository.get() } }
            .getOrNull()?.let { apply(it) }
        scope.launch {
            stopwatchRepository.stream().collect { row -> row?.let { apply(it) } }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isAlive = false
        scope.cancel()
        notificationManager.cancel(notificationId)
        unregisterReceiver(receiver)
        counterTask?.cancel()
        counterTask = null
        timer.cancel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(notificationId, getNotification())
        isForeground = true
        if (intent?.action == ACTION_SYNC && state == WatchState.IDLE) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isForeground = false
            stopSelf()
        }
        return START_STICKY
    }

    private var counterTask: TimerTask? = null

    private fun position(now: Long = System.currentTimeMillis()) =
        accumulatedMs + if (state == WatchState.RUNNING) now - startedAt else 0L

    private fun start() {
        startedAt = System.currentTimeMillis()
        accumulatedMs = 0
        currentPosition = 0
        laps = emptyList()
        onLapsChange(laps)
        updateState(WatchState.RUNNING)
        startCounterTask()
        persist()
    }

    private fun stop() {
        applyStop()
        persist()
    }

    private fun applyStop() {
        updateState(WatchState.IDLE)
        counterTask?.cancel()
        counterTask = null
        accumulatedMs = 0
        currentPosition = 0
        laps = emptyList()
        onLapsChange(laps)
        onPositionChange(currentPosition)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
        notificationManager.cancel(notificationId)
        stopSelf()
    }

    private fun pause() {
        if (state == WatchState.RUNNING) {
            accumulatedMs = position()
            currentPosition = accumulatedMs
            updateState(WatchState.PAUSED)
            counterTask?.cancel()
            counterTask = null
            persist()
        }
    }

    private fun resume() {
        if (state == WatchState.PAUSED) {
            startedAt = System.currentTimeMillis()
            updateState(WatchState.RUNNING)
            startCounterTask()
            persist()
        }
    }

    private fun lap() {
        if (state == WatchState.IDLE) return
        laps = laps + position()
        onLapsChange(laps)
        persist()
    }

    private fun startCounterTask() {
        counterTask?.cancel()
        counterTask = object : TimerTask() {
            override fun run() {
                if (state == WatchState.RUNNING) {
                    currentPosition = position()
                    onPositionChange(currentPosition)
                }
            }
        }
        timer.schedule(counterTask, 0, UPDATE_DELAY.toLong())
    }

    /* ======================= persistence / sync ======================= */

    private fun persist() {
        val stamp = SyncClock.now()
        updatedAt = stamp
        val row = StopwatchEntity(
            state = when (state) {
                WatchState.RUNNING -> StopwatchStates.RUNNING
                WatchState.PAUSED -> StopwatchStates.PAUSED
                WatchState.IDLE -> StopwatchStates.IDLE
            },
            startedAt = if (state == WatchState.RUNNING) startedAt else null,
            accumulatedMs = accumulatedMs,
            laps = StopwatchEntity.lapsToString(laps),
            updatedAt = stamp
        )
        scope.launch {
            runCatching { stopwatchRepository.saveLocal(row) }
                .onFailure { Log.e("StopwatchService", "persisting stopwatch failed", it) }
        }
    }

    /** Apply a row this service didn't write itself (remote change or restore). */
    private fun apply(row: StopwatchEntity) {
        if (row.updatedAt <= updatedAt) return
        updatedAt = row.updatedAt
        accumulatedMs = row.accumulatedMs
        startedAt = row.startedAt ?: System.currentTimeMillis()
        laps = StopwatchEntity.lapsFromString(row.laps)
        onLapsChange(laps)
        val newState = when (row.state) {
            StopwatchStates.RUNNING -> WatchState.RUNNING
            StopwatchStates.PAUSED -> WatchState.PAUSED
            else -> WatchState.IDLE
        }
        if (newState == WatchState.IDLE || row.deleted) {
            if (state != WatchState.IDLE) applyStop()
            return
        }
        state = newState
        currentPosition = position()
        onPositionChange(currentPosition)
        if (newState == WatchState.RUNNING) startCounterTask() else {
            counterTask?.cancel()
            counterTask = null
        }
        updateState(newState)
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

    @SuppressLint("MissingPermission")
    private fun updateNotification() {
        if (notificationPermission) {
            notificationManager.notify(notificationId, getNotification())
        }
    }

    @SuppressLint("DefaultLocale")
    private fun getNotification(): Notification {
        return NotificationCompat.Builder(
            this,
            NotificationHelper.STOPWATCH_CHANNEL
        )
            .setContentTitle(
                getText(
                    when (state) {
                        WatchState.RUNNING -> R.string.running_stopwatch
                        WatchState.PAUSED -> R.string.paused_stopwatch
                        WatchState.IDLE -> R.string.stopwatch
                    }
                )
            )
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(contentIntent)
            .apply {
                if (state != WatchState.IDLE) {
                    addAction(stopAction())
                    addAction(pauseResumeAction())
                }
            }
            .apply {
                when (state) {
                    WatchState.RUNNING -> {
                        setUsesChronometer(true)
                        setWhen(System.currentTimeMillis() - currentPosition)
                    }
                    WatchState.PAUSED -> {
                        setContentText(DateUtils.formatElapsedTime(currentPosition / 1000))
                        setShowWhen(false)
                    }
                    WatchState.IDLE -> setShowWhen(false)
                }
            }
            .build()
    }

    private fun updateState(newState: WatchState) {
        state = newState
        if (isForeground) updateNotification()
        onStateChange(newState)
    }

    private fun getAction(title: String, requestCode: Int, action: String) =
        NotificationCompat.Action.Builder(
            null,
            title,
            getPendingIntent(
                Intent(STOPWATCH_INTENT_ACTION).setPackage(packageName).putExtra(
                    ACTION_EXTRA_KEY,
                    action
                ), requestCode
            )
        ).build()

    private fun stopAction() =
        getAction(getString(R.string.stop), STOP_ACTION_REQUEST_CODE, ACTION_STOP)

    private fun pauseResumeAction(): NotificationCompat.Action {
        val text =
            if (state == WatchState.RUNNING) getString(R.string.pause) else getString(R.string.resume)
        return getAction(
            text,
            PAUSE_RESUME_ACTION_REQUEST_CODE,
            ACTION_PAUSE_RESUME
        )
    }

    private fun getPendingIntent(intent: Intent, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private val binder = LocalBinder()
    override fun onBind(intent: Intent) = binder

    inner class LocalBinder : Binder() {
        fun getService() = this@StopwatchService
    }

    companion object {
        private const val UPDATE_DELAY = 10

        const val STOPWATCH_INTENT_ACTION = "com.bnyro.clock.STOPWATCH_ACTION"
        const val ACTION_EXTRA_KEY = "action"
        const val ACTION_PAUSE_RESUME = "pause_resume"
        const val ACTION_STOP = "stop"
        const val ACTION_START = "start"
        const val ACTION_LAP = "lap"

        /** Started by sync / the kicker to attach to a stopwatch started elsewhere. */
        const val ACTION_SYNC = "com.bnyro.clock.STOPWATCH_SYNC"

        const val STOP_ACTION_REQUEST_CODE = 6
        const val PAUSE_RESUME_ACTION_REQUEST_CODE = 7

        /** Whether an instance exists (it follows the stopwatch row itself while alive). */
        @Volatile
        var isAlive = false
            private set
    }
}
