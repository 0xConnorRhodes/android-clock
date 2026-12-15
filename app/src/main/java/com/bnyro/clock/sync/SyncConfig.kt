package com.bnyro.clock.sync

import android.content.Context
import com.bnyro.clock.util.Preferences

/**
 * Sync settings. The sync server's base URL and the API token are
 * entered once in Settings and read from device storage: no server
 * address and no credential is baked into the build, and sync stays
 * off until both are set.
 */
object SyncConfig {
    private var tokenStore: SyncTokenStore? = null

    /** Bind the device context once at app start (App.onCreate). */
    fun init(context: Context) {
        tokenStore = SyncTokenStore.create(context)
    }

    /** Base URL of the sync API from Settings; empty until it is set. */
    fun baseUrl(): String = Preferences.syncBaseUrl.trimEnd('/')

    /** Low-privilege token that only unlocks the /clock routes.
     *  Entered once in Settings, stored Keystore-encrypted on the
     *  device; empty until it is set. */
    fun token(): String = tokenStore?.load().orEmpty()

    const val TOKEN_HEADER = "x-clock-token"

    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 20_000

    /** Tombstones and settled occurrences are purged locally after this long. */
    const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000
}
