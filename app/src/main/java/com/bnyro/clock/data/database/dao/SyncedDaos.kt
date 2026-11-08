package com.bnyro.clock.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import com.bnyro.clock.domain.model.OccurrenceEntity
import com.bnyro.clock.domain.model.PresetEntity
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.TimerEntity
import com.bnyro.clock.sync.SyncAck
import com.bnyro.clock.sync.SyncState
import kotlinx.coroutines.flow.Flow

@Dao
interface TimersDao {
    /** All rows including tombstones: [TimerService] needs tombstones to learn about remote stops. */
    @Query("SELECT * FROM timers")
    fun getAllStream(): Flow<List<TimerEntity>>

    @Query("SELECT * FROM timers")
    suspend fun getAll(): List<TimerEntity>

    @Query("SELECT * FROM timers WHERE deleted = 0")
    suspend fun getActive(): List<TimerEntity>

    @Query("SELECT * FROM timers WHERE uuid = :uuid")
    suspend fun findByUuid(uuid: String): TimerEntity?

    @Query("SELECT * FROM timers WHERE localId = :localId AND deleted = 0")
    suspend fun findByLocalId(localId: Int): TimerEntity?

    @Upsert
    suspend fun upsert(timer: TimerEntity)

    @Query("SELECT * FROM timers WHERE dirty = 1")
    suspend fun getDirty(): List<TimerEntity>

    @Query("UPDATE timers SET dirty = 0 WHERE uuid = :uuid AND updatedAt = :updatedAt")
    suspend fun markClean(uuid: String, updatedAt: Long)

    @Query("DELETE FROM timers WHERE deleted = 1 AND dirty = 0 AND updatedAt < :before")
    suspend fun purgeTombstones(before: Long)
}

@Dao
interface StopwatchDao {
    /** All live rows (no tombstones): UI + [StopwatchService] project these. */
    @Query("SELECT * FROM stopwatch WHERE deleted = 0 ORDER BY sortOrder ASC, id ASC")
    suspend fun getAll(): List<StopwatchEntity>

    @Query("SELECT * FROM stopwatch WHERE deleted = 0 ORDER BY sortOrder ASC, id ASC")
    fun getAllStream(): Flow<List<StopwatchEntity>>

    @Query("SELECT * FROM stopwatch WHERE id = :id AND deleted = 0")
    suspend fun findByUuid(id: String): StopwatchEntity?

    @Upsert
    suspend fun upsert(stopwatch: StopwatchEntity)

    @Query("SELECT * FROM stopwatch WHERE dirty = 1")
    suspend fun getDirty(): List<StopwatchEntity>

    @Query("UPDATE stopwatch SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt")
    suspend fun markClean(id: String, updatedAt: Long)
}

@Dao
interface PresetsDao {
    @Query("SELECT * FROM presets WHERE deleted = 0 ORDER BY sortOrder ASC, seconds ASC")
    fun getActiveStream(): Flow<List<PresetEntity>>

    @Query("SELECT * FROM presets WHERE deleted = 0 ORDER BY sortOrder ASC, seconds ASC")
    suspend fun getActive(): List<PresetEntity>

    @Query("SELECT COUNT(*) FROM presets")
    suspend fun countAll(): Int

    @Query("SELECT * FROM presets WHERE uuid = :uuid")
    suspend fun findByUuid(uuid: String): PresetEntity?

    @Upsert
    suspend fun upsert(preset: PresetEntity)

    @Query("SELECT * FROM presets WHERE dirty = 1")
    suspend fun getDirty(): List<PresetEntity>

    @Query("UPDATE presets SET dirty = 0 WHERE uuid = :uuid AND updatedAt = :updatedAt")
    suspend fun markClean(uuid: String, updatedAt: Long)

    @Query("DELETE FROM presets WHERE deleted = 1 AND dirty = 0 AND updatedAt < :before")
    suspend fun purgeTombstones(before: Long)
}

@Dao
interface OccurrencesDao {
    @Query("SELECT * FROM occurrences WHERE id = :id")
    suspend fun findById(id: String): OccurrenceEntity?

    /** Snoozed occurrences whose ring instant is still in the future (alarm uuid = substring before the first dot). */
    @Query("SELECT * FROM occurrences WHERE status = 'snoozed' AND snoozeUntil > :now AND deleted = 0")
    suspend fun liveSnoozes(now: Long): List<OccurrenceEntity>

    @Query("SELECT * FROM occurrences WHERE id = :id")
    fun stream(id: String): Flow<OccurrenceEntity?>

    @Upsert
    suspend fun upsert(occurrence: OccurrenceEntity)

    @Query("SELECT * FROM occurrences WHERE dirty = 1")
    suspend fun getDirty(): List<OccurrenceEntity>

    @Query("UPDATE occurrences SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt")
    suspend fun markClean(id: String, updatedAt: Long)

    /** Occurrences are history, not tombstoned: drop settled ones after the retention window. */
    @Query("DELETE FROM occurrences WHERE dirty = 0 AND updatedAt < :before")
    suspend fun purgeOld(before: Long)
}

@Dao
interface SyncDao {
    @Query("SELECT * FROM sync_state WHERE id = 0")
    suspend fun getState(): SyncState?

    @Query("SELECT * FROM sync_state WHERE id = 0")
    fun stateStream(): Flow<SyncState?>

    @Upsert
    suspend fun upsertState(state: SyncState)

    @Query("SELECT * FROM sync_acks")
    suspend fun getAcks(): List<SyncAck>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addAck(ack: SyncAck)

    @Query("DELETE FROM sync_acks WHERE type = :type AND id = :id AND updatedAt = :updatedAt")
    suspend fun removeAck(type: String, id: String, updatedAt: Long)
}
