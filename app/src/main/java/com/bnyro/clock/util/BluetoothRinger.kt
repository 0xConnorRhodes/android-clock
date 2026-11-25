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
 * while playing (getRoutedDevice + OnRoutingChangedListener) in two phases:
 *
 * - CONFIRM phase: the copy starts MUTED and waits (re-pinning) for the
 *   platform to actually route it to the headset. Opening a Bluetooth
 *   output stream takes seconds - on the Pixel 8a + Jabra Evolve2 75, v39
 *   dropped the copy at 0.3 s / 1.0 s because getRoutedDevice still
 *   reported the speaker while the A2DP output was still opening. The copy
 *   is inaudible the whole wait (gain 0), so "never two AUDIBLE copies into
 *   one device" holds even while it briefly sits on the speaker device.
 *   If the route has not engaged after CONFIRM_GRACE_MS the copy is dropped.
 * - STEADY phase (route confirmed, copy unmuted at the slider gain): a
 *   reroute away from the headset mutes FIRST, then re-pins; the copy
 *   recovers (unmutes) if the route returns within RECONFIRM_GRACE_MS, and
 *   is dropped if the misroute persists, if it lands on the same device as
 *   the speaker copy for longer than SAME_DEVICE_GRACE_MS, or if the
 *   headset disconnects. A mid-ring Bluetooth disconnect never affects the
 *   speaker copy, which keeps ringing regardless.
 *
 * All state changes log under the "ClockRinger" tag with elapsed
 * timestamps: intended device type, actual routed device (type + name),
 * gain, setPreferredDevice boolean + readback, and every routing event -
 * the real-device dual-output test is verified from logcat over ADB.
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

    /** False until the platform has routed the copy to the headset; muted until then. */
    private var confirmed = false

    /** When the current mis-route stretch began (0 = routed as intended). */
    private var misAt = 0L

    /** Last routed "type/name" observation (change-logging during confirm). */
    private var lastObserved: String? = null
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
            // start the clock before prepare: the pin can engage (and fire the
            // routing listener) this early
            startedAt = SystemClock.elapsedRealtime()
            p.prepare()
            // pin AFTER prepare, BEFORE start (same order as the speaker copy).
            // Boolean return AND readback both logged - v39 evidence needs to
            // distinguish "pin rejected" from "pin accepted, route slow".
            val pinned = runCatching { p.setPreferredDevice(device) }.getOrDefault(false)
            val pinnedDevice = runCatching { p.preferredDevice }.getOrNull()
            Log.i(
                TAG,
                "$source: setPreferredDevice(type=${device.type} " +
                    "name=${device.productName}) -> $pinned; preferredDevice now " +
                    "type=${pinnedDevice?.type} name=${pinnedDevice?.productName}"
            )
            // MUTED until the headset route actually engages (see class doc):
            // while unconfirmed the player would sit on whatever the platform
            // picked first - often the speaker, right under the full-volume
            // speaker copy. Gain 0 keeps that harmless.
            p.setVolume(0f, 0f)
            p.setOnErrorListener { mp, what, extra ->
                Log.e(TAG, "$source: bluetooth copy error what=$what extra=$extra; dropping copy")
                Telemetry.event(
                    "bt_copy_error", mapOf("source" to source, "what" to what, "extra" to extra)
                )
                drop("error")
                true
            }
            runCatching {
                p.addOnRoutingChangedListener({ router ->
                    // every event logged with its elapsed timestamp for the
                    // first seconds - the retest reads route engagement speed
                    val r = runCatching { router.routedDevice }.getOrNull()
                    Log.i(
                        TAG,
                        "$source: routing event after " +
                            "${SystemClock.elapsedRealtime() - startedAt}ms: " +
                            "type=${r?.type} name=${r?.productName}"
                    )
                    verifyRouting(router, "reroute")
                }, handler)
            }
            p.start()
            player = p
            intended = device
            confirmed = false
            misAt = 0L
            sameDeviceTicks = 0
            lastObserved = null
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
        misAt = 0L
        lastObserved = null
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
        val intendedDevice = intended ?: return false
        val routed = router?.routedDevice ?: runCatching { p.routedDevice }.getOrNull()
        return if (!confirmed) {
            confirmPhase(p, routed, intendedDevice, reason)
        } else {
            steadyPhase(p, routed, intendedDevice, reason)
        }
    }

    /**
     * Route-engagement phase: the copy is muted until the platform honours
     * the pin. Mis-route observations here are expected (BT output opens take
     * seconds) - re-pin and wait; only the grace decides the drop.
     */
    private fun confirmPhase(
        p: MediaPlayer,
        routed: AudioDeviceInfo?,
        intendedDevice: AudioDeviceInfo,
        reason: String
    ): Boolean {
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        val observed = routed?.let { "${it.type}/${it.productName}" } ?: "none"
        if (observed != lastObserved) {
            Log.i(TAG, "$source: route observation after ${elapsed}ms ($reason): $observed")
            lastObserved = observed
        }
        return when {
            routed != null && sameDevice(routed, intendedDevice) -> {
                confirmed = true
                misAt = 0L
                p.setVolume(gain, gain)
                Log.i(
                    TAG,
                    "$source: bluetooth copy CONFIRMED on type=${routed.type} " +
                        "name=${routed.productName} gain=$gain after ${elapsed}ms ($reason)"
                )
                Telemetry.event(
                    "bt_copy_routed",
                    mapOf(
                        "source" to source,
                        "deviceType" to routed.type,
                        "gain" to gain,
                        "delayMs" to elapsed
                    )
                )
                handler.removeCallbacks(verifyTick)
                handler.postDelayed(verifyTick, STEADY_POLL_MS)
                true
            }

            elapsed >= CONFIRM_GRACE_MS -> {
                // platform never moved the copy to the headset; nothing is
                // audible from this copy anyway - drop it
                drop("no_headset_route_after_${elapsed}ms_last_${observed.replace('/', '_')}")
                false
            }

            routed != null -> {
                // still on the wrong device (usually the speaker): re-assert
                // the pin and give the A2DP/LE output time to open
                runCatching { p.setPreferredDevice(intendedDevice) }
                true
            }

            else -> true // nothing reported yet
        }
    }

    /** Confirmed phase: reroute away → mute first, re-pin, recover or drop. */
    private fun steadyPhase(
        p: MediaPlayer,
        routed: AudioDeviceInfo?,
        intendedDevice: AudioDeviceInfo,
        reason: String
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (routed != null && sameDevice(routed, intendedDevice)) {
            if (misAt != 0L) {
                Log.i(
                    TAG,
                    "$source: bluetooth copy back on type=${routed.type} " +
                        "name=${routed.productName} after ${now - misAt}ms; unmuting ($reason)"
                )
                misAt = 0L
                sameDeviceTicks = 0
                p.setVolume(gain, gain)
            }
            // headset gone mid-ring (listener often fires first; this is the net)
            if (findBluetoothOutput(audioManager(context)) == null) {
                drop("bluetooth_device_gone")
                return false
            }
            // both players on the SAME device doubles the volume there;
            // graced so the speaker copy's brief start-up mis-route window
            // (AudioDeviceHelper re-pins within ~0.4 s) does not trip it
            val speakerDevice = runCatching { speakerRouted?.invoke() }.getOrNull()
            if (speakerDevice != null && sameDevice(speakerDevice, routed)) {
                if (sameDeviceTicks == 0) firstSameDeviceAt = now
                sameDeviceTicks++
                if (sameDeviceTicks >= SAME_DEVICE_TICKS &&
                    now - firstSameDeviceAt >= SAME_DEVICE_GRACE_MS
                ) {
                    drop("same_device_as_speaker_type_${speakerDevice.type}")
                    return false
                }
            } else {
                sameDeviceTicks = 0
            }
            return true
        }
        // rerouted away from the headset (speaker, wired, wrong BT): mute
        // FIRST so the speaker device can never carry two audible copies,
        // then re-pin and either recover or drop
        if (misAt == 0L) {
            misAt = now
            runCatching { p.setVolume(0f, 0f) }
            Log.w(
                TAG,
                "$source: rerouted to type=${routed?.type} " +
                    "name=${routed?.productName}; muted, re-pinning ($reason)"
            )
        }
        runCatching { p.setPreferredDevice(intendedDevice) }
        val speakerDevice = runCatching { speakerRouted?.invoke() }.getOrNull()
        if (routed != null && speakerDevice != null && sameDevice(speakerDevice, routed) &&
            now - misAt >= SAME_DEVICE_GRACE_MS
        ) {
            drop("same_device_as_speaker_type_${speakerDevice.type}")
            return false
        }
        if (now - misAt >= RECONFIRM_GRACE_MS) {
            drop("rerouted_type_${routed?.type ?: -1}_for_${now - misAt}ms")
            return false
        }
        return true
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

        /**
         * How long the muted copy waits for the headset route to engage.
         * Opening an A2DP/LE output measured >1 s on the Pixel 8a + Jabra
         * (v39 dropped at 0.3 s / 1.0 s - too early); 5 s covers slow opens
         * with margin.
         */
        private const val CONFIRM_GRACE_MS = 5_000L

        /** A confirmed copy rerouted away recovers or drops within this long. */
        private const val RECONFIRM_GRACE_MS = 3_000L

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
