package com.bnyro.clock.data.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import com.bnyro.clock.domain.model.TimeZone
import kotlinx.coroutines.flow.Flow

@Dao
interface TimeZonesDao {
    // deleted = 1 rows are sync tombstones, invisible to the app
    @Query("SELECT * FROM timeZones WHERE deleted = 0")
    suspend fun getAll(): List<TimeZone>

    @Query("SELECT * FROM timeZones WHERE deleted = 0")
    fun getAllStream(): Flow<List<TimeZone>>

    @Insert
    suspend fun insertAll(vararg timeZone: TimeZone)

    @Delete
    suspend fun delete(timeZone: TimeZone)

    @Query("DELETE FROM timeZones")
    suspend fun clear()

    /* ---- sync ---- */

    @Query("SELECT * FROM timeZones")
    suspend fun getAllIncludingDeleted(): List<TimeZone>

    @Query("SELECT * FROM timeZones WHERE uuid = :uuid")
    suspend fun findByUuid(uuid: String): TimeZone?

    @Query("SELECT * FROM timeZones WHERE `key` = :key")
    suspend fun findByKey(key: String): TimeZone?

    @Upsert
    suspend fun upsert(timeZone: TimeZone)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun replace(timeZone: TimeZone)

    @Query("DELETE FROM timeZones WHERE `key` = :key")
    suspend fun deleteByKey(key: String)

    @Query("SELECT * FROM timeZones WHERE dirty = 1")
    suspend fun getDirty(): List<TimeZone>

    @Query("UPDATE timeZones SET dirty = 0 WHERE uuid = :uuid AND updatedAt = :updatedAt")
    suspend fun markClean(uuid: String, updatedAt: Long)

    @Query("DELETE FROM timeZones WHERE deleted = 1 AND dirty = 0 AND updatedAt < :before")
    suspend fun purgeTombstones(before: Long)
}
