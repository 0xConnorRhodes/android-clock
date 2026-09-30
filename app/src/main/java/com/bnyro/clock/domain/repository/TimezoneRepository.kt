package com.bnyro.clock.domain.repository

import android.content.Context
import com.bnyro.clock.data.database.dao.SyncDao
import com.bnyro.clock.data.database.dao.TimeZonesDao
import com.bnyro.clock.domain.model.CountryTimezone
import com.bnyro.clock.domain.model.TimeZone
import com.bnyro.clock.sync.SyncClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.Calendar
import java.util.UUID

/**
 * World clocks. Local writes are stamped for sync (see [AlarmRepository]); removals are
 * tombstones and re-adding a removed zone revives its row (and uuid).
 */
class TimezoneRepository(
    private val timeZonesDao: TimeZonesDao,
    private val syncDao: SyncDao,
    private val onLocalChange: () -> Unit
) {
    suspend fun getTimezones(): List<TimeZone> =
        withContext(Dispatchers.IO) { timeZonesDao.getAll() }

    fun getTimezonesStream(): Flow<List<TimeZone>> = timeZonesDao.getAllStream()
    suspend fun replaceAll(vararg timeZone: TimeZone) = withContext(Dispatchers.IO) {
        val wanted = timeZone.associateBy { it.key }
        val existing = timeZonesDao.getAllIncludingDeleted().associateBy { it.key }
        val deviceId = SyncClock.load(syncDao)
        var changed = false
        for (row in existing.values) {
            if (!row.deleted && row.key !in wanted) {
                timeZonesDao.upsert(row.stamped(deviceId).copy(deleted = true))
                changed = true
            }
        }
        for (zone in wanted.values) {
            val row = existing[zone.key]
            if (row == null) {
                timeZonesDao.upsert(zone.copy(uuid = UUID.randomUUID().toString()).stamped(deviceId))
                changed = true
            } else if (row.deleted) {
                timeZonesDao.upsert(row.copy(deleted = false).stamped(deviceId))
                changed = true
            }
        }
        if (changed) onLocalChange()
    }

    suspend fun delete(timeZone: TimeZone) = withContext(Dispatchers.IO) {
        val row = timeZonesDao.findByKey(timeZone.key) ?: return@withContext
        timeZonesDao.upsert(row.stamped(SyncClock.load(syncDao)).copy(deleted = true))
        onLocalChange()
    }

    private fun TimeZone.stamped(deviceId: String) = copy(
        uuid = uuid.ifBlank { UUID.randomUUID().toString() },
        updatedAt = SyncClock.now(),
        dirty = true,
        originDevice = deviceId
    )

    /* ---- sync ---- */

    suspend fun findByUuid(uuid: String) = withContext(Dispatchers.IO) { timeZonesDao.findByUuid(uuid) }

    suspend fun getDirty() = withContext(Dispatchers.IO) { timeZonesDao.getDirty() }

    suspend fun markClean(uuid: String, updatedAt: Long) =
        withContext(Dispatchers.IO) { timeZonesDao.markClean(uuid, updatedAt) }

    suspend fun purgeTombstones(before: Long) =
        withContext(Dispatchers.IO) { timeZonesDao.purgeTombstones(before) }

    /**
     * Store a `worldclock` doc that won last-writer-wins. The local primary key is derived from
     * the zone names, so a remote doc for a zone that already has a row under another uuid
     * takes that row over.
     */
    suspend fun saveRemote(zone: TimeZone) = withContext(Dispatchers.IO) {
        timeZonesDao.findByUuid(zone.uuid)?.let { old ->
            if (old.key != zone.key) timeZonesDao.deleteByKey(old.key)
        }
        timeZonesDao.replace(zone.copy(dirty = false))
    }

    fun getTimezonesForCountries(context: Context): List<TimeZone> {
        val countryTimezones = getCountryTimezones(context)
        return getTimezonesForCountries(countryTimezones)
    }

    private fun getTimezonesForCountries(zoneIds: List<CountryTimezone>): List<TimeZone> {
        return zoneIds.map {
            val zoneKey = TimeZone.keyOf(it.zoneId, it.zoneName, it.countryName)
            TimeZone(zoneKey, it.zoneId, it.zoneName, it.countryName)
        }.sortedBy { it.zoneName }
    }

    private fun getCountryTimezones(context: Context): List<CountryTimezone> {
        val tzData =
            context.resources.assets.open("tz_data.json").bufferedReader()
                .use { it.readText() }

        val json = Json { ignoreUnknownKeys = true }
        return json.decodeFromString(tzData)
    }

}