package com.bnyro.clock.util

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bnyro.clock.telemetry.Telemetry

/**
 * The Bluetooth headset copy of a ringing alarm/timer.
 *
 * A single MediaPlayer cannot output to two devices, and Android's combined
 * multi-device routing is a privileged API. So the ring is played TWICE: the
 * service's own player stays pinned to the built-in speaker at full system
 * alarm volume (AudioDeviceHelper), and this class plays a second, identical
 * player into a connected Bluetooth A2DP/LE audio device at a separate gain
 * from the "Bluetooth volume" slider (Preferences.bluetoothVolumeKey).
 * Speaker and Bluetooth live on different AudioFlinger output threads, so
 * both can sound at once. Both players carry USAGE_ALARM attributes and the
 * same URI/looping.
 *
 * setPreferredDevice is only a request, so a guard verifies the ACTUAL route
 * while playing (getRoutedDevice + OnRoutingChangedListener) and drops this
 * copy when it is not really on the intended device. It must never end up on
 * the same device as the speaker copy (two copies into one device double the
 * volume), and a mid-ring Bluetooth disconnect must not affect the speaker
 * copy, which keeps ringing regardless.
 *
 * All state changes log under the "ClockRinger" tag: intended device type,
 * actual routed device (type + name) and gain - the real-device dual-output
 * test is verified from logcat over ADB.
 *
 * Note: the Bluetooth copy lags the speaker by the headset's latency
 * (~150-300 ms for A2DP). Accepted deliberately; the speaker is not delayed
 * to compensate (a room-hearable ring must not wait on a radio).
 */
class BluetoothRinger(private val context: Context, private val source: String) {

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var intended: AudioDeviceInfo? = null
    private var gain = 0f
    private var startedAt = 0L
    private var confirmed = false
    private var sameDeviceTicks = 0
    private var firstSameDeviceAt = 0L

    /** Actual routed device of the speaker copy, read fresh (null when unknown). */
    private var speakerRouted: (() -> AudioDeviceInfo?)? = null

    /** True while a Bluetooth copy is (still) playing. */
    fun isActive(): Boolean = player != null

    /**
     * Start the headset copy of [uri] (same sound/looping/attributes as the
     * speaker copy) at [gain]. No-op (returns false) when no Bluetooth output
     * device is connected or the copy cannot be created - behaviour is then
     * exactly the speaker-only status quo.
     */
    fun start(uri: Uri, gain: Float, speakerRouted: () -> AudioDeviceInfo?): Boolean {
        stop()
        this.gain = gain
        this.speakerRouted = speakerRouted
        val audioManager = audioManager(context)
        val device = findBluetoothOutput(audioManager) ?: run {
            Log.i(TAG, "$source: no bluetooth output device connected; speaker only")
            return false
        }
        Log.i(
            TAG,
            "$source: starting bluetooth copy: intended type=${device.type} " +
                "name=${device.productName} gain=$gain"
        )
        val p = MediaPlayer()
        return try {
            p.setAudioAttributes(NotificationHelper.audioAttributes)
            p.setDataSource(context, uri)
            p.isLooping = true
            p.prepare()
            // pin BEFORE start (same order as the speaker copy - reliable)
            val pinned = runCatching { p.setPreferredDevice(device) }.getOrDefault(false)
            if (!pinned) Log.w(TAG, "$source: setPreferredDevice rejected; guard will verify")
            p.setVolume(gain, gain)
            p.setOnErrorListener { mp, what, extra ->
                Log.e(TAG, "$source: bluetooth copy error what=$what extra=$extra; dropping copy")
                Telemetry.event(
                    "bt_copy_error", mapOf("source" to source, "what" to what, "extra" to extra)
                )
                drop("error")
                true
            }
            runCatching {
                p.addOnRoutingChangedListener({ router -> verifyRouting(router, "reroute") }, handler)
            }
            p.start()
            player = p
            intended = device
            startedAt = SystemClock.elapsedRealtime()
            confirmed = false
            sameDeviceTicks = 0
            handler.postDelayed(verifyTick, CONFIRM_POLL_MS)
            Telemetry.event(
                "bt_copy_start",
                mapOf("source" to source, "gain" to gain, "deviceType" to device.type)
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "$source: bluetooth copy failed to load $uri", e)
            runCatching { p.release() }
            player = null
            false
        }
    }

    /** Stop and release the copy. Idempotent, never throws (called on every stop path). */
    fun stop() {
        handler.removeCallbacks(verifyTick)
        player?.let { p ->
            runCatching { p.stop() }
            runCatching { p.release() }
            Log.i(TAG, "$source: bluetooth copy stopped")
        }
        player = null
        intended = null
        confirmed = false
    }

    private fun drop(why: String) {
        val routed = player?.let { runCatching { it.routedDevice }.getOrNull() }
        Log.w(
            TAG,
            "$source: dropping bluetooth copy ($why): " +
                "routed type=${routed?.type} name=${routed?.productName} gain=$gain"
        )
        Telemetry.event(
            "bt_copy_drop",
            mapOf(
                "source" to source,
                "why" to why,
                "routedType" to (routed?.type ?: -1),
                "gain" to gain
            )
        )
        stop()
    }

    /**
     * The routing safety guard. Returns true while the copy may keep playing.
     * Called on a timer while ringing and on every routing-change event.
     */
    private fun verifyRouting(router: AudioRouting?, reason: String): Boolean {
        val p = player ?: return false
        val routed = router?.routedDevice ?: runCatching { p.routedDevice }.getOrNull()
        val intendedDevice = intended
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        return when {
            routed == null ->
                // nothing reported (yet or anymore): tolerate briefly, never forever
                if (elapsed >= GUARD_TIMEOUT_MS) {
                    drop("no_route_reported")
                    false
                } else {
                    true
                }

            !BluetoothRouting.isBluetoothOutput(routed.type) -> {
                // mis-routed somewhere non-Bluetooth (often the speaker):
                // never run two copies into one device - drop immediately
                drop("misrouted_type_${routed.type}")
                false
            }

            intendedDevice == null ->
                // stopped concurrently
                false

            sameDevice(routed, intendedDevice) -> {
                if (!confirmed) {
                    confirmed = true
                    Log.i(
                        TAG,
                        "$source: bluetooth copy routed to type=${routed.type} " +
                            "name=${routed.productName} gain=$gain ($reason)"
                    )
                    Telemetry.event(
                        "bt_copy_routed",
                        mapOf("source" to source, "deviceType" to routed.type, "gain" to gain)
                    )
                    handler.removeCallbacks(verifyTick)
                    handler.postDelayed(verifyTick, STEADY_POLL_MS)
                }
                // both players on the SAME device doubles the volume there;
                // graced so the speaker copy's brief start-up mis-route window
                // (AudioDeviceHelper re-pins within ~0.4 s) does not trip it
                val speakerDevice = runCatching { speakerRouted?.invoke() }.getOrNull()
                if (speakerDevice != null && sameDevice(speakerDevice, routed)) {
                    if (sameDeviceTicks == 0) firstSameDeviceAt = SystemClock.elapsedRealtime()
                    sameDeviceTicks++
                    val graceOk =
                        SystemClock.elapsedRealtime() - firstSameDeviceAt >= SAME_DEVICE_GRACE_MS
                    if (sameDeviceTicks >= SAME_DEVICE_TICKS && graceOk) {
                        drop("same_device_as_speaker_type_${speakerDevice.type}")
                        return false
                    }
                } else {
                    sameDeviceTicks = 0
                }
                // headset gone mid-ring (listener often fires first; this is the net)
                if (findBluetoothOutput(audioManager(context)) == null) {
                    drop("bluetooth_device_gone")
                    return false
                }
                true
            }

            else -> {
                // routed to a DIFFERENT (Bluetooth) device than intended
                Log.w(
                    TAG,
                    "$source: routed to type=${routed.type} name=${routed.productName}, " +
                        "re-pinning to intended type=${intendedDevice.type}"
                )
                runCatching { p.setPreferredDevice(intendedDevice) }
                if (!confirmed && elapsed >= GUARD_TIMEOUT_MS) {
                    drop("wrong_device")
                    false
                } else {
                    true
                }
            }
        }
    }

    /** Slow steady-state tick: keeps the disconnect / same-device checks alive. */
    private val verifyTick = object : Runnable {
        override fun run() {
            if (player == null) return
            if (verifyRouting(null, "tick")) handler.postDelayed(this, STEADY_POLL_MS)
        }
    }

    companion object {
        private const val TAG = "ClockRinger"

        /** Poll cadence while waiting for the first confirmed route. */
        private const val CONFIRM_POLL_MS = 50L

        /** Tick cadence once the route is confirmed (disconnect / same-device net). */
        private const val STEADY_POLL_MS = 2_000L

        /** Give the platform this long to honour the preferred device. */
        private const val GUARD_TIMEOUT_MS = 3_000L

        /** Same-device observations before the copy is dropped… */
        private const val SAME_DEVICE_TICKS = 2

        /** …spread over at least this long (ignores reroute bursts). */
        private const val SAME_DEVICE_GRACE_MS = 2_000L

        fun audioManager(context: Context): AudioManager =
            context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        /**
         * The connected Bluetooth output device the copy is intended for
         * (A2DP / LE headset / LE speaker; SCO excluded - see
         * [BluetoothRouting.isBluetoothOutput]). Null when none connected.
         */
        fun findBluetoothOutput(audioManager: AudioManager): AudioDeviceInfo? =
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { BluetoothRouting.isBluetoothOutput(it.type) }

        /** Type+address device identity (AudioDeviceInfo has no value equality). */
        fun sameDevice(a: AudioDeviceInfo, b: AudioDeviceInfo): Boolean =
            a.type == b.type && a.address == b.address

        /** Headset-copy gain from the "Bluetooth volume" slider pref (0..100%). */
        fun gainFromPrefs(context: Context): Float =
            BluetoothRouting.gainFromPercent(
                Preferences.instance.getInt(
                    Preferences.bluetoothVolumeKey,
                    DEFAULT_BLUETOOTH_VOLUME_PERCENT
                )
            )

        const val DEFAULT_BLUETOOTH_VOLUME_PERCENT = 20
    }
}
