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
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Vibrator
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
import com.bnyro.clock.navigation.NotificationRouting
import com.bnyro.clock.sync.MissedNotifier
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.ui.MainActivity
import com.bnyro.clock.util.AudioDeviceHelper
import com.bnyro.clock.util.BluetoothRinger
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

    /** Quiet Bluetooth headset copy of the ring (a second, gain-controlled player). */
    private var bluetoothRinger: BluetoothRinger? = null
    private var isPlaying = false
    private var isForeground = false
    private val vibrator: Vibrator by lazy {
        getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    /** [android.media.AudioFocusRequest] held while the ring plays (API 26+). */
    private var ringFocusRequest: android.media.AudioFocusRequest? = null

    /** When the current ring episode (re)started; drives the periodic ring restart. */
    private var lastRingStart = 0L

    private lateinit var contentIntent: PendingIntent

    /**
     * Plain open-the-app intent for the no-timer placeholder notification; every timer-specific
     * notification builds its own routed intent via [timerTapIntent] instead.
     */

    private val timerRepository by lazy { (application as App).container.timerRepository }

    /** Rows already reported as missed (until their tombstone lands). */
    private val missedUuids = mutableSetOf<String>()

    var onChangeTimers: (objects: Array<TimerObject>) -> Unit = {}
    var timerObjects = mutableListOf<TimerObject>()

    private var wakeLock: PowerManager.WakeLock? = null
    private val createdAt = System.currentTimeMillis()

    /** Set by the MediaPlayer error listener: the ring audio died mid-play. */
    @Volatile
    private var ringAudioFailed = false
    private var lastRingVerify = 0L

    /** Ring episodes that failed to produce audio (telemetry rate limit). */
    private val playFailCounts = mutableMapOf<Int, Int>()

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
                    // who stopped a timer is the #1 open question in ring-death forensics;
                    // the user may not have touched anything. A stop of a RUNNING timer
                    // (e.g. 14 s before expiry) looks identical to a failed ring in every
                    // other signal, so log every stop with its state and remaining time.
                    Telemetry.event(
                        "timer_stop_broadcast",
                        mapOf(
                            "id" to id,
                            "state" to if (obj.ringing) "ringing" else obj.state.value.name.lowercase(),
                            "remainingMs" to (
                                if (obj.state.value == WatchState.PAUSED) {
                                    obj.currentPosition.value.toLong()
                                } else {
                                    obj.endsAt - System.currentTimeMillis()
                                }
                                )
                        )
                    )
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
        requestRingFocus()
        lastRingStart = System.currentTimeMillis()
        val fallback = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val primary = timerObject.ringtone ?: fallback

        ringAudioFailed = false
        var ringUri = primary
        mediaPlayer = tryPlay(primary)
        if (mediaPlayer == null && primary != fallback) {
            // a ringtone URI synced from another device may not resolve here
            ringUri = fallback
            mediaPlayer = tryPlay(fallback)
        }

        if (mediaPlayer == null) {
            val fails = (playFailCounts[timerObject.id] ?: 0) + 1
            playFailCounts[timerObject.id] = fails
            if (fails <= 2 || fails % 12 == 0) {
                Telemetry.event(
                    "timer_ring_play_fail",
                    mapOf(
                        "id" to timerObject.id,
                        "attempt" to fails,
                        "ringtone" to timerObject.ringtone?.toString()?.take(120)
                    )
                )
            }
            isPlaying = false
        } else {
            playFailCounts.remove(timerObject.id)
            isPlaying = true
            // dual output: a second, quiet copy of the same sound into a
            // connected Bluetooth headset (no-op without one)
            startBluetoothCopy(ringUri)
        }

        if (timerObject.vibrate) {
            val pattern = longArrayOf(0, 500, 500)
            vibrator.vibrate(pattern, 0)
        } else {
            vibrator.cancel()
        }
    }

    private fun tryPlay(uri: Uri): MediaPlayer? {
        val player = MediaPlayer()
        return try {
            player.setOnErrorListener { _, what, extra ->
                ringAudioFailed = true
                Telemetry.event("timer_ring_error", mapOf("what" to what, "extra" to extra))
                true
            }
            player.setDataSource(this, uri)
            startAlarm(player)
            player
        } catch (e: Exception) {
            Log.e("TimerService", "playing ringtone failed: $uri", e)
            runCatching { player.release() }
            null
        }
    }

    private fun startAlarm(player: MediaPlayer) {
        player.isLooping = true
        player.setAudioAttributes(NotificationHelper.audioAttributes)
        player.prepare()
        // force the timer sound to the phone speaker, never headphones/Bluetooth:
        // start muted and only become audible once routed to the speaker, so a
        // platform mis-route can never blast connected headphones even briefly
        AudioDeviceHelper.startOnSpeaker(this, player, "timer")
    }

    /**
     * Stops the audio and vibration. Never throws: a player left in an error
     * state makes stop() throw, which would crash the process mid-ring.
     */
    /**
     * Alarm audio must hold audio focus: without it, OEM audio policy can duck or
     * mute an unfocused alarm player mid-ring (seen as a ring that goes silent
     * while the MediaPlayer still reports isPlaying).
     */
    private fun requestRingFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = android.media.AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            ).setAudioAttributes(NotificationHelper.audioAttributes).build()
            val result = audioManager.requestAudioFocus(request)
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                // focus is what pauses headphone media for the ring; losing it
                // silently would look exactly like "the ring never happened"
                Telemetry.event("timer_ring_focus", mapOf("result" to result))
            }
            ringFocusRequest = request
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null, AudioManager.STREAM_ALARM, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            )
        }
    }

    private fun abandonRingFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ringFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
        ringFocusRequest = null
    }

    /** Start the quiet Bluetooth copy (see [BluetoothRinger]); speaker-only when none connected. */
    private fun startBluetoothCopy(uri: Uri) {
        bluetoothRinger = BluetoothRinger(this, "timer").also {
            it.start(uri, BluetoothRinger.gainFromPrefs(this)) {
                runCatching { mediaPlayer?.routedDevice }.getOrNull()
            }
        }
    }

    private fun stopAudio() {
        bluetoothRinger?.stop()
        bluetoothRinger = null
        mediaPlayer?.let { player ->
            runCatching { player.stop() }
            runCatching { player.release() }
        }
        mediaPlayer = null
        isPlaying = false
        abandonRingFocus()
        runCatching { vibrator.cancel() }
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
            this, receiver, IntentFilter(UPDATE_STATE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // restore persisted timers synchronously (an ACTION_TIMER_EXPIRED start needs them
        // right away), then follow the table for remote changes
        val rows = runCatching { runBlocking(Dispatchers.IO) { timerRepository.getAll() } }
            .getOrDefault(emptyList())
        reconcile(rows)
        Telemetry.event(
            "timer_service_create",
            mapOf("objs" to timerObjects.size, "ringing" to timerObjects.count { it.ringing })
        )
        scope.launch {
            timerRepository.getAllStream().collect { reconcile(it) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Telemetry.event(
            "timer_service_start",
            mapOf(
                "action" to (intent?.action ?: "restart"),
                "objs" to timerObjects.size,
                "ringing" to timerObjects.count { it.ringing }
            )
        )
        if (intent?.action == ACTION_TIMER_EXPIRED) {
            val id = intent.getIntExtra(ID_EXTRA_KEY, 0)
            val obj = timerObjects.find { it.id == id }

            if (obj == null) {
                // started via startForegroundService: must go foreground before anything else
                promoteToForeground(null)
                Telemetry.event("timer_expire_unknown", mapOf("id" to id, "objs" to timerObjects.size))
                NotificationManagerCompat.from(this).cancel(id)
                stopIfIdle()
                return START_STICKY
            }

            if (!obj.ringing) {
                // started via startForegroundService: must go foreground before anything else
                promoteToForeground(obj)
                expire(obj, "alarm")
            } else {
                // already ringing (restored in onCreate): foreground is the ringing
                // notification posted by expire(), just drop the stale running one
                NotificationManagerCompat.from(this).cancel(obj.id)
            }

            return START_STICKY
        }
        if (intent?.action == ACTION_RING_CHECK) {
            val ringing = timerObjects.firstOrNull { it.ringing }
            if (ringing != null) {
                // satisfy the startForegroundService contract without visual churn:
                // re-post the ringing notification that already backs the FGS
                foreground(finishedNotificationId(ringing), buildFinishedNotification(ringing))
                verifyRingAudio("check")
            } else {
                promoteToForeground(null)
                stopIfIdle()
            }
            updateRingCheck()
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
        enqueueNew(scheduledObject)
        promoteToForeground(scheduledObject)
        return START_STICKY
    }

    private fun promoteToForeground(preferred: TimerObject?) {
        val featured = LiveActivities.featuredTimer(timerObjects)
        val target = preferred?.takeIf { !it.ringing }
            ?: featured
            ?: timerObjects.firstOrNull { !it.ringing }
            ?: timerObjects.firstOrNull()
        updateLiveSummary()
        val (id, notification) = if (target != null) {
            target.id to getNotification(target, promote = target.id == featured?.id)
        } else {
            PLACEHOLDER_NOTIFICATION_ID to NotificationCompat.Builder(this, NotificationHelper.TIMER_CHANNEL)
                .setContentTitle(getString(R.string.timer))
                .setSmallIcon(R.drawable.ic_notification)
                .setGroup(LiveGroupSummary.GROUP_KEY)
                .setContentIntent(contentIntent)
                .build()
        }
        foreground(id, notification)
        refreshTimerNotifications()
    }

    /** startForeground that records failures instead of crashing the service. */
    private fun foreground(id: Int, notification: android.app.Notification) {
        runCatching { startForeground(id, notification) }
            .onFailure {
                Telemetry.event(
                    "timer_startfg_fail",
                    mapOf("error" to it.javaClass.simpleName, "detail" to it.message?.take(150))
                )
            }
            .onSuccess { isForeground = true }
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

    /**
     * the platform clock layout: title is "Timer" (or the timer's name), remaining
     * time is a countdown chronometer. Only the soonest running timer is
     * requested as a Live Update so the status-bar chip follows the one with
     * the least time remaining.
     */
    /**
     * Push the current live-timer target into the shared group summary (see
     * [LiveGroupSummary]). The featured timer wins: it is the promoted one, so a tap on
     * the collapsed group card lands on it. Ringing timers keep their own routed
     * finished notification; if nothing non-ringing exists the first timer is the target.
     */
    private fun updateLiveSummary() {
        val featured = LiveActivities.featuredTimer(timerObjects)
        val target = featured ?: timerObjects.firstOrNull()
        val title = target?.label?.value?.takeIf { it.isNotBlank() } ?: getString(R.string.timer)
        LiveGroupSummary.setTimerEntry(
            this,
            target?.let { NotificationRouting.Target.Timer(it.id) },
            title
        )
    }

    private fun getNotification(timerObject: TimerObject, promote: Boolean = false) =
        NotificationCompat.Builder(this, NotificationHelper.TIMER_CHANNEL)
            .setContentIntent(timerTapIntent(timerObject))
            .setSmallIcon(R.drawable.ic_notification)
            .setGroup(LiveGroupSummary.GROUP_KEY)
            .addAction(stopAction(timerObject)).addAction(pauseResumeAction(timerObject))
            .addAction(restarttimer(timerObject)).addAction(add5MinAction(timerObject))
            .apply {
                val running = timerObject.state.value == WatchState.RUNNING
                val title = timerObject.label.value?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.timer)
                applyLiveChronometer(
                    title = title,
                    running = running,
                    countDown = true,
                    whenMs = System.currentTimeMillis() + timerObject.currentPosition.value
                )
                // One Live Update chip per app: only the soonest running timer
                // requests promotion. Other running timers still tick in the shade.
                if (running && !promote) {
                    setRequestPromotedOngoing(false)
                }
            }
            .build()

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

        // ring watchdog: while a timer rings, make sure audio is actually audible;
        // a failed play() or a mid-ring player error must not leave a silent ring
        if (timerObjects.any { it.ringing } && now - lastRingVerify >= RING_VERIFY_INTERVAL_MS) {
            lastRingVerify = now
            verifyRingAudio("tick")
        }
    }

    /**
     * Re-play the ring if it should be audible but isn't (failed play, player error), and
     * restart the ring from scratch on a fixed cycle: an OEM audio policy can leave the
     * player "playing" but inaudible with no error callback, and a fresh player re-asserts
     * routing, volume and focus, bounding any silent stretch to one cycle.
     */
    private fun verifyRingAudio(source: String) {
        val ringingObj = timerObjects.firstOrNull { it.ringing } ?: return
        val now = System.currentTimeMillis()
        if (now - lastRingStart >= RING_RESTART_INTERVAL_MS) {
            Telemetry.event("timer_ring_cycle", mapOf("id" to ringingObj.id, "src" to source))
            play(ringingObj)
            return
        }
        val audible = !ringAudioFailed && runCatching { mediaPlayer?.isPlaying == true }.getOrDefault(false)
        if (!audible) {
            Telemetry.event(
                "timer_ring_retry",
                mapOf(
                    "id" to ringingObj.id,
                    "why" to if (ringAudioFailed) "error" else "not_playing",
                    "src" to source
                )
            )
            play(ringingObj)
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
        refreshTimerNotifications()
    }

    private fun pause(timerObject: TimerObject) {
        timerObject.currentPosition.value =
            (timerObject.endsAt - System.currentTimeMillis()).coerceAtLeast(0L).toInt()
        timerObject.state.value = WatchState.PAUSED
        cancelAlarm(timerObject)
        persist(timerObject)
        refreshTimerNotifications()

        releaseWakeLockIfIdle()
    }

    private fun resume(timerObject: TimerObject) {
        timerObject.state.value = WatchState.RUNNING
        timerObject.endsAt = System.currentTimeMillis() + timerObject.currentPosition.value
        scheduleAlarm(timerObject)
        acquireWakeLock()
        persist(timerObject)
        refreshTimerNotifications()
    }

    private fun addTime(timerObject: TimerObject, millis: Int) {
        timerObject.currentPosition.value += millis
        if (timerObject.state.value == WatchState.RUNNING) {
            timerObject.endsAt += millis
            cancelAlarm(timerObject)
            scheduleAlarm(timerObject)
        }
        persist(timerObject)
        refreshTimerNotifications()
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
        refreshTimerNotifications()
    }

    /** The timer ran out: ring and show the finished notification. */
    @RequiresApi(Build.VERSION_CODES.N)
    private fun expire(obj: TimerObject, source: String) {
        Telemetry.event(
            "timer_expire",
            mapOf(
                "id" to obj.id,
                "src" to source,
                "lateMs" to (System.currentTimeMillis() - obj.endsAt).coerceAtLeast(0L)
            )
        )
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
        refreshTimerNotifications()

        // keep a ring-check alarm armed while anything rings: if the process dies
        // mid-ring, it restarts the service, which re-rings from the RINGING row
        updateRingCheck()
    }

    /** Silence a ringing timer that is being restarted or re-armed. */
    private fun clearRinging(obj: TimerObject) {
        if (!obj.ringing) return
        obj.ringing = false
        if (timerObjects.none { it.ringing }) stopAudio()
        NotificationManagerCompat.from(this).cancel(finishedNotificationId(obj))
        // the cancelled notification was the foreground one while ringing
        demoteRingingForeground()
        updateRingCheck()
    }

    /** Ringing ended: re-attach the foreground notification to a live timer (if any). */
    private fun demoteRingingForeground() {
        if (timerObjects.any { it.ringing }) return
        refreshTimerNotifications()
        val featured = LiveActivities.featuredTimer(timerObjects)
        val active = featured ?: timerObjects.firstOrNull() ?: return
        foreground(active.id, getNotification(active, promote = active.id == featured?.id))
    }

    /**
     * Re-post every non-ringing timer so promotion sticks to the soonest
     * remaining one after pause/resume/+time/new timer.
     */
    private fun refreshTimerNotifications() {
        val featuredId = LiveActivities.featuredTimer(timerObjects)?.id
        for (obj in timerObjects) {
            if (obj.ringing) continue
            updateNotification(obj, promote = obj.id == featuredId)
        }
        updateLiveSummary()
    }

    private fun updateNotification(timerObject: TimerObject, promote: Boolean? = null) {
        if (timerObject.ringing) return
        if (ActivityCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            val shouldPromote = promote
                ?: (LiveActivities.featuredTimer(timerObjects)?.id == timerObject.id)
            NotificationManagerCompat.from(this)
                .notify(timerObject.id, getNotification(timerObject, promote = shouldPromote))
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
        updateRingCheck()
        updateLiveSummary()

        if (timerObjects.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
            stopSelf()
        } else {
            // the cancelled finished notification was the foreground one while ringing
            demoteRingingForeground()
        }
    }

    private fun finishedNotificationId(timerObject: TimerObject): Int {
        // server-originated timer ids reach 0x0fffffff; *10 plus the offset overflows
        // Int into a negative notification id, which the OS treats as out of contract
        // (and OEM notification management mishandles). Masked to stay positive+stable.
        return ((Integer.MAX_VALUE / 3) + timerObject.id * 10) and Int.MAX_VALUE
    }

    private fun buildFinishedNotification(timerObject: TimerObject): android.app.Notification {
        val notificationChannelId = NotificationHelper.TIMER_FINISHED_CHANNEL
        val finishedNotificationId = finishedNotificationId(timerObject)

        val stopIntent = Intent(UPDATE_STATE_ACTION).setPackage(packageName).apply {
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

        val restartIntent = Intent(UPDATE_STATE_ACTION).setPackage(packageName).apply {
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

        val notification = NotificationCompat.Builder(this, notificationChannelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setSilent(true)
            .setGroup(LiveGroupSummary.GROUP_KEY)
            .setContentTitle(
                timerObject.label.value?.takeIf { it.isNotBlank() }?.let {
                    getString(R.string.finished_named_timer, it)
                } ?: getString(R.string.timer_finished)
            )
            .setContentIntent(timerTapIntent(timerObject))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            // deliberately NO delete intent: it fires on any system/OEM-initiated
            // removal too, and a removed notification must never silence a ring.
            // The ring ends only on the Stop/Restart actions or the in-app UI.
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(stopAction)
            .addAction(restartAction)
            .build().apply {
                flags = flags or NotificationCompat.FLAG_INSISTENT
            }
        return notification
    }

    /**
     * Tap destination for THIS timer: the timer tab with the timer's card scrolled to and
     * highlighted. One PendingIntent per timer (requestCode = the stable localId) so with
     * several notifications in the shade each opens its own timer.
     */
    private fun timerTapIntent(timerObject: TimerObject): PendingIntent =
        PendingIntent.getActivity(
            this,
            timerObject.id,
            NotificationRouting.timerTapIntent(this, timerObject.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun showFinishedNotification(timerObject: TimerObject) {
        // The ringing notification IS the foreground notification: a cached process
        // is frozen/killed by Android within seconds, silencing the ring until the
        // app is reopened. FGS notifications show without POST_NOTIFICATIONS on 13+.
        foreground(finishedNotificationId(timerObject), buildFinishedNotification(timerObject))
    }

    /* ======================= ring-check alarm ======================= */

    /**
     * While any timer rings, keep an alarm-clock alarm armed [RING_CHECK_INTERVAL_MS] out.
     * If this process dies mid-ring (LMK, freezer, crash), the alarm restarts the
     * service and the RINGING row re-rings after restore. No-ops cancel the alarm.
     */
    private fun updateRingCheck() {
        if (timerObjects.any { it.ringing }) scheduleRingCheck(this) else cancelRingCheck(this)
    }

    private fun pauseResumeAction(timerObject: TimerObject): NotificationCompat.Action {
        val text =
            if (timerObject.state.value == WatchState.PAUSED) R.string.resume else R.string.pause
        return getAction(text, ACTION_PAUSE_RESUME, 5, timerObject.id)
    }

    private fun getAction(
        @StringRes stringRes: Int, action: String, requestCode: Int, objectId: Int
    ): NotificationCompat.Action {
        val intent = Intent(UPDATE_STATE_ACTION).setPackage(packageName)
            .putExtra(ACTION_EXTRA_KEY, action)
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
            refreshTimerNotifications()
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
            row.state == TimerStates.PAUSED -> refreshTimerNotifications()
            endsAt <= now -> expire(obj, "restore")
            else -> {
                scheduleAlarm(obj)
                acquireWakeLock()
                refreshTimerNotifications()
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
                    expire(obj, "restore")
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
                if (!obj.ringing && obj.endsAt <= now) expire(obj, "apply_row")
            }
        }
        refreshTimerNotifications()
    }

    override fun onDestroy() {
        isAlive = false
        LiveGroupSummary.setTimerEntry(this, null, null)
        Telemetry.event(
            "timer_service_destroy",
            mapOf(
                "upMs" to (System.currentTimeMillis() - createdAt),
                "objs" to timerObjects.size,
                "ringing" to timerObjects.count { it.ringing },
                "playing" to isPlaying
            )
        )
        // deliberately do NOT cancel the ring-check alarm: it must survive this
        // process so a death mid-ring is followed by a re-ring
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

        /** Periodic "is the ring actually ringing" self-check (see [updateRingCheck]). */
        const val ACTION_RING_CHECK = "com.bnyro.clock.TIMER_RING_CHECK"

        /** How often the in-service audio watchdog verifies the ring. */
        private const val RING_VERIFY_INTERVAL_MS = 5_000L

        /** Rebuild the ring player from scratch at least this often while ringing:
         *  heals a player that is playing-but-inaudible (no error callback). */
        private const val RING_RESTART_INTERVAL_MS = 30_000L

        /** Ring-check alarm cadence; bounds dead-process ring silence. */
        private const val RING_CHECK_INTERVAL_MS = 60_000L

        private const val RING_CHECK_REQUEST_CODE = 71_005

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

        private fun ringCheckIntent(context: Context) =
            Intent(context, TimerAlarmReceiver::class.java).setAction(ACTION_RING_CHECK)

        /** Arm the periodic ring self-check while a timer rings (see [updateRingCheck]). */
        @SuppressLint("ScheduleExactAlarm")
        fun scheduleRingCheck(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                RING_CHECK_REQUEST_CODE,
                ringCheckIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                // setAlarmClock fires through Doze without SCHEDULE_EXACT_ALARM and its
                // broadcast may start a foreground service from the background
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(
                        System.currentTimeMillis() + RING_CHECK_INTERVAL_MS,
                        null
                    ),
                    pendingIntent
                )
            } catch (e: SecurityException) {
                Log.e("TimerService", "scheduling ring check failed", e)
            }
        }

        fun cancelRingCheck(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                RING_CHECK_REQUEST_CODE,
                ringCheckIntent(context),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            pendingIntent?.let {
                alarmManager.cancel(it)
                it.cancel()
            }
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
                // without SCHEDULE_EXACT_ALARM the timer is set but can never
                // ring - that must not be silent (seen on the e2e emulator:
                // every timer died exactly here with no other signal)
                Log.e("TimerService", "timer error!", e)
                Telemetry.event(
                    "timer_schedule_fail",
                    mapOf("error" to e.javaClass.simpleName, "detail" to e.message?.take(150))
                )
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
