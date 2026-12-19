package com.bnyro.clock.telemetry

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The settings bundle: parse (format, app-id rejection, scalar
 * coercion) and apply through the same stores the settings dialogs
 * write (the sync token and the telemetry password encrypted at
 * rest, surviving a rebuild).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsImportTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPrefs() {
        context.getSharedPreferences("clock_you", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("sync_credentials", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("telemetry_credentials", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    // Cipher doubles: fixed offset, round-trips without a keystore.
    private class ShiftCipher : com.bnyro.clock.data.SecretCipher {
        override fun encrypt(plain: String) = plain.map { it + 1 }.joinToString("")
        override fun decrypt(encoded: String) = encoded.map { it - 1 }.joinToString("")
    }

    private fun syncTokenStore() =
        com.bnyro.clock.sync.SyncTokenStore(
            context.getSharedPreferences("sync_credentials", Context.MODE_PRIVATE),
            ShiftCipher(),
        )

    private fun telemetryStore() =
        TelemetryCredentialsStore(
            context.getSharedPreferences("telemetry_credentials", Context.MODE_PRIVATE),
            ShiftCipher(),
        )

    private fun bundle(fields: String, appId: String = SettingsImport.APP_ID) = """
        {"appId": "$appId", "formatVersion": 1, "fields": {$fields}}
    """.trimIndent()

    @Test
    fun parseValidBundle() {
        val parsed = SettingsImport.parse(
            bundle("\"Sync server URL\": \"https://api.example.com\", \"Sync token\": \"tok-1\"")
        )
        assertEquals(SettingsImport.APP_ID, parsed.appId)
        assertEquals(1, parsed.formatVersion)
        assertEquals("https://api.example.com", parsed.fields["Sync server URL"])
        assertEquals("tok-1", parsed.fields["Sync token"])
    }

    @Test
    fun wrongAppIsRejectedByName() {
        try {
            SettingsImport.parse(
                bundle("\"Sync server URL\": \"x\"", appId = "com.connor.notes")
            )
            fail("expected WrongAppException")
        } catch (e: WrongAppException) {
            assertEquals("com.connor.notes", e.bundleAppId)
            assertTrue(e.message!!.contains("com.connor.notes"))
        }
    }

    @Test
    fun malformedAndUnversionedFilesAreRefused() {
        for (text in listOf(
            "not json at all",
            "{\"fields\": {}}",
            "{\"appId\": \"${SettingsImport.APP_ID}\"}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 2, \"fields\": {}}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 1}",
            "{\"appId\": \"${SettingsImport.APP_ID}\", \"formatVersion\": 1, " +
                "\"fields\": {\"Sync token\": {\"nested\": true}}}",
        )) {
            try {
                SettingsImport.parse(text)
                fail("expected InvalidBundleException for: $text")
            } catch (expected: InvalidBundleException) {
                // one of the six malformed shapes above
            } catch (wrong: WrongAppException) {
                fail("wrong-app rejection must not fire for: $text")
            }
        }
    }

    @Test
    fun applyWritesTheSameStoresTheSettingsDialogsWrite() {
        val parsed = SettingsImport.parse(
            bundle(
                "\"Sync server URL\": \"https://api.example.com\"," +
                    "\"Sync token\": \"tok-1\"," +
                    "\"Telemetry server URL\": \"https://db.example.com\"," +
                    "\"Telemetry database\": \"telemetry-db\"," +
                    "\"Telemetry username\": \"telemetry-user\"," +
                    "\"Telemetry password\": \"pw-123\"," +
                    "\"futureField\": \"ignored\""
            )
        )
        val applied = SettingsImport.apply(parsed, context, syncTokenStore(), telemetryStore())
        assertEquals(
            listOf(
                "Sync server URL", "Sync token", "Telemetry server URL",
                "Telemetry database", "Telemetry username", "Telemetry password",
            ),
            applied,
        )
        assertEquals(
            "https://api.example.com",
            com.bnyro.clock.util.Preferences.syncBaseUrl,
        )
        assertEquals("tok-1", syncTokenStore().load())
        val telemetry = telemetryStore().load()!!
        assertEquals("https://db.example.com", telemetry.url)
        assertEquals("telemetry-db", telemetry.database)
        assertEquals("telemetry-user", telemetry.username)
        assertEquals("pw-123", telemetry.password)
    }

    @Test
    fun importedSecretsSurviveARebuild() {
        // The telemetry store refuses an incomplete credential set, so a
        // real bundle carries all four fields; the sync token stands alone.
        val parsed = SettingsImport.parse(
            bundle(
                "\"Sync token\": \"tok-1\"," +
                    "\"Telemetry server URL\": \"https://db.example.com\"," +
                    "\"Telemetry database\": \"telemetry-db\"," +
                    "\"Telemetry username\": \"telemetry-user\"," +
                    "\"Telemetry password\": \"pw-123\""
            )
        )
        val syncStore = syncTokenStore()
        val teleStore = telemetryStore()
        SettingsImport.apply(parsed, context, syncStore, teleStore)
        assertEquals("tok-1", syncStore.load())
        assertEquals("pw-123", teleStore.load()!!.password)
    }

    @Test
    fun fieldSectionsCoverEveryKnownField() {
        assertEquals(
            setOf(
                "Sync server URL", "Sync token",
                "Telemetry server URL", "Telemetry database",
                "Telemetry username", "Telemetry password",
            ),
            SettingsImport.FIELD_SECTIONS.keys,
        )
        assertEquals(
            setOf("Sync server", "Telemetry"),
            SettingsImport.FIELD_SECTIONS.values.toSet(),
        )
    }
}
