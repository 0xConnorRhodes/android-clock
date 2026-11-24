package com.bnyro.clock

import android.media.AudioDeviceInfo
import com.bnyro.clock.util.BluetoothRouting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure logic of the dual-output ringer: Bluetooth device-type selection
 * (A2DP / LE accepted, SCO excluded) and slider-percent-to-gain mapping.
 */
class BluetoothRoutingTest {

    @Test
    fun `a2dp and le audio outputs are acceptable`() {
        assertTrue(BluetoothRouting.isBluetoothOutput(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(BluetoothRouting.isBluetoothOutput(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertTrue(BluetoothRouting.isBluetoothOutput(AudioDeviceInfo.TYPE_BLE_SPEAKER))
    }

    @Test
    fun `bluetooth sco is excluded`() {
        // telephony profile: narrowband, needs communication mode
        assertFalse(BluetoothRouting.isBluetoothOutput(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
    }

    @Test
    fun `non-bluetooth outputs are not acceptable`() {
        assertFalse(BluetoothRouting.isBluetoothOutput(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertFalse(BluetoothRouting.isBluetoothOutput(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertFalse(BluetoothRouting.isBluetoothOutput(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertFalse(BluetoothRouting.isBluetoothOutput(AudioDeviceInfo.TYPE_UNKNOWN))
    }

    @Test
    fun `selection picks the first acceptable device and skips sco`() {
        val types = listOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET
        )
        assertEquals(2, BluetoothRouting.firstAcceptableIndex(types))
    }

    @Test
    fun `sco-only list selects nothing`() {
        assertEquals(
            -1,
            BluetoothRouting.firstAcceptableIndex(
                listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            )
        )
    }

    @Test
    fun `no acceptable device in speaker-only list`() {
        assertEquals(
            -1,
            BluetoothRouting.firstAcceptableIndex(
                listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET)
            )
        )
    }

    @Test
    fun `gain maps percent linearly with default 20 percent to 0_2`() {
        assertEquals(0.0f, BluetoothRouting.gainFromPercent(0))
        assertEquals(0.2f, BluetoothRouting.gainFromPercent(20))
        assertEquals(0.5f, BluetoothRouting.gainFromPercent(50))
        assertEquals(1.0f, BluetoothRouting.gainFromPercent(100))
    }

    @Test
    fun `gain clamps out-of-range percents`() {
        assertEquals(0.0f, BluetoothRouting.gainFromPercent(-5))
        assertEquals(1.0f, BluetoothRouting.gainFromPercent(150))
    }
}
