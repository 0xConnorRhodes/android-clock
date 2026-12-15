package com.bnyro.clock.telemetry

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bnyro.clock.data.PlainCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TelemetryCredentialsStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `credentials round-trip and the password is not stored in plain text`() {
        val prefs = context.getSharedPreferences("telemetry_credentials_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = TelemetryCredentialsStore(prefs, PlainCipher())
        assertNull(store.load())
        store.save(
            TelemetryCredentials("https://db.example.invalid", "clock", "s3cret-value", "telemetry-example")
        )
        assertEquals(
            TelemetryCredentials("https://db.example.invalid", "clock", "s3cret-value", "telemetry-example"),
            store.load(),
        )
        val raw = prefs.all.values.joinToString(" ")
        assert(!raw.contains("s3cret-value")) { "password leaked into plain prefs" }
    }

    @Test
    fun `a record without a database name is incomplete`() {
        val prefs = context.getSharedPreferences("telemetry_db_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = TelemetryCredentialsStore(prefs, PlainCipher())
        store.save(TelemetryCredentials("https://db.example.invalid", "clock", "s3cret-value"))
        assertNull(store.load())
    }
}
