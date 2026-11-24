package com.bnyro.clock.util.services

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Vibrator
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.bnyro.clock.App
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.domain.model.Permission
import com.bnyro.clock.presentation.screens.alarm.AlarmActivity
import com.bnyro.clock.ui.MainActivity
import com.bnyro.clock.util.AlarmHelper
import com.bnyro.clock.util.AudioDeviceHelper
import com.bnyro.clock.util.BluetoothRinger
import com.bnyro.clock.util.NotificationHelper
import com.bnyro.clock.util.Preferences
import com.bnyro.clock.util.TimeHelper
import com.bnyro.clock.domain.model.OccurrenceEntity
import com.bnyro.clock.domain.model.OccurrenceStates
import com.bnyro.clock.sync.SyncClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Timer
import java.util.TimerTask

class AlarmService : Service() {
    private val notificationId = 5
    private var isPlaying = false
    private var vibrator: Vibrator? = null
    private var mediaPlayer: MediaPlayer? = null

    /** Quiet Bluetooth headset copy of the ring (a second, gain-controlled player). */
    private var bluetoothRinger: BluetoothRinger? = null
    private var currentAlarm: Alarm? = null

    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    /** Held while the alarm rings: without focus, OEM audio policy can duck or
     *  mute an unfocused alarm player mid-ring. */
    private var ringFocusRequest: AudioFocusRequest? = null

    // sync: stop ringing when another device (ntfy action / API) dismisses or snoozes this occurrence
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var occurrenceWatch: Job? = null

    val timer = Timer()
    private var volume: Float = 0.1f

    private val volumeHandler = Handler(Looper.getMainLooper())
    private val volumeRunnable = object : Runnable {
        override fun run() {
            if (volume < MAX_VOLUME) {
                mediaPlayer!!.setVolume(volume, volume)
                volume += VOLUME_INCREASE_STEP
                volumeHandler.postDelayed(this, VOLUME_INCREASE_INTERVAL)
            }
        }
    }

    private val alarmActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.d("AlarmService", "magga")
            when (intent?.getStringExtra(ACTION_EXTRA_KEY)) {
                DISMISS_ACTION -> {
                    //maybe fixes a super shitty bug that was shitty kinda D:
                    currentAlarm?.let { alarm ->
                        AlarmHelper.enqueue(this@AlarmService, alarm, skipToday = true)
                    }
                    stopSelf()
                }
                SNOOZE_ACTION -> {
                    AlarmHelper.snooze(this@AlarmService, currentAlarm!!)
                    stopSelf()
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        ContextCompat.registerReceiver(
            this,
            alarmActionReceiver,
            IntentFilter(ALARM_INTENT_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        super.onCreate()
    }

    override fun onDestroy() {
        occurrenceWatch?.cancel()
        serviceScope.cancel()
        RingingOccurrence.finish(this)
        stop()
        timer.cancel()
        unregisterReceiver(alarmActionReceiver)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(AlarmHelper.EXTRA_ID, -1).takeIf { it != -1L }
            ?: return START_STICKY
        val alarmRepository = (application as App).container.alarmRepository
        val alarm = runBlocking {
            alarmRepository.getAlarmById(id)
        } ?: return START_STICKY
        val notification = createNotification(this, alarm)
        startForeground(notificationId, notification)

        play(alarm)
        currentAlarm = alarm
        val occurrenceAt = intent?.getLongExtra(AlarmHelper.EXTRA_AT, 0L)?.takeIf { it > 0L }
            ?: (System.currentTimeMillis() / 60_000L * 60_000L)
        watchOccurrence(alarm, RingingOccurrence.start(this, alarm, occurrenceAt))
        val alarmActivityIntent = Intent(this, AlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
            putExtra(AlarmHelper.EXTRA_ID, alarm.id)
        }
        startActivity(alarmActivityIntent)
        val alarmTimeoutMinutes = Preferences.instance.getInt(
            Preferences.alarmTimeoutMinutesKey,
            ALARM_TIMEOUT_MINUTES
        )
        timer.schedule(object : TimerTask() {
            @SuppressLint("MissingPermission")
            override fun run() {
                if (Permission.NotificationPermission.hasPermission(this@AlarmService)) {
                    val contentIntent = PendingIntent.getActivity(
                        this@AlarmService,
                        alarm.id.toInt(),
                        Intent(this@AlarmService, MainActivity::class.java)
                            .setAction(android.provider.AlarmClock.ACTION_SHOW_ALARMS),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    NotificationManagerCompat.from(this@AlarmService).notify(
                        alarm.id.toInt() + MISSED_ALARM_ID_OFFSET,
                        NotificationCompat.Builder(
                            this@AlarmService,
                            NotificationHelper.MISSED_ALARM_CHANNEL
                        )
                            .setSmallIcon(R.drawable.ic_notification)
                            .setSilent(true)
                            .setContentTitle(
                                alarm.label?.takeIf { it.isNotBlank() }?.let {
                                    getString(
                                        R.string.named_alarm_missed,
                                        it,
                                        TimeHelper.millisToFormatted(this@AlarmService, alarm.time)
                                    )
                                } ?: getString(
                                    R.string.alarm_missed,
                                    TimeHelper.millisToFormatted(this@AlarmService, alarm.time)
                                )
                            )
                            .setContentText(
                                resources.getQuantityString(
                                    R.plurals.alarm_rang_for_minutes,
                                    alarmTimeoutMinutes,
                                    alarmTimeoutMinutes
                                )
                            )
                            .setContentIntent(contentIntent)
                            .setAutoCancel(true)
                            .build()
                    )
                }
                RingingOccurrence.recordMissed(this@AlarmService)
                stopSelf()
            }
        }, alarmTimeoutMinutes * 60 * 1000L)
        return START_STICKY
    }

    private fun watchOccurrence(alarm: Alarm, ringing: RingingOccurrence.Current) {
        occurrenceWatch?.cancel()
        if (alarm.uuid.isBlank()) return
        val repository = (application as App).container.occurrenceRepository
        occurrenceWatch = serviceScope.launch {
            repository.stream(OccurrenceEntity.idOf(alarm.uuid, ringing.at)).collect { occurrence ->
                if (occurrence == null || ringing.resolved) return@collect
                if (occurrence.originDevice == SyncClock.deviceIdOrEmpty) return@collect
                when (occurrence.status) {
                    OccurrenceStates.DISMISSED -> {
                        ringing.resolved = true
                        AlarmHelper.enqueue(this@AlarmService, alarm, skipToday = true)
                        stopSelf()
                    }

                    OccurrenceStates.SNOOZED -> {
                        ringing.resolved = true
                        val until = occurrence.snoozeUntil
                            ?: (System.currentTimeMillis() + alarm.snoozeMinutes * 60_000L)
                        AlarmHelper.snoozeUntil(this@AlarmService, alarm, until, ringing.at)
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun play(alarm: Alarm) {
        // stop() checks to see if we are already playing.
        stop()
        requestRingFocus()
        if (alarm.soundEnabled) {
            val alert: Uri? = alarm.soundUri?.toUri() ?: RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_ALARM
            )
            mediaPlayer = MediaPlayer()
            mediaPlayer!!.setOnErrorListener { mp, _, _ ->
                Log.e("Media Player", "Error occurred while playing audio.")
                mp.stop()
                mp.release()
                mediaPlayer = null
                true
            }
            try {
                mediaPlayer!!.setDataSource(this, alert!!)
                startAlarm(mediaPlayer!!)
                // dual output: a second, quiet copy of the same sound into a
                // connected Bluetooth headset (no-op without one). No crescendo
                // here - the copy plays at the fixed slider gain throughout.
                startBluetoothCopy(alert)
            } catch (e: Exception) {
                Log.e("Failed to play ringtone", e.message, e)
            }
        }
        /* Start the vibrator after everything is ok with the media player */
        if (alarm.vibrate) {
            val vibrationPattern = alarm.vibrationPattern.map(Int::toLong).toLongArray()
            vibrator!!.vibrate(vibrationPattern, 0)
        } else {
            vibrator!!.cancel()
        }
        isPlaying = true
    }

    /** See [TimerService]'s equivalent: alarm audio must hold focus. */
    private fun requestRingFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(NotificationHelper.audioAttributes)
                .build()
            audioManager.requestAudioFocus(request)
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

    private fun startAlarm(player: MediaPlayer) {
        player.isLooping = true
        player.setAudioAttributes(NotificationHelper.audioAttributes)
        player.prepare()
        // force the alarm to the phone speaker, never headphones/Bluetooth:
        // start muted until the speaker route is confirmed, and only begin the
        // crescendo once the player may be audible
        AudioDeviceHelper.startOnSpeaker(this, player, "alarm") {
            volumeHandler.post(volumeRunnable)
        }
    }
    /** Start the quiet Bluetooth copy (see [BluetoothRinger]); speaker-only when none connected. */
    private fun startBluetoothCopy(uri: Uri) {
        bluetoothRinger = BluetoothRinger(this, "alarm").also {
            it.start(uri, BluetoothRinger.gainFromPrefs(this)) {
                runCatching { mediaPlayer?.routedDevice }.getOrNull()
            }
        }
    }

    /**
     * Stops alarm
     */
    fun stop() {
        abandonRingFocus()
        // release the bluetooth copy even when the speaker path already ended
        // (play() calls stop() first and relies on this being a clean slate)
        bluetoothRinger?.stop()
        bluetoothRinger = null
        if (!isPlaying) return
        isPlaying = false

        volumeHandler.removeCallbacks(volumeRunnable)
        volume = 0.1f
        // Stop audio playing
        if (mediaPlayer != null) {
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
        }
        NotificationManagerCompat.from(this).cancel(notificationId)
        // Stop vibrator
        vibrator?.cancel()

        val closeAlarmAlertIntent = Intent(AlarmActivity.ALARM_ALERT_CLOSE_ACTION).apply {
            putExtra(AlarmActivity.ACTION_EXTRA_KEY, AlarmActivity.CLOSE_ACTION)
            `package` = packageName
        }
        sendBroadcast(closeAlarmAlertIntent)
    }

    private fun createNotification(context: Context, alarm: Alarm): Notification {
        NotificationManagerCompat.from(context).cancel(
            alarm.id.toInt() + AlarmHelper.PRE_ALARM_ID_OFFSET
        )
        val alarmActivityIntent = Intent(context, AlarmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
            .putExtra(AlarmHelper.EXTRA_ID, alarm.id)

        val pendingIntent = PendingIntent.getActivity(
            this@AlarmService,
            0,
            alarmActivityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                val backgroundActivityStartMode =
                    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    } else {
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    }
                ActivityOptions.makeBasic().apply {
                    pendingIntentCreatorBackgroundActivityStartMode =
                        backgroundActivityStartMode
                }.toBundle()
            } else {
                null
            }
        )

        val dismissIntent = Intent(ALARM_INTENT_ACTION).setPackage(packageName)
            .putExtra(ACTION_EXTRA_KEY, DISMISS_ACTION)
        val dismissAction = NotificationCompat.Action.Builder(
            null,
            getString(R.string.dismiss),
            getPendingIntent(dismissIntent, 2)
        )
        val targetAlarmTimeMs = AlarmHelper.getAlarmTime(alarm) ?: System.currentTimeMillis()

        return NotificationCompat.Builder(context, NotificationHelper.ALARM_CHANNEL).apply {
            val formattedTime = TimeHelper.formatTime(
                context,
                java.time.Instant.ofEpochMilli(targetAlarmTimeMs)
                    .atZone(java.time.ZoneId.systemDefault())
            )

            setSmallIcon(R.drawable.ic_notification)
            setContentTitle(
                alarm.label?.takeIf { it.isNotBlank() }?.let { label ->
                    context.getString(
                        R.string.ringing_named_alarm,
                        label,
                        formattedTime
                    )
                } ?: context.getString(R.string.ringing_alarm, formattedTime)
            )
            setAutoCancel(false)
            priority = NotificationCompat.PRIORITY_MAX
            foregroundServiceBehavior = FOREGROUND_SERVICE_IMMEDIATE
            setCategory(NotificationCompat.CATEGORY_ALARM)
            setFullScreenIntent(pendingIntent, true)
            if (alarm.snoozeEnabled) {
                val snoozeIntent = Intent(ALARM_INTENT_ACTION).setPackage(packageName)
                    .putExtra(ACTION_EXTRA_KEY, SNOOZE_ACTION)
                addAction(
                    NotificationCompat.Action.Builder(
                        null,
                        getString(R.string.snooze),
                        getPendingIntent(snoozeIntent, 3)
                    ).build()
                )
            }
            addAction(dismissAction.build())
            // deliberately NO delete intent and not dismissable by swipe: the delete
            // intent fires on system/OEM-initiated removals too, and a removed
            // notification must never silence an alarm ring. Dismiss/Snooze actions
            // and the full-screen activity are the only ways to end the ring.
            setOngoing(true)
        }.build()
    }

    private fun getPendingIntent(intent: Intent, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    companion object {
        const val ALARM_INTENT_ACTION = "com.bnyro.clock.ALARM_ACTION"
        const val ACTION_EXTRA_KEY = "action"
        const val DISMISS_ACTION = "DISMISS"
        const val SNOOZE_ACTION = "SNOOZE"
        const val ALARM_TIMEOUT_MINUTES = 10
        private const val MISSED_ALARM_ID_OFFSET = 8000

        private const val MAX_VOLUME: Float = 1.0f
        private const val VOLUME_INCREASE_STEP: Float = 0.05f
        private const val VOLUME_INCREASE_INTERVAL: Long = 1000
    }
}
