package com.bnyro.clock.presentation.screens.timer.model

import android.app.Application
import android.content.Context
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import com.bnyro.clock.util.AudioDeviceHelper
import com.bnyro.clock.util.RingtoneHelper

class RingingToneModel(application: Application) : AndroidViewModel(application) {
    var sounds =
        RingtoneHelper().getAvailableSounds(application.applicationContext).toList()
            .sortedBy { it.first }
        private set
    private var currentlyPlayingRingtone: MediaPlayer? = null

    fun playRingingTone(context: Context, uri: Uri) {
        if (currentlyPlayingRingtone?.isPlaying == true) {
            stopRinging()
        }

        // previews always play on the phone speaker, never Bluetooth; the guarded
        // start keeps them muted until the speaker route is confirmed
        currentlyPlayingRingtone = AudioDeviceHelper.newSpeakerPlayer(context, uri)
        currentlyPlayingRingtone?.let { player ->
            player.setOnCompletionListener {
                it.release()
                if (currentlyPlayingRingtone === it) currentlyPlayingRingtone = null
            }
            AudioDeviceHelper.startOnSpeaker(context, player, "preview")
        }
    }

    fun stopRinging() {
        currentlyPlayingRingtone?.let { player ->
            runCatching { player.stop() }
            player.release()
        }
        currentlyPlayingRingtone = null
    }

    override fun onCleared() {
        stopRinging()
    }
}
