package com.bnyro.clock.util

import android.media.AudioDeviceInfo

/**
 * Pure logic for the dual-output ringer (speaker + Bluetooth headset copy).
 * No android runtime calls here so the selection and gain rules stay unit
 * testable; [BluetoothRinger] applies them against real devices.
 *
 * Design (fork divergence, 2026-11-23): the speaker copy always plays at full
 * system alarm volume (player gain 1.0). When a Bluetooth audio device is
 * connected, a SECOND player plays the same sound to that headset at a
 * separate, slider-controlled gain so the headset copy stays quiet while the
 * speaker is loud enough for the room. One slider; no speaker gain setting.
 */
object BluetoothRouting {
    /**
     * Bluetooth output types the headset copy may be routed to. Classic A2DP
     * and the LE Audio profiles carry high-quality media; TYPE_BLUETOOTH_SCO
     * is deliberately EXCLUDED - it is the telephony profile (narrowband,
     * requires communication mode) and alarm audio must never land there.
     * TYPE_BLE_HEADSET / TYPE_BLE_SPEAKER constants exist since API 31; on
     * older APIs getDevices() simply never reports those types.
     */
    private val BLUETOOTH_OUTPUT_TYPES = intArrayOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER
    )

    fun isBluetoothOutput(type: Int): Boolean = BLUETOOTH_OUTPUT_TYPES.contains(type)

    /**
     * Index of the first device (by [types]) the headset copy may use, or -1.
     * SCO-only device lists yield -1 (treated as "no bluetooth output").
     */
    fun firstAcceptableIndex(types: List<Int>): Int =
        types.indexOfFirst { isBluetoothOutput(it) }

    /**
     * Slider percent (0..100) to MediaPlayer gain (0..1). Values outside the
     * range clamp, so a corrupt pref can never produce a wild gain.
     */
    fun gainFromPercent(percent: Int): Float = percent.coerceIn(0, 100) / 100f
}
