package com.bnyro.clock.sync

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bnyro.clock.util.Preferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SyncConfigTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Preferences.init(context)
        Preferences.edit { remove(Preferences.syncBaseUrlKey) }
    }

    @Test
    fun `sync is off until a server URL is set`() {
        assertEquals("", SyncConfig.baseUrl())
        val e = assertThrows(IOException::class.java) { SyncApi.sync(JSONObject()) }
        assertEquals("sync server URL is not set in Settings", e.message)
    }

    @Test
    fun `baseUrl returns the Settings value without a trailing slash`() {
        Preferences.edit {
            putString(Preferences.syncBaseUrlKey, "https://sync.example.invalid/clock/")
        }
        assertEquals("https://sync.example.invalid/clock", SyncConfig.baseUrl())
    }
}
