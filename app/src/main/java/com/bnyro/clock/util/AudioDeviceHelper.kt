package com.bnyro.clock.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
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

    /**
     * Find the built-in speaker output device, if one is available.
     */
    private fun findSpeaker(context: Context): AudioDeviceInfo? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    /**
     * Route the output of [player] to the built-in speaker, bypassing
     * connected Bluetooth (and wired/USB) devices. Call before [MediaPlayer.start].
     *
     * [MediaPlayer.setPreferredDevice] is only a request: the platform can
     * ignore it or re-route later (e.g. headphones connecting or reconnecting
     * mid-ring). A routing listener therefore re-asserts the speaker whenever
     * the player lands anywhere else, and reports the leak via telemetry.
     *
     * @return whether routing to the speaker succeeded
     */
    fun routeToSpeaker(context: Context, player: MediaPlayer): Boolean {
        val speaker = findSpeaker(context) ?: run {
            Log.w(TAG, "no builtin speaker; falling back to default routing")
            return false
        }
        val requested = player.setPreferredDevice(speaker)
        Log.d(TAG, "speaker routing requested=$requested")
        player.addOnRoutingChangedListener({ router ->
            val routed = router.routedDevice
            if (routed != null && routed.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                Log.w(TAG, "rerouted to device type ${routed.type}; re-pinning speaker")
                Telemetry.event("speaker_reroute", mapOf("deviceType" to routed.type))
                router.setPreferredDevice(speaker)
            }
        }, null)
        return requested
    }

    /**
     * Create a prepared [MediaPlayer] for [uri] that only plays on the
     * built-in speaker. The caller is responsible for starting/releasing it.
     * Returns null if the sound could not be loaded.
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
                routeToSpeaker(context, this)
            }
        } catch (e: Exception) {
            null
        }
    }
}
