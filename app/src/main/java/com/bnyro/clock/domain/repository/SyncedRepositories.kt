package com.bnyro.clock.domain.repository

import com.bnyro.clock.data.database.dao.OccurrencesDao
import com.bnyro.clock.data.database.dao.PresetsDao
import com.bnyro.clock.data.database.dao.StopwatchDao
import com.bnyro.clock.data.database.dao.SyncDao
import com.bnyro.clock.data.database.dao.TimersDao
import com.bnyro.clock.domain.model.OccurrenceEntity
import com.bnyro.clock.domain.model.PresetEntity
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.TimerEntity
import com.bnyro.clock.sync.SyncClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.util.UUID

/*
 * Repositories for the state the fork persists for sync. Same contract as [AlarmRepository]:
 * `save*` methods are local writes (stamped + dirty + sync requested), `saveRemote` stores a doc
 * that won last-writer-wins as is.
 */

class TimerRepository(
    private val dao: TimersDao,
    private val syncDao: SyncDao,
    private val onLocalChange: () -> Unit
) {
    /** All rows including tombstones. */
    fun getAllStream(): Flow<List<TimerEntity>> = dao.getAllStream()

    suspend fun getAll() = withContext(Dispatchers.IO) { dao.getAll() }
    suspend fun getActive() = withContext(Dispatchers.IO) { dao.getActive() }
    suspend fun findByUuid(uuid: String) = withContext(Dispatchers.IO) { dao.findByUuid(uuid) }
    suspend fun findByLocalId(localId: Int) = withContext(Dispatchers.IO) { dao.findByLocalId(localId) }

    /**
     * Local write. [TimerEntity.updatedAt] must already be set by the caller (the service stamps
     * its in-memory object with the same value to recognise the echo from the DB stream).
     */
    suspend fun saveLocal(timer: TimerEntity) = withContext(Dispatchers.IO) {
        dao.upsert(timer.copy(dirty = true, originDevice = SyncClock.load(syncDao)))
        onLocalChange()
    }

    suspend fun saveRemote(timer: TimerEntity) = withContext(Dispatchers.IO) {
        // ringtone + vibrate are local-only: keep them across remote updates
        val existing = dao.findByUuid(timer.uuid)
        dao.upsert(
            timer.copy(
                localId = existing?.localId ?: timer.localId,
                ringtone = existing?.ringtone ?: timer.ringtone,
                vibrate = existing?.vibrate ?: timer.vibrate,
                dirty = false
            )
        )
    }

    suspend fun getDirty() = withContext(Dispatchers.IO) { dao.getDirty() }
    suspend fun markClean(uuid: String, updatedAt: Long) =
        withContext(Dispatchers.IO) { dao.markClean(uuid, updatedAt) }

    suspend fun purgeTombstones(before: Long) =
        withContext(Dispatchers.IO) { dao.purgeTombstones(before) }
}

class StopwatchRepository(
    private val dao: StopwatchDao,
    private val syncDao: SyncDao,
    private val onLocalChange: () -> Unit
) {
    fun stream(): Flow<List<StopwatchEntity>> = dao.getAllStream()
    suspend fun getAll(): List<StopwatchEntity> = withContext(Dispatchers.IO) { dao.getAll() }
    suspend fun findByUuid(id: String) = withContext(Dispatchers.IO) { dao.findByUuid(id) }

    /** Next list position so a newly created stopwatch appends below existing ones. */
    suspend fun nextSortOrder(): Int = withContext(Dispatchers.IO) {
        (dao.getAll().maxOfOrNull { it.sortOrder } ?: -1) + 1
    }

    /** Local write; the caller sets [StopwatchEntity.updatedAt] (see [TimerRepository.saveLocal]). */
    suspend fun saveLocal(stopwatch: StopwatchEntity) = withContext(Dispatchers.IO) {
        dao.upsert(stopwatch.copy(dirty = true, originDevice = SyncClock.load(syncDao)))
        onLocalChange()
    }

    suspend fun saveRemote(stopwatch: StopwatchEntity) =
        withContext(Dispatchers.IO) { dao.upsert(stopwatch.copy(dirty = false)) }

    suspend fun getDirty() = withContext(Dispatchers.IO) { dao.getDirty() }
    suspend fun markClean(id: String, updatedAt: Long) =
        withContext(Dispatchers.IO) { dao.markClean(id, updatedAt) }
}

class PresetRepository(
    private val dao: PresetsDao,
    private val syncDao: SyncDao,
    private val onLocalChange: () -> Unit
) {
    fun getActiveStream(): Flow<List<PresetEntity>> = dao.getActiveStream()
    suspend fun countAll() = withContext(Dispatchers.IO) { dao.countAll() }
    suspend fun findByUuid(uuid: String) = withContext(Dispatchers.IO) { dao.findByUuid(uuid) }

    suspend fun add(seconds: Int) = withContext(Dispatchers.IO) {
        val active = dao.getActive()
        if (active.any { it.seconds == seconds }) return@withContext
        val sortOrder = (active.maxOfOrNull { it.sortOrder } ?: -1) + 1
        saveLocal(PresetEntity(uuid = UUID.randomUUID().toString(), seconds = seconds, sortOrder = sortOrder))
    }

    suspend fun remove(uuid: String) = withContext(Dispatchers.IO) {
        val row = dao.findByUuid(uuid) ?: return@withContext
        saveLocal(row.copy(deleted = true))
    }

    private suspend fun saveLocal(preset: PresetEntity) {
        dao.upsert(
            preset.copy(
                updatedAt = SyncClock.now(),
                dirty = true,
                originDevice = SyncClock.load(syncDao)
            )
        )
        onLocalChange()
    }

    suspend fun saveRemote(preset: PresetEntity) =
        withContext(Dispatchers.IO) { dao.upsert(preset.copy(dirty = false)) }

    suspend fun getDirty() = withContext(Dispatchers.IO) { dao.getDirty() }
    suspend fun markClean(uuid: String, updatedAt: Long) =
        withContext(Dispatchers.IO) { dao.markClean(uuid, updatedAt) }

    suspend fun purgeTombstones(before: Long) =
        withContext(Dispatchers.IO) { dao.purgeTombstones(before) }
}

class OccurrenceRepository(
    private val dao: OccurrencesDao,
    private val syncDao: SyncDao,
    private val onLocalChange: () -> Unit
) {
    fun stream(id: String): Flow<OccurrenceEntity?> = dao.stream(id)
    suspend fun findById(id: String) = withContext(Dispatchers.IO) { dao.findById(id) }

    /** Snoozed occurrences that still owe a ring, keyed by alarm uuid. */
    suspend fun liveSnoozes(now: Long = System.currentTimeMillis()): Map<String, OccurrenceEntity> =
        withContext(Dispatchers.IO) {
            dao.liveSnoozes(now).associateBy { it.alarmId }
        }

    /** Record a local ring-state change of an alarm occurrence. Returns the stamp written. */
    suspend fun record(
        alarmUuid: String,
        at: Long,
        status: String,
        snoozeUntil: Long? = null
    ): Long = withContext(Dispatchers.IO) {
        val stamp = SyncClock.now()
        dao.upsert(
            OccurrenceEntity(
                id = OccurrenceEntity.idOf(alarmUuid, at),
                alarmId = alarmUuid,
                at = at,
                status = status,
                snoozeUntil = snoozeUntil,
                updatedAt = stamp,
                dirty = true,
                originDevice = SyncClock.load(syncDao)
            )
        )
        onLocalChange()
        stamp
    }

    suspend fun saveRemote(occurrence: OccurrenceEntity) =
        withContext(Dispatchers.IO) { dao.upsert(occurrence.copy(dirty = false)) }

    suspend fun getDirty() = withContext(Dispatchers.IO) { dao.getDirty() }
    suspend fun markClean(id: String, updatedAt: Long) =
        withContext(Dispatchers.IO) { dao.markClean(id, updatedAt) }

    suspend fun purgeOld(before: Long) = withContext(Dispatchers.IO) { dao.purgeOld(before) }
}
