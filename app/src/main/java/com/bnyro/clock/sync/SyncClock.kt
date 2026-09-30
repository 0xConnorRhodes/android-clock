package com.bnyro.clock.sync

import com.bnyro.clock.data.database.dao.SyncDao
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Server-time clock + this phone's sync identity.
 *
 * [offsetMs] = serverTime - localTime, measured on every `/sync` round trip. Every `updatedAt`
 * this phone writes is `now()`, i.e. already in server time, so last-writer-wins compares like
 * with like. Measured instants (timer `endsAt`, stopwatch `startedAt`) are converted with
 * [toServer]/[toLocal] at the wire boundary; nominal wall-clock instants (alarm occurrence `at`,
 * `dismissedAt`, `snoozeUntil`) are not, because both sides derive them from the same local time.
 */
object SyncClock {
    @Volatile
    var offsetMs: Long = 0L

    @Volatile
    private var cachedDeviceId: String? = null
    private val mutex = Mutex()

    fun now(): Long = System.currentTimeMillis() + offsetMs

    fun toServer(localMs: Long): Long = localMs + offsetMs

    fun toLocal(serverMs: Long): Long = serverMs - offsetMs

    /** The cached device id, or "" until [load] ran once (only possible right after a cold start). */
    val deviceIdOrEmpty: String get() = cachedDeviceId.orEmpty()

    /** Load (or create on first run) the device id and the last measured offset. */
    suspend fun load(dao: SyncDao): String {
        cachedDeviceId?.let { return it }
        return mutex.withLock {
            cachedDeviceId?.let { return@withLock it }
            val state = dao.getState()
            val id = state?.deviceId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
            if (state == null || state.deviceId != id) {
                dao.upsertState((state ?: SyncState()).copy(deviceId = id))
            }
            offsetMs = state?.offsetMs ?: 0L
            cachedDeviceId = id
            id
        }
    }
}
