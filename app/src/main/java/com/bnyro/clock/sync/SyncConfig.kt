package com.bnyro.clock.sync

/**
 * Hard-coded sync settings: this is a personal APK, so there is no in-app setup.
 * Contract: apps/api-example-com/docs/clock-sync-protocol.md.
 */
object SyncConfig {
    const val BASE_URL = "https://api.example.invalid/clock"

    /**
     * Low-privilege token that only unlocks the /clock routes (the build machine's secret store).
     * Committed deliberately; rotate it in the secret store + here if it leaks.
     */
    const val CLOCK_TOKEN = "***REDACTED***"
    const val TOKEN_HEADER = "x-clock-token"

    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 20_000

    /** Tombstones and settled occurrences are purged locally after this long. */
    const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000
}
