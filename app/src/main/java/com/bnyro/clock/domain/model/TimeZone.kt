package com.bnyro.clock.domain.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "timeZones", indices = [Index(value = ["uuid"], unique = true)])
data class TimeZone(
    @PrimaryKey
    val key: String,
    val zoneId: String,
    val zoneName: String,
    val countryName: String = "",
    // sync bookkeeping (fork divergence, see sync/): synced as a `worldclock` doc
    val uuid: String = "",
    val sortOrder: Int = 0,
    val updatedAt: Long = 0,
    val deleted: Boolean = false,
    val dirty: Boolean = false,
    val originDevice: String = "",
) {
    override fun equals(other: Any?): Boolean {
        if (other is TimeZone) {
            return this.key == other.key
        }

        return super.equals(other)
    }

    override fun hashCode(): Int = key.hashCode()

    companion object {
        fun keyOf(zoneId: String, zoneName: String, countryName: String) =
            arrayOf(zoneId, zoneName, countryName).joinToString(",")
    }
}
