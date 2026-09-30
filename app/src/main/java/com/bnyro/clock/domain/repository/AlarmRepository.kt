package com.bnyro.clock.domain.repository

import com.bnyro.clock.data.database.dao.AlarmsDao
import com.bnyro.clock.data.database.dao.SyncDao
import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.sync.SyncClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Every local write is stamped for sync here (updatedAt in server time, dirty, originDevice) and
 * deletes become tombstones, so the rest of the upstream code stays unaware of syncing.
 * [saveRemote] is the only path that writes without stamping (remote docs keep their stamp).
 */
class AlarmRepository(
    private val alarmsDao: AlarmsDao,
    private val syncDao: SyncDao,
    private val onLocalChange: () -> Unit
) {
    suspend fun addAlarm(alarm: Alarm) = withContext(Dispatchers.IO) {
        if (alarm.uuid.isBlank()) alarm.uuid = UUID.randomUUID().toString()
        stamp(alarm)
        alarmsDao.insert(alarm).also { onLocalChange() }
    }

    suspend fun getAlarms(): List<Alarm> = withContext(Dispatchers.IO) { alarmsDao.getAll() }
    fun getAlarmsStream(): Flow<List<Alarm>> = alarmsDao.getAllStream()

    suspend fun getAlarmById(id: Long): Alarm? =
        withContext(Dispatchers.IO) { alarmsDao.findById(id) }

    suspend fun deleteAlarm(alarm: Alarm) = withContext(Dispatchers.IO) {
        alarm.deleted = true
        stamp(alarm)
        alarmsDao.update(alarm)
        onLocalChange()
    }

    suspend fun updateAlarm(alarm: Alarm) = withContext(Dispatchers.IO) {
        stamp(alarm)
        alarmsDao.update(alarm)
        onLocalChange()
    }

    private suspend fun stamp(alarm: Alarm) {
        if (alarm.uuid.isBlank()) alarm.uuid = UUID.randomUUID().toString()
        alarm.updatedAt = SyncClock.now()
        alarm.dirty = true
        alarm.originDevice = SyncClock.load(syncDao)
    }

    /* ---- sync ---- */

    suspend fun findByUuid(uuid: String): Alarm? =
        withContext(Dispatchers.IO) { alarmsDao.findByUuid(uuid) }

    suspend fun getDirty(): List<Alarm> = withContext(Dispatchers.IO) { alarmsDao.getDirty() }

    suspend fun markClean(uuid: String, updatedAt: Long) =
        withContext(Dispatchers.IO) { alarmsDao.markClean(uuid, updatedAt) }

    suspend fun purgeTombstones(before: Long) =
        withContext(Dispatchers.IO) { alarmsDao.purgeTombstones(before) }

    /**
     * Store a doc that won last-writer-wins, keeping the local row id (PendingIntent request codes
     * hang off it). Returns the stored alarm.
     */
    suspend fun saveRemote(alarm: Alarm): Alarm = withContext(Dispatchers.IO) {
        val existing = alarmsDao.findByUuid(alarm.uuid)
        if (existing == null) {
            val id = alarmsDao.insert(alarm.copy(id = 0L, dirty = false))
            alarm.copy(id = id, dirty = false)
        } else {
            val stored = alarm.copy(id = existing.id, dirty = false)
            alarmsDao.update(stored)
            stored
        }
    }
}
