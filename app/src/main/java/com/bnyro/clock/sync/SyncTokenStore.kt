package com.bnyro.clock.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.bnyro.clock.data.KeystoreCipher
import com.bnyro.clock.data.SecretCipher

/** The low-privilege sync API token, entered once in Settings.
 *  [load] returns plaintext in memory only; at rest the token is
 *  stored Keystore-encrypted (the same pattern as the telemetry
 *  credentials), so it survives app updates and is never
 *  baked into the build. The prefs live in device-protected storage
 *  like the rest of the sync state, so a periodic sync can
 *  authenticate before first unlock. */
class SyncTokenStore(
    private val prefs: SharedPreferences,
    private val cipher: SecretCipher,
) {
    fun save(token: String) {
        prefs.edit { putString(KEY_TOKEN_ENC, cipher.encrypt(token.trim())) }
    }

    /** The stored token, or "" when none is set (or the device cannot
     *  decrypt right now, e.g. in JVM tests without a keystore). */
    fun load(): String {
        val enc = prefs.getString(KEY_TOKEN_ENC, null) ?: return ""
        return runCatching { cipher.decrypt(enc) }.getOrNull().orEmpty()
    }

    companion object {
        private const val PREFS_NAME = "sync_credentials"
        private const val KEY_TOKEN_ENC = "sync_token_enc"

        fun create(context: Context): SyncTokenStore =
            SyncTokenStore(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                KeystoreCipher(keyAlias = "clock_sync_key"),
            )
    }
}
