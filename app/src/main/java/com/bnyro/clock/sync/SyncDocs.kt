package com.bnyro.clock.sync

import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.domain.model.OccurrenceEntity
import com.bnyro.clock.domain.model.PresetEntity
import com.bnyro.clock.domain.model.RepeatAnchor
import com.bnyro.clock.domain.model.RepeatUnit
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.TimeZone
import com.bnyro.clock.domain.model.TimerEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Room rows <-> wire docs (apps/api-example-com/docs/clock-sync-protocol.md).
 * Measured instants (timer `endsAt`, stopwatch `startedAt`) are converted between local and
 * server time here; see [SyncClock] for why nominal instants are not.
 */
object SyncDocs {
    const val ALARM = "alarm"
    const val TIMER = "timer"
    const val STOPWATCH = "stopwatch"
    const val PRESET = "preset"
    const val WORLDCLOCK = "worldclock"
    const val OCCURRENCE = "occurrence"

    /** Apply order: occurrences need their alarm. */
    val TYPE_ORDER = listOf(ALARM, WORLDCLOCK, PRESET, TIMER, STOPWATCH, OCCURRENCE)

    data class Meta(val type: String, val id: String, val updatedAt: Long, val deleted: Boolean, val origin: String)

    fun meta(doc: JSONObject) = Meta(
        type = doc.optString("type"),
        id = doc.optString("id"),
        updatedAt = doc.optLong("updatedAt", 0L),
        deleted = doc.optBoolean("deleted", false),
        origin = doc.optString("originDevice")
    )

    /** Contract LWW: newer stamp wins, ties go to the larger originDevice. */
    fun incomingWins(incoming: Meta, localUpdatedAt: Long, localOrigin: String): Boolean =
        incoming.updatedAt > localUpdatedAt ||
            (incoming.updatedAt == localUpdatedAt && incoming.origin > localOrigin)

    private fun base(type: String, id: String, updatedAt: Long, deleted: Boolean, origin: String, deviceId: String) =
        JSONObject()
            .put("type", type)
            .put("id", id)
            .put("updatedAt", updatedAt)
            .put("deleted", deleted)
            .put("originDevice", origin.ifBlank { deviceId })

    private fun JSONObject.putNullable(key: String, value: Any?): JSONObject =
        put(key, value ?: JSONObject.NULL)

    private fun JSONObject.longOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

    private fun JSONObject.intOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key)

    private fun JSONObject.stringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key)

    private fun JSONArray?.toIntList(): List<Int>? =
        this?.let { array -> (0 until array.length()).map { array.optInt(it) } }

    private fun JSONArray?.toLongList(): List<Long>? =
        this?.let { array -> (0 until array.length()).map { array.optLong(it) } }

    /* ---------------- alarm ---------------- */

    fun alarmToDoc(alarm: Alarm, deviceId: String): JSONObject =
        base(ALARM, alarm.uuid, alarm.updatedAt, alarm.deleted, alarm.originDevice, deviceId)
            .put("time", alarm.time)
            .putNullable("label", alarm.label)
            .put("enabled", alarm.enabled)
            .put("days", JSONArray(alarm.days))
            .put("vibrate", alarm.vibrate)
            .putNullable("soundName", alarm.soundName)
            .putNullable("soundUri", alarm.soundUri)
            .put("snoozeEnabled", alarm.snoozeEnabled)
            .put("snoozeMinutes", alarm.snoozeMinutes)
            .put("soundEnabled", alarm.soundEnabled)
            .put("vibrationPattern", JSONArray(alarm.vibrationPattern))
            .put("vibrationPatternName", alarm.vibrationPatternName)
            .putNullable("dismissedAt", alarm.dismissedAt)
            .put("startDate", alarm.startDate)
            .put("repeatInterval", alarm.repeatInterval)
            .put("repeatUnit", alarm.repeatUnit.name)
            .put("repeatAnchor", alarm.repeatAnchor.name)
            .putNullable("repeatDuration", alarm.repeatDuration)
            .put("repeatDurationUnit", alarm.repeatDurationUnit.name)
            .putNullable("endDate", alarm.endDate)
            .putNullable("endOccurrences", alarm.endOccurrences)
            .put("advanced", alarm.advanced)

    /** A remote alarm doc as a row; fields the doc lacks keep [existing]'s (or default) values. */
    fun alarmFromDoc(doc: JSONObject, existing: Alarm?): Alarm {
        val m = meta(doc)
        val base = existing ?: Alarm(time = 0L)
        fun <T : Enum<T>> enumOr(key: String, fallback: T, parse: (String) -> T): T =
            doc.stringOrNull(key)?.let { runCatching { parse(it) }.getOrNull() } ?: fallback
        return base.copy(
            id = existing?.id ?: 0L,
            time = doc.longOrNull("time") ?: base.time,
            label = if (doc.has("label")) doc.stringOrNull("label") else base.label,
            enabled = if (doc.has("enabled")) doc.optBoolean("enabled") else base.enabled,
            days = doc.optJSONArray("days").toIntList() ?: base.days,
            vibrate = if (doc.has("vibrate")) doc.optBoolean("vibrate") else base.vibrate,
            soundName = if (doc.has("soundName")) doc.stringOrNull("soundName") else base.soundName,
            soundUri = if (doc.has("soundUri")) doc.stringOrNull("soundUri") else base.soundUri,
            snoozeEnabled = if (doc.has("snoozeEnabled")) doc.optBoolean("snoozeEnabled") else base.snoozeEnabled,
            snoozeMinutes = doc.intOrNull("snoozeMinutes") ?: base.snoozeMinutes,
            soundEnabled = if (doc.has("soundEnabled")) doc.optBoolean("soundEnabled") else base.soundEnabled,
            vibrationPattern = doc.optJSONArray("vibrationPattern").toIntList() ?: base.vibrationPattern,
            vibrationPatternName = doc.stringOrNull("vibrationPatternName") ?: base.vibrationPatternName,
            dismissedAt = if (doc.has("dismissedAt")) doc.longOrNull("dismissedAt") else base.dismissedAt,
            startDate = doc.longOrNull("startDate") ?: base.startDate,
            repeatInterval = doc.intOrNull("repeatInterval") ?: base.repeatInterval,
            repeatUnit = enumOr("repeatUnit", base.repeatUnit) { RepeatUnit.valueOf(it) },
            repeatAnchor = enumOr("repeatAnchor", base.repeatAnchor) { RepeatAnchor.valueOf(it) },
            repeatDuration = if (doc.has("repeatDuration")) doc.intOrNull("repeatDuration") else base.repeatDuration,
            repeatDurationUnit = enumOr("repeatDurationUnit", base.repeatDurationUnit) { RepeatUnit.valueOf(it) },
            endDate = if (doc.has("endDate")) doc.longOrNull("endDate") else base.endDate,
            endOccurrences = if (doc.has("endOccurrences")) doc.intOrNull("endOccurrences") else base.endOccurrences,
            advanced = if (doc.has("advanced")) doc.optBoolean("advanced") else base.advanced,
            uuid = m.id,
            updatedAt = m.updatedAt,
            deleted = m.deleted,
            dirty = false,
            originDevice = m.origin
        )
    }

    /* ---------------- timer ---------------- */

    fun timerToDoc(timer: TimerEntity, deviceId: String): JSONObject =
        base(TIMER, timer.uuid, timer.updatedAt, timer.deleted, timer.originDevice, deviceId)
            .putNullable("label", timer.label)
            .put("durationMs", timer.durationMs)
            .put("state", timer.state)
            .putNullable("endsAt", timer.endsAt?.let { SyncClock.toServer(it) })
            .putNullable("remainingMs", timer.remainingMs)

    fun timerFromDoc(doc: JSONObject, existing: TimerEntity?): TimerEntity {
        val m = meta(doc)
        return TimerEntity(
            uuid = m.id,
            localId = existing?.localId ?: localIdFor(m.id),
            label = if (doc.has("label")) doc.stringOrNull("label") else existing?.label,
            durationMs = doc.longOrNull("durationMs") ?: existing?.durationMs ?: 0L,
            state = doc.stringOrNull("state") ?: existing?.state ?: "running",
            endsAt = doc.longOrNull("endsAt")?.let { SyncClock.toLocal(it) },
            remainingMs = doc.longOrNull("remainingMs"),
            ringtone = existing?.ringtone,
            vibrate = existing?.vibrate ?: false,
            updatedAt = m.updatedAt,
            deleted = m.deleted,
            dirty = false,
            originDevice = m.origin
        )
    }

    /** Notification / PendingIntent id for a timer created elsewhere. */
    fun localIdFor(uuid: String): Int = (uuid.hashCode() and 0x0fffffff) or 0x01000000

    /* ---------------- stopwatch ---------------- */

    fun stopwatchToDoc(stopwatch: StopwatchEntity, deviceId: String): JSONObject =
        base(STOPWATCH, stopwatch.id, stopwatch.updatedAt, stopwatch.deleted, stopwatch.originDevice, deviceId)
            .putNullable("label", stopwatch.label)
            .put("state", stopwatch.state)
            .putNullable("startedAt", stopwatch.startedAt?.let { SyncClock.toServer(it) })
            .put("accumulatedMs", stopwatch.accumulatedMs)
            .put("laps", JSONArray(StopwatchEntity.lapsFromString(stopwatch.laps)))
            .put("sortOrder", stopwatch.sortOrder)

    fun stopwatchFromDoc(doc: JSONObject, existing: StopwatchEntity? = null): StopwatchEntity {
        val m = meta(doc)
        return StopwatchEntity(
            id = m.id,
            label = doc.stringOrNull("label"),
            state = doc.stringOrNull("state") ?: "idle",
            startedAt = doc.longOrNull("startedAt")?.let { SyncClock.toLocal(it) },
            accumulatedMs = doc.longOrNull("accumulatedMs") ?: 0L,
            laps = StopwatchEntity.lapsToString(doc.optJSONArray("laps").toLongList().orEmpty()),
            sortOrder = doc.intOrNull("sortOrder") ?: existing?.sortOrder ?: 0,
            updatedAt = m.updatedAt,
            deleted = m.deleted,
            dirty = false,
            originDevice = m.origin
        )
    }

    /* ---------------- preset ---------------- */

    fun presetToDoc(preset: PresetEntity, deviceId: String): JSONObject =
        base(PRESET, preset.uuid, preset.updatedAt, preset.deleted, preset.originDevice, deviceId)
            .put("seconds", preset.seconds)
            .put("sortOrder", preset.sortOrder)

    fun presetFromDoc(doc: JSONObject, existing: PresetEntity?): PresetEntity {
        val m = meta(doc)
        return PresetEntity(
            uuid = m.id,
            seconds = doc.intOrNull("seconds") ?: existing?.seconds ?: 0,
            sortOrder = doc.intOrNull("sortOrder") ?: existing?.sortOrder ?: 0,
            updatedAt = m.updatedAt,
            deleted = m.deleted,
            dirty = false,
            originDevice = m.origin
        )
    }

    /* ---------------- worldclock ---------------- */

    fun worldclockToDoc(zone: TimeZone, deviceId: String): JSONObject =
        base(WORLDCLOCK, zone.uuid, zone.updatedAt, zone.deleted, zone.originDevice, deviceId)
            .put("zoneId", zone.zoneId)
            .put("zoneName", zone.zoneName)
            .put("countryName", zone.countryName)
            .put("sortOrder", zone.sortOrder)

    fun worldclockFromDoc(doc: JSONObject, existing: TimeZone?): TimeZone {
        val m = meta(doc)
        val zoneId = doc.stringOrNull("zoneId") ?: existing?.zoneId ?: "UTC"
        val zoneName = doc.stringOrNull("zoneName") ?: existing?.zoneName ?: zoneId
        val countryName = doc.stringOrNull("countryName") ?: existing?.countryName ?: ""
        return TimeZone(
            key = TimeZone.keyOf(zoneId, zoneName, countryName),
            zoneId = zoneId,
            zoneName = zoneName,
            countryName = countryName,
            uuid = m.id,
            sortOrder = doc.intOrNull("sortOrder") ?: existing?.sortOrder ?: 0,
            updatedAt = m.updatedAt,
            deleted = m.deleted,
            dirty = false,
            originDevice = m.origin
        )
    }

    /* ---------------- occurrence ---------------- */

    fun occurrenceToDoc(occurrence: OccurrenceEntity, deviceId: String): JSONObject =
        base(OCCURRENCE, occurrence.id, occurrence.updatedAt, occurrence.deleted, occurrence.originDevice, deviceId)
            .put("alarmId", occurrence.alarmId)
            .put("at", occurrence.at)
            .put("status", occurrence.status)
            .putNullable("snoozeUntil", occurrence.snoozeUntil)

    fun occurrenceFromDoc(doc: JSONObject, existing: OccurrenceEntity?): OccurrenceEntity {
        val m = meta(doc)
        return OccurrenceEntity(
            id = m.id,
            alarmId = doc.stringOrNull("alarmId") ?: existing?.alarmId ?: m.id.substringBeforeLast('.'),
            at = doc.longOrNull("at") ?: existing?.at ?: m.id.substringAfterLast('.').toLongOrNull() ?: 0L,
            status = doc.stringOrNull("status") ?: existing?.status ?: "ringing",
            snoozeUntil = doc.longOrNull("snoozeUntil"),
            updatedAt = m.updatedAt,
            deleted = m.deleted,
            dirty = false,
            originDevice = m.origin
        )
    }
}
