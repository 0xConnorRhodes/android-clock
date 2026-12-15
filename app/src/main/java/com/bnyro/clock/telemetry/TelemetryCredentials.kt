package com.bnyro.clock.telemetry

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.bnyro.clock.data.KeystoreCipher
import com.bnyro.clock.data.SecretCipher

/** The scoped CouchDB credentials for telemetry, entered once in
 *  Settings. [password] is plaintext in memory only; at rest it is
 *  stored Keystore-encrypted (see [TelemetryCredentialsStore]); the
 *  url, database name, and username are stored as plain strings. */
data class TelemetryCredentials(
    val url: String,
    val username: String,
    val password: String,
    val database: String = "",
)

/** Once-only telemetry setup: the user enters the CouchDB URL,
 *  database name, username, and password once in Settings; they
 *  persist across updates (app-private SharedPreferences survive an
 *  in-place update). The password is stored Keystore-encrypted, never
 *  in plain text and never baked into the build; the database name is
 *  likewise user-entered, never a build constant. */
class TelemetryCredentialsStore(
    private val prefs: SharedPreferences,
    private val cipher: SecretCipher,
) {
    fun load(): TelemetryCredentials? {
        val url = prefs.getString(KEY_URL, null)?.trim().orEmpty()
        val db = prefs.getString(KEY_DATABASE, null)?.trim().orEmpty()
        val user = prefs.getString(KEY_USER, null)?.trim().orEmpty()
        val enc = prefs.getString(KEY_PASSWORD_ENC, null)
        val pass = enc?.let { runCatching { cipher.decrypt(it) }.getOrNull() }.orEmpty()
        if (url.isEmpty() || db.isEmpty() || user.isEmpty() || pass.isEmpty()) return null
        return TelemetryCredentials(url, user, pass, db)
    }

    fun save(credentials: TelemetryCredentials) {
        prefs.edit {
            putString(KEY_URL, credentials.url.trim())
            putString(KEY_DATABASE, credentials.database.trim())
            putString(KEY_USER, credentials.username.trim())
            putString(KEY_PASSWORD_ENC, cipher.encrypt(credentials.password))
        }
    }

    fun url(): String = prefs.getString(KEY_URL, null).orEmpty()
    fun database(): String = prefs.getString(KEY_DATABASE, null).orEmpty()
    fun username(): String = prefs.getString(KEY_USER, null).orEmpty()

    companion object {
        private const val PREFS_NAME = "telemetry_credentials"
        private const val KEY_URL = "couch_url"
        private const val KEY_DATABASE = "couch_database"
        private const val KEY_USER = "couch_user"
        private const val KEY_PASSWORD_ENC = "couch_password_enc"

        fun create(context: Context): TelemetryCredentialsStore =
            TelemetryCredentialsStore(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                KeystoreCipher(),
            )
    }
}
