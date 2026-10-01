package com.bnyro.clock.util.services

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Vibrator
import android.text.format.DateUtils
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.compose.runtime.mutableStateOf
import androidx.core.net.toUri
import com.bnyro.clock.App
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.TimerDescriptor
import com.bnyro.clock.domain.model.TimerEntity
import com.bnyro.clock.domain.model.TimerObject
import com.bnyro.clock.domain.model.TimerStates
import com.bnyro.clock.domain.model.WatchState
import com.bnyro.clock.sync.MissedNotifier
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.ui.MainActivity
import com.bnyro.clock.util.AudioDeviceHelper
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
 * Fork divergence (sync): timers are persisted in Room (`timers` table) and this service is a
 * projection of that table. Every local action writes the row ([persist]); every row change that
 * didn't come from this service (a remote doc applied by sync, or state restored after process
 * death) is [reconcile]d into the in-memory [TimerObject]s exactly like the matching local tap.
 * [TimerObject.updatedAt] carries the LWW stamp of the state an object reflects, so the DB echo
 * of our own writes is ignored.
 */
class TimerService : Service() {
    private val timer = Timer()
    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaPlayer: MediaPlayer? = null
    private var isPlaying = false
    private var isForeground = false
    private val vibrator: Vibrator by lazy {
        getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }

    private lateinit var contentIntent: PendingIntent

    private val timerRepository by lazy { (application as App).container.timerRepository }

    /** Rows already reported as missed (until their tombstone lands). */
    private val missedUuids = mutableSetOf<String>()

    var onChangeTimers: (objects: Array<TimerObject>) -> Unit = {}
    var timerObjects = mutableListOf<TimerObject>()

    private var wakeLock: PowerManager.WakeLock? = null

    private fun scheduleAlarm(timerObject: TimerObject) {
        scheduleExpiry(this, timerObject.id, timerObject.endsAt)
    }

    private fun cancelAlarm(timerObject: TimerObject) {
        cancelExpiry(this, timerObject.id)
    }

    private val receiver = object : BroadcastReceiver() {
        @RequiresApi(Build.VERSION_CODES.N)
        override fun onReceive(context: Context, intent: Intent) {
            Log.e("receive", intent.toString())
            val id = intent.getIntExtra(ID_EXTRA_KEY, 0)
            val obj = timerObjects.find { it.id == id } ?: return
            when (intent.getStringExtra(ACTION_EXTRA_KEY)) {
                ACTION_STOP -> {
                    stop(obj, cancelled = true)
                }

                ACTION_PAUSE_RESUME -> {
                    if (obj.state.value == WatchState.PAUSED) resume(obj) else pause(obj)
                }

                ACTION_ADD_5_MIN -> {
                    addTime(obj, 300000)
                }

                TIMER_RESTART -> {
                    restart(obj)
                }
            }
        }
    }

    private fun play(timerObject: TimerObject) {
        stopAudio()
        val alert: Uri = timerObject.ringtone ?: RingtoneManager.getDefaultUri(
            RingtoneManager.TYPE_ALARM
        )

        mediaPlayer = MediaPlayer()

        try {
            mediaPlayer!!.setDataSource(this, alert)
            startAlarm(mediaPlayer!!)
        } catch (e: Exception) {
            Log.e("failed to play ringtone", e.message, e)
        }
        if (timerObject.vibrate) {
            val pattern = longArrayOf(0, 500, 500)
            vibrator.vibrate(pattern, 0)
        } else {
            vibrator.cancel()
        }
        isPlaying = true
    }

    private fun startAlarm(player: MediaPlayer) {
        player.isLooping = true
        player.setAudioAttributes(NotificationHelper.audioAttributes)
        // force the timer sound to the phone speaker, never Bluetooth
        AudioDeviceHelper.routeToSpeaker(this, player)
        player.prepare()
        player.start()
    }

    /**
     * Stops the audio and vibration
     */
    private fun stopAudio() {
        if (!isPlaying) return
        isPlaying = false

        if (mediaPlayer != null) {
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
        }

        vibrator.cancel()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire()
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
    }

    private fun releaseWakeLockIfIdle() {
        if (timerObjects.none { it.state.value == WatchState.RUNNING || it.ringing }) {
            releaseWakeLock()
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        super.onCreate()
        isAlive = true

        contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // PARTIAL_WAKE_LOCK should make it so that uhhhhh the screen still turns off???
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TimerService::Lock").apply {
            setReferenceCounted(false)
        }

        timer.schedule(
            object : TimerTask() {
                override fun run() {
                    handler.post(this@TimerService::updateState)
                }
            }, 0, UPDATE_DELAY.toLong()
        )
        ContextCompat.registerReceiver(
            this, receiver, IntentFilter(UPDATE_STATE_ACTION), ContextCompat.RECEIVER_EXPORTED
        )

        // restore persisted timers synchronously (an ACTION_TIMER_EXPIRED start needs them
        // right away), then follow the table for remote changes
        val rows = runCatching { runBlocking(Dispatchers.IO) { timerRepository.getAll() } }
            .getOrDefault(emptyList())
        reconcile(rows)
        scope.launch {
            timerRepository.getAllStream().collect { reconcile(it) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TIMER_EXPIRED) {
            val id = intent.getIntExtra(ID_EXTRA_KEY, 0)
            val obj = timerObjects.find { it.id == id }

            if (obj == null) {
                // started via startForegroundService: must go foreground before anything else
                promoteToForeground(null)
                Log.e("TimerService", "error D:D:D:DD:D:D:D:D:D:")
                NotificationManagerCompat.from(this).cancel(id)
                stopIfIdle()
                return START_STICKY
            }

            if (!obj.ringing) {
                // started via startForegroundService: must go foreground before anything else
                promoteToForeground(obj)
                expire(obj)
            } else {
                // already ringing (restored in onCreate): foreground is the ringing
                // notification posted by expire(), just drop the stale running one
                NotificationManagerCompat.from(this).cancel(obj.id)
            }

            return START_STICKY
        }
        if (intent?.action == ACTION_SYNC) {
            promoteToForeground(null)
            stopIfIdle()
            return START_STICKY
        }
        val timer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(INITIAL_TIMER_EXTRA_KEY, TimerDescriptor::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(INITIAL_TIMER_EXTRA_KEY) as TimerDescriptor?
        }
        if (timer == null) {
            // sticky restart after process death: timers were restored from Room in onCreate
            if (timerObjects.isEmpty()) {
                stopSelf()
                return START_NOT_STICKY
            }
            promoteToForeground(null)
            return START_STICKY
        }
        val scheduledObject = timer.asScheduledObject()
        scheduledObject.state.value = WatchState.RUNNING
        startForeground(scheduledObject.id, getNotification(scheduledObject))
        isForeground = true
        enqueueNew(scheduledObject)
        return START_STICKY
    }

    private fun promoteToForeground(preferred: TimerObject?) {
        val target = preferred?.takeIf { !it.ringing }
            ?: timerObjects.firstOrNull { !it.ringing }
            ?: timerObjects.firstOrNull()
        val (id, notification) = if (target != null) {
            target.id to getNotification(target)
        } else {
            PLACEHOLDER_NOTIFICATION_ID to NotificationCompat.Builder(this, NotificationHelper.TIMER_CHANNEL)
                .setContentTitle(getString(R.string.timer))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(contentIntent)
                .build()
        }
        startForeground(id, notification)
        isForeground = true
    }

    private fun stopIfIdle() {
        if (timerObjects.isNotEmpty()) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
        stopSelf()
    }

    /** A timer became active without the user starting it here (remote doc / restore). */
    private fun ensureForeground() {
        if (isForeground || timerObjects.none { !it.ringing }) return
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, TimerService::class.java).setAction(ACTION_SYNC)
            )
        }.onFailure {
            // background start refused; the alarm-hop kicker gets us there
            ServiceKicker.kickTimer(this)
        }
    }

    private fun getNotification(timerObject: TimerObject) = NotificationCompat.Builder(
        this, NotificationHelper.TIMER_CHANNEL
    ).setContentTitle(
        timerObject.label.value?.takeIf { it.isNotBlank() }?.let {
            getString(
                if (timerObject.state.value == WatchState.RUNNING) {
                    R.string.running_named_timer
                } else {
                    R.string.paused_named_timer
                },
                it
            )
        } ?: getString(
            if (timerObject.state.value == WatchState.RUNNING) {
                R.string.running_timer
            } else {
                R.string.paused_timer
            }
        )
    )
        .setContentIntent(contentIntent)
        .apply {
            if (timerObject.state.value == WatchState.RUNNING) {
                setUsesChronometer(true)
                setWhen(System.currentTimeMillis() + timerObject.currentPosition.value)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setChronometerCountDown(true)
                } else {
                    setContentText(
                        DateUtils.formatElapsedTime(
                            (timerObject.currentPosition.value / 1000).toLong()
                        )
                    )
                }
            } else {
                setContentText(
                    DateUtils.formatElapsedTime(
                        (timerObject.currentPosition.value / 1000).toLong()
                    )
                )
                setShowWhen(false)
            }
        }
        .addAction(stopAction(timerObject)).addAction(pauseResumeAction(timerObject))
        .addAction(restarttimer(timerObject)).addAction(add5MinAction(timerObject))
        .setSmallIcon(R.drawable.ic_notification).setOngoing(true).build()

    fun invokeChangeListener() {
        onChangeTimers.invoke(timerObjects.toTypedArray())
    }

    private fun updateState() {
        val now = System.currentTimeMillis()

        timerObjects.forEach {
            if (it.state.value == WatchState.RUNNING) {
                it.currentPosition.value = (it.endsAt - now).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                    updateNotification(it)
                }
            }
        }
    }

    fun enqueueNew(timerObject: TimerObject) {
        timerObject.state.value = WatchState.RUNNING
        timerObject.endsAt = System.currentTimeMillis() + timerObject.currentPosition.value
        timerObjects.add(timerObject)

        scheduleAlarm(timerObject)
        acquireWakeLock()

        persist(timerObject)
        invokeChangeListener()
        updateNotification(timerObject)
    }

    private fun pause(timerObject: TimerObject) {
        timerObject.currentPosition.value =
            (timerObject.endsAt - System.currentTimeMillis()).coerceAtLeast(0L).toInt()
        timerObject.state.value = WatchState.PAUSED
        cancelAlarm(timerObject)
        persist(timerObject)
        updateNotification(timerObject)

        releaseWakeLockIfIdle()
    }

    private fun resume(timerObject: TimerObject) {
        timerObject.state.value = WatchState.RUNNING
        timerObject.endsAt = System.currentTimeMillis() + timerObject.currentPosition.value
        scheduleAlarm(timerObject)
        acquireWakeLock()
        persist(timerObject)
        updateNotification(timerObject)
    }

    private fun addTime(timerObject: TimerObject, millis: Int) {
        timerObject.currentPosition.value += millis
        if (timerObject.state.value == WatchState.RUNNING) {
            timerObject.endsAt += millis
            cancelAlarm(timerObject)
            scheduleAlarm(timerObject)
        }
        persist(timerObject)
        updateNotification(timerObject)
    }

    private fun restart(timerObject: TimerObject) {
        clearRinging(timerObject)

        timerObject.currentPosition.value = timerObject.initialPosition
        timerObject.state.value = WatchState.RUNNING
        timerObject.endsAt = System.currentTimeMillis() + timerObject.initialPosition

        cancelAlarm(timerObject)
        scheduleAlarm(timerObject)
        acquireWakeLock()

        NotificationManagerCompat.from(this).cancel(timerObject.id)

        persist(timerObject)
        invokeChangeListener()
        updateNotification(timerObject)
    }

    /** The timer ran out: ring and show the finished notification. */
    @RequiresApi(Build.VERSION_CODES.N)
    private fun expire(obj: TimerObject) {
        play(obj)

        val notificationManager = NotificationManagerCompat.from(this)
        notificationManager.cancel(obj.id)

        showFinishedNotification(obj)
        obj.currentPosition.value = 0
        obj.state.value = WatchState.PAUSED
        obj.ringing = true

        // stay awake while ringing: with the CPU asleep the process can be frozen/killed
        acquireWakeLock()

        persist(obj)
        invokeChangeListener()
    }

    /** Silence a ringing timer that is being restarted or re-armed. */
    private fun clearRinging(obj: TimerObject) {
        if (!obj.ringing) return
        obj.ringing = false
        if (timerObjects.none { it.ringing }) stopAudio()
        NotificationManagerCompat.from(this).cancel(finishedNotificationId(obj))
        // the cancelled notification was the foreground one while ringing
        demoteRingingForeground()
    }

    /** Ringing ended: re-attach the foreground notification to a live timer (if any). */
    private fun demoteRingingForeground() {
        if (timerObjects.any { it.ringing }) return
        val active = timerObjects.firstOrNull() ?: return
        startForeground(active.id, getNotification(active))
        isForeground = true
    }

    private fun updateNotification(timerObject: TimerObject) {
        if (timerObject.ringing) return
        if (ActivityCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            NotificationManagerCompat.from(this)
                .notify(timerObject.id, getNotification(timerObject))
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun stop(timerObject: TimerObject, cancelled: Boolean, persistStop: Boolean = true) {
        cancelAlarm(timerObject)
        timerObjects.remove(timerObject)
        if (timerObjects.none { it.ringing }) stopAudio()

        releaseWakeLockIfIdle()

        if (persistStop) persist(timerObject, deleted = true)
        invokeChangeListener()
        val notificationManager = NotificationManagerCompat.from(this)
        notificationManager.cancel(timerObject.id)
        notificationManager.cancel(finishedNotificationId(timerObject))

        if (timerObjects.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
            stopSelf()
        } else {
            // the cancelled finished notification was the foreground one while ringing
            demoteRingingForeground()
        }
    }

    private fun finishedNotificationId(timerObject: TimerObject) =
        (Integer.MAX_VALUE / 3) + timerObject.id * 10

    private fun showFinishedNotification(timerObject: TimerObject) {
        val notificationChannelId = NotificationHelper.TIMER_FINISHED_CHANNEL
        val finishedNotificationId = finishedNotificationId(timerObject)

        val stopIntent = Intent(UPDATE_STATE_ACTION).apply {
            putExtra(ACTION_EXTRA_KEY, ACTION_STOP)
            putExtra(ID_EXTRA_KEY, timerObject.id)
        }
        val stopPendingIntent = PendingIntent.getBroadcast(
            this,
            finishedNotificationId,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = NotificationCompat.Action.Builder(
            null, getString(R.string.stop), stopPendingIntent
        ).build()

        val restartIntent = Intent(UPDATE_STATE_ACTION).apply {
            putExtra(ACTION_EXTRA_KEY, TIMER_RESTART)
            putExtra(ID_EXTRA_KEY, timerObject.id)
        }
        val restartPendingIntent = PendingIntent.getBroadcast(
            this,
            finishedNotificationId + 2,
            restartIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val restartAction = NotificationCompat.Action.Builder(
            null, getString(R.string.timer_restart), restartPendingIntent
        ).build()

        cancelAlarm(timerObject)

        val deleteIntent = Intent(UPDATE_STATE_ACTION).apply {
            putExtra(ACTION_EXTRA_KEY, ACTION_STOP)
            putExtra(ID_EXTRA_KEY, timerObject.id)
        }
        val deletePendingIntent = PendingIntent.getBroadcast(
            this, finishedNotificationId + 1, deleteIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, notificationChannelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setSilent(true)
            .setContentTitle(
                timerObject.label.value?.takeIf { it.isNotBlank() }?.let {
                    getString(R.string.finished_named_timer, it)
                } ?: getString(R.string.timer_finished)
            )
            .setContentIntent(contentIntent)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDeleteIntent(deletePendingIntent)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(stopAction)
            .addAction(restartAction)
            .build().apply {
                flags = flags or NotificationCompat.FLAG_INSISTENT
            }

        // The ringing notification IS the foreground notification: a cached process
        // is frozen/killed by Android within seconds, silencing the ring until the
        // app is reopened. FGS notifications show without POST_NOTIFICATIONS on 13+.
        startForeground(finishedNotificationId, notification)
        isForeground = true
    }

    private fun pauseResumeAction(timerObject: TimerObject): NotificationCompat.Action {
        val text =
            if (timerObject.state.value == WatchState.PAUSED) R.string.resume else R.string.pause
        return getAction(text, ACTION_PAUSE_RESUME, 5, timerObject.id)
    }

    private fun getAction(
        @StringRes stringRes: Int, action: String, requestCode: Int, objectId: Int
    ): NotificationCompat.Action {
        val intent = Intent(UPDATE_STATE_ACTION).putExtra(ACTION_EXTRA_KEY, action)
            .putExtra(ID_EXTRA_KEY, objectId)
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            requestCode + objectId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Action.Builder(null, getString(stringRes), pendingIntent).build()
    }

    private fun stopAction(timerObject: TimerObject) = getAction(
        R.string.stop, ACTION_STOP, 4, timerObject.id
    )

    private fun restarttimer(timerObject: TimerObject) = getAction(
        R.string.timer_restart, TIMER_RESTART, 7, timerObject.id
    )

    private fun add5MinAction(timerObject: TimerObject) = getAction(
        R.string.add_5_minutes, ACTION_ADD_5_MIN, 6, timerObject.id
    )

    fun updateLabel(id: Int, newLabel: String) {
        timerObjects.firstOrNull { it.id == id }?.let {
            it.label.value = newLabel
            persist(it)
            updateNotification(it)
        }
    }

    fun updateRingtone(id: Int, newRingtoneUri: Uri?) {
        timerObjects.firstOrNull { it.id == id }?.let {
            it.ringtone = newRingtoneUri
            persist(it)
        }
    }

    fun updateVibrate(id: Int, vibrate: Boolean) {
        timerObjects.firstOrNull { it.id == id }?.let {
            it.vibrate = vibrate
            persist(it)
        }
    }

    /* ======================= persistence / sync ======================= */

    /** Write [obj]'s current state as a local change (stamped, dirty, synced). */
    private fun persist(obj: TimerObject, deleted: Boolean = false) {
        val stamp = SyncClock.now()
        obj.updatedAt = stamp
        val row = obj.toEntity(stamp, deleted)
        scope.launch {
            runCatching { timerRepository.saveLocal(row) }
                .onFailure { Log.e("TimerService", "persisting timer failed", it) }
        }
    }

    private fun TimerObject.toEntity(stamp: Long, deleted: Boolean): TimerEntity {
        val stateName = when {
            ringing -> TimerStates.RINGING
            state.value == WatchState.RUNNING -> TimerStates.RUNNING
            else -> TimerStates.PAUSED
        }
        return TimerEntity(
            uuid = uuid,
            localId = id,
            label = label.value,
            durationMs = initialPosition.toLong(),
            state = stateName,
            endsAt = if (stateName == TimerStates.PAUSED) null else endsAt,
            remainingMs = if (stateName == TimerStates.PAUSED) currentPosition.value.toLong() else null,
            ringtone = ringtone?.toString(),
            vibrate = vibrate,
            updatedAt = stamp,
            deleted = deleted
        )
    }

    /** Bring the in-memory timers in line with the table (remote changes, restore after death). */
    @SuppressLint("NewApi")
    private fun reconcile(rows: List<TimerEntity>) {
        var changed = false
        val now = System.currentTimeMillis()
        for (row in rows) {
            val obj = timerObjects.find { it.uuid == row.uuid }
            if (row.deleted) {
                if (obj != null && row.updatedAt > obj.updatedAt) {
                    stop(obj, cancelled = true, persistStop = false)
                    changed = true
                }
                continue
            }
            if (obj == null) {
                if (restore(row, now)) changed = true
            } else if (row.updatedAt > obj.updatedAt) {
                applyRow(obj, row, now)
                changed = true
            }
        }
        if (changed) {
            invokeChangeListener()
            ensureForeground()
        }
    }

    /** A persisted timer this service doesn't know yet. Returns whether one was added. */
    @SuppressLint("NewApi")
    private fun restore(row: TimerEntity, now: Long): Boolean {
        val endsAt = row.endsAt ?: now
        val stale = when (row.state) {
            TimerStates.RUNNING -> endsAt < now - MISSED_GRACE_MS
            TimerStates.RINGING -> endsAt < now - RINGING_RESTORE_MS
            else -> false
        }
        if (stale) {
            // it ended while the phone was offline / the process was dead: don't ring hours late
            if (!missedUuids.add(row.uuid)) return false
            MissedNotifier.timer(this, row.localId, row.label)
            val stamp = SyncClock.now()
            scope.launch {
                runCatching { timerRepository.saveLocal(row.copy(deleted = true, updatedAt = stamp)) }
            }
            return false
        }

        val obj = TimerObject(
            id = row.localId,
            label = mutableStateOf(row.label),
            currentPosition = mutableStateOf(
                when (row.state) {
                    TimerStates.PAUSED -> (row.remainingMs ?: 0L).toInt()
                    else -> (endsAt - now).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                }
            ),
            initialPosition = row.durationMs.toInt(),
            state = mutableStateOf(
                if (row.state == TimerStates.PAUSED) WatchState.PAUSED else WatchState.RUNNING
            ),
            ringtone = row.ringtone?.toUri(),
            vibrate = row.vibrate,
            uuid = row.uuid,
            endsAt = endsAt,
            updatedAt = row.updatedAt
        )
        timerObjects.add(obj)
        when {
            row.state == TimerStates.PAUSED -> updateNotification(obj)
            endsAt <= now -> expire(obj)
            else -> {
                scheduleAlarm(obj)
                acquireWakeLock()
                updateNotification(obj)
            }
        }
        return true
    }

    /** A newer version of a timer we already have (remote pause/resume/+time/label…). */
    @SuppressLint("NewApi")
    private fun applyRow(obj: TimerObject, row: TimerEntity, now: Long) {
        obj.updatedAt = row.updatedAt
        obj.label.value = row.label
        when (row.state) {
            TimerStates.RUNNING -> {
                clearRinging(obj)
                obj.state.value = WatchState.RUNNING
                obj.endsAt = row.endsAt ?: now
                obj.currentPosition.value =
                    (obj.endsAt - now).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                cancelAlarm(obj)
                if (obj.endsAt <= now) {
                    expire(obj)
                    return
                }
                scheduleAlarm(obj)
                acquireWakeLock()
            }

            TimerStates.PAUSED -> {
                clearRinging(obj)
                obj.state.value = WatchState.PAUSED
                obj.currentPosition.value = (row.remainingMs ?: 0L).toInt()
                cancelAlarm(obj)
                releaseWakeLockIfIdle()
            }

            TimerStates.RINGING -> {
                // only this phone rings its timers; a remote "ringing" just means it ran out
                if (!obj.ringing && obj.endsAt <= now) expire(obj)
            }
        }
        updateNotification(obj)
    }

    override fun onDestroy() {
        isAlive = false
        scope.cancel()
        releaseWakeLock()
        runCatching {
            unregisterReceiver(receiver)
        }
        timer.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent) = binder

    inner class LocalBinder : Binder() {
        fun getService() = this@TimerService
    }

    companion object {
        const val UPDATE_STATE_ACTION = "com.bnyro.clock.UPDATE_STATE"
        const val ACTION_EXTRA_KEY = "action"
        const val ID_EXTRA_KEY = "id"
        const val INITIAL_TIMER_EXTRA_KEY = "timer"
        const val ACTION_PAUSE_RESUME = "pause_resume"
        const val ACTION_STOP = "stop"
        private const val UPDATE_DELAY = 100
        const val TIMER_RESTART = "timer_restart"
        const val ACTION_ADD_5_MIN = "add_5_min"
        const val ACTION_TIMER_EXPIRED = "com.bnyro.clock.TIMER_EXPIRED"

        /** Started by sync / the kicker to (re)attach to persisted timers. */
        const val ACTION_SYNC = "com.bnyro.clock.TIMER_SYNC"

        /** A running timer that ended longer ago than this is "missed", not rung. */
        const val MISSED_GRACE_MS = 60_000L

        /** A ringing timer restored after process death rings again only within this window. */
        private const val RINGING_RESTORE_MS = 10 * 60_000L
        private const val PLACEHOLDER_NOTIFICATION_ID = 71_000

        /** Whether an instance exists (it follows the timers table itself while alive). */
        @Volatile
        var isAlive = false
            private set

        private fun expiryIntent(context: Context, localId: Int) =
            Intent(context, TimerAlarmReceiver::class.java).apply {
                putExtra(ID_EXTRA_KEY, localId)
                action = ACTION_TIMER_EXPIRED
            }

        /** Schedule the ring of timer [localId] at local wall-clock [endsAt]. */
        @SuppressLint("ScheduleExactAlarm")
        fun scheduleExpiry(context: Context, localId: Int, endsAt: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                localId,
                expiryIntent(context, localId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmInfo = AlarmManager.AlarmClockInfo(endsAt, pendingIntent)
            try {
                alarmManager.setAlarmClock(alarmInfo, pendingIntent)
            } catch (e: SecurityException) {
                Log.e("TimerService", "timer error!", e)
            }
        }

        fun cancelExpiry(context: Context, localId: Int) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                localId,
                expiryIntent(context, localId),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            pendingIntent?.let {
                alarmManager.cancel(it)
                it.cancel()
            }
        }
    }
}
