package com.bnyro.clock.sync

import com.bnyro.clock.BuildConfig
import com.bnyro.clock.util.Preferences

/**
 * Sync settings. The sync server's base URL is entered once in Settings
 * and read from [Preferences]: no server address is baked into the build,
 * and sync stays off until a URL is set.
 */
object SyncConfig {
    /** Base URL of the sync API from Settings; empty until it is set. */
    fun baseUrl(): String = Preferences.syncBaseUrl.trimEnd('/')

    /** Low-privilege token that only unlocks the /clock routes
     *  (entered once in Settings, stored on the device). */
    const val CLOCK_TOKEN = "***REDACTED***"
    const val TOKEN_HEADER = "x-clock-token"

    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 20_000

    /** Tombstones and settled occurrences are purged locally after this long. */
    const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000
}
