package com.bnyro.clock.data.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.bnyro.clock.domain.model.Alarm
import kotlinx.coroutines.flow.Flow

@Dao
interface AlarmsDao {
    // deleted = 1 rows are sync tombstones, invisible to the app
    @Query("SELECT * FROM alarms WHERE deleted = 0")
    suspend fun getAll(): List<Alarm>

    @Query("SELECT * FROM alarms WHERE deleted = 0 ORDER BY time ASC")
    fun getAllStream(): Flow<List<Alarm>>

    @Query("SELECT * FROM alarms WHERE id = :id AND deleted = 0")
    suspend fun findById(id: Long): Alarm?

    @Insert
    suspend fun insert(alarm: Alarm): Long

    @Update
    suspend fun update(alarm: Alarm)

    @Delete
    suspend fun delete(alarm: Alarm)

    /* ---- sync ---- */

    @Query("SELECT * FROM alarms WHERE uuid = :uuid")
    suspend fun findByUuid(uuid: String): Alarm?

    @Query("SELECT * FROM alarms WHERE dirty = 1")
    suspend fun getDirty(): List<Alarm>

    @Query("UPDATE alarms SET dirty = 0 WHERE uuid = :uuid AND updatedAt = :updatedAt")
    suspend fun markClean(uuid: String, updatedAt: Long)

    @Query("DELETE FROM alarms WHERE deleted = 1 AND dirty = 0 AND updatedAt < :before")
    suspend fun purgeTombstones(before: Long)
}
