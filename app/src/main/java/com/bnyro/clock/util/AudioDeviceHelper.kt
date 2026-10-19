package com.bnyro.clock.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bnyro.clock.telemetry.Telemetry

/**
 * Forces all sounds of the app (alarms, timers, ringtone previews) to the
 * phone's built-in speaker, bypassing any connected Bluetooth/USB/wired
 * audio device.
 *
 * Implemented via the MediaPlayer preferred-device routing API: a preferred
 * device overrides the platform audio policy, which would otherwise often
 * route USAGE_ALARM audio to connected Bluetooth (A2DP/LE) or USB devices.
 */
object AudioDeviceHelper {
    private const val TAG = "AudioDeviceHelper"

    /** How often the start guard polls the player's actual routing. */
    private const val GUARD_POLL_MS = 50L

    /** The start guard gives up on confirming the route after this long. */
    private const val GUARD_TIMEOUT_MS = 3_000L

    /**
     * Find the built-in speaker output device, if one is available.
     */
    private fun findSpeaker(context: Context): AudioDeviceInfo? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    /**
     * Pin [player] to the built-in speaker and re-assert the pin whenever the
     * platform re-routes it elsewhere mid-play (headphones (re)connecting
     * clobbers explicit routing on some devices). Reports leaks via telemetry.
     */
    private fun pinToSpeaker(context: Context, player: MediaPlayer, source: String): Boolean {
        val speaker = findSpeaker(context) ?: run {
            Log.w(TAG, "no builtin speaker; falling back to default routing")
            return false
        }
        val requested = runCatching { player.setPreferredDevice(speaker) }.getOrDefault(false)
        if (!requested) {
            Telemetry.event("speaker_pin_rejected", mapOf("source" to source))
        }
        runCatching {
            player.addOnRoutingChangedListener({ router ->
                val routed = router.routedDevice
                if (routed != null && routed.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    Log.w(TAG, "rerouted to device type ${routed.type}; re-pinning speaker")
                    Telemetry.event("speaker_reroute", mapOf("source" to source, "deviceType" to routed.type))
                    router.setPreferredDevice(speaker)
                }
            }, null)
        }
        return requested
    }

    /**
     * Route the output of [player] to the built-in speaker, bypassing
     * connected Bluetooth (and wired/USB) devices. Call before
     * [MediaPlayer.start].
     *
     * [MediaPlayer.setPreferredDevice] is only a request: the platform can
     * ignore it or re-route later. Prefer [startOnSpeaker], which additionally
     * keeps the player muted until the routing is confirmed on the speaker.
     *
     * @return whether routing to the speaker succeeded
     */
    fun routeToSpeaker(context: Context, player: MediaPlayer): Boolean =
        pinToSpeaker(context, player, "manual")

    /**
     * Pin [player] to the built-in speaker, start it **muted**, and only make
     * it audible once the player reports it is actually routed to the speaker
     * (short volume ramp to avoid a click).
     *
     * Why: with headphones connected, the platform sometimes routes even
     * USAGE_ALARM audio to them for the first fraction of a second before the
     * preferred device takes effect - a painful blast at alarm volume. The
     * mid-play re-route listener alone bounded that leak to ~0.4 s; this guard
     * bounds it to zero frames. While the player is mis-routed the guard keeps
     * re-asserting the speaker pin; if the platform still refuses after
     * [GUARD_TIMEOUT_MS] the player stays muted (never the headphones) and the
     * ring watchdog's periodic player rebuild retries.
     *
     * @param source telemetry tag ("timer" / "alarm" / "preview")
     * @param onAudible invoked at most once, on the main thread, when the
     *   player may be made audible (route confirmed on the speaker, or no
     *   speaker device exists, or the route could not be determined within
     *   [GUARD_TIMEOUT_MS] and the pin is trusted). Callers that run their
     *   own volume ramp pass this and take over volume control themselves
     *   (no built-in ramp is applied then).
     */
    fun startOnSpeaker(
        context: Context,
        player: MediaPlayer,
        source: String,
        onAudible: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val startedAt = SystemClock.elapsedRealtime()
        var finished = false

        if (findSpeaker(appContext) == null) {
            Telemetry.event("speaker_guard", mapOf("source" to source, "outcome" to "no_speaker"))
            player.start()
            if (onAudible != null) onAudible() else rampUp(handler, player)
            return
        }

        pinToSpeaker(appContext, player, source)
        player.setVolume(0f, 0f)
        player.start()

        val poll = object : Runnable {
            var deadTicks = 0

            override fun run() {
                if (finished) return
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val playing = runCatching { player.isPlaying }.getOrDefault(false)
                if (!playing) {
                    // not started yet, or already stopped/released by the owner
                    if (++deadTicks > 10 || elapsed >= GUARD_TIMEOUT_MS) return
                    handler.postDelayed(this, GUARD_POLL_MS)
                    return
                }
                deadTicks = 0
                val routed = runCatching { player.routedDevice }.getOrNull()
                when {
                    routed?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> {
                        finished = true
                        Telemetry.event(
                            "speaker_guard",
                            mapOf("source" to source, "outcome" to "speaker", "delayMs" to elapsed)
                        )
                        if (onAudible != null) onAudible() else rampUp(handler, player)
                    }

                    routed == null && elapsed >= GUARD_TIMEOUT_MS -> {
                        // routing never reported anything; trust the pin rather than stay silent
                        finished = true
                        Telemetry.event(
                            "speaker_guard",
                            mapOf("source" to source, "outcome" to "unconfirmed", "delayMs" to elapsed)
                        )
                        if (onAudible != null) onAudible() else rampUp(handler, player)
                    }

                    routed != null && elapsed >= GUARD_TIMEOUT_MS -> {
                        // platform insists on another device: keep it muted, never the
                        // headphones; the ring watchdog rebuilds the player and retries
                        finished = true
                        Telemetry.event(
                            "speaker_guard",
                            mapOf(
                                "source" to source,
                                "outcome" to "stuck_off_speaker",
                                "deviceType" to routed.type
                            )
                        )
                    }

                    else -> {
                        // mis-routed but time left: re-assert the pin, stay muted
                        findSpeaker(appContext)?.let { speaker ->
                            runCatching { player.setPreferredDevice(speaker) }
                        }
                        handler.postDelayed(this, GUARD_POLL_MS)
                    }
                }
            }
        }
        handler.postDelayed(poll, GUARD_POLL_MS)
    }

    /** Short volume ramp so the unmute doesn't click. */
    private fun rampUp(handler: Handler, player: MediaPlayer) {
        var step = 0
        val steps = floatArrayOf(0.25f, 0.5f, 0.75f, 1f)
        val ramp = object : Runnable {
            override fun run() {
                // a released player ends the ramp quietly
                runCatching { player.setVolume(steps[step], steps[step]) }
                step++
                if (step < steps.size) handler.postDelayed(this, 40L)
            }
        }
        ramp.run()
    }

    /**
     * Create a prepared, speaker-pinned [MediaPlayer] for [uri]. The caller
     * must start it (via [startOnSpeaker]) and release it. Returns null if
     * the sound could not be loaded.
     */
    fun newSpeakerPlayer(context: Context, uri: Uri): MediaPlayer? {
        return try {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(context, uri)
                prepare()
            }
        } catch (e: Exception) {
            null
        }
    }
}
