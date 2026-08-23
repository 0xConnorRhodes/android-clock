package com.bnyro.clock.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri

/**
 * Forces all sounds of the app (alarms, timers, ringtone previews) to the
 * phone's built-in speaker, bypassing any connected Bluetooth audio device.
 *
 * Implemented via the MediaPlayer preferred-device routing API: a preferred
 * device overrides the platform audio policy, which would otherwise often
 * route USAGE_ALARM audio to a connected Bluetooth (A2DP/LE) device.
 */
object AudioDeviceHelper {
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
     * connected Bluetooth (and wired) devices. Call before [MediaPlayer.start].
     *
     * @return whether routing to the speaker succeeded
     */
    fun routeToSpeaker(context: Context, player: MediaPlayer): Boolean {
        val speaker = findSpeaker(context) ?: return false
        return player.setPreferredDevice(speaker)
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
