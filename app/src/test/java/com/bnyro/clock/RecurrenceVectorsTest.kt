package com.bnyro.clock

import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.domain.model.RepeatAnchor
import com.bnyro.clock.domain.model.RepeatUnit
import com.bnyro.clock.util.AlarmHelper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Golden vectors shared with the server (modules/clock_recurrence.py +
 * test_clock_recurrence.py). Any recurrence change must keep both suites passing.
 */
class RecurrenceVectorsTest {
    private val fmt = DateTimeFormatter.ISO_LOCAL_DATE

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.num(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull
    private fun JsonObject.int(key: String): Int? = num(key)?.toInt()
    private fun JsonObject.bool(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull

    private fun alarmFrom(json: JsonObject) = Alarm(
        time = json.num("time") ?: 0L,
        label = json.str("label"),
        enabled = json.bool("enabled") ?: true,
        days = json["days"]!!.jsonArray.map { it.jsonPrimitive.longOrNull!!.toInt() },
        dismissedAt = json.num("dismissedAt"),
        startDate = json.num("startDate") ?: 0L,
        repeatInterval = json.int("repeatInterval") ?: 1,
        repeatUnit = RepeatUnit.valueOf(json.str("repeatUnit") ?: "WEEK"),
        repeatAnchor = RepeatAnchor.valueOf(json.str("repeatAnchor") ?: "DAY_OF_MONTH"),
        repeatDuration = json.int("repeatDuration"),
        repeatDurationUnit = RepeatUnit.valueOf(json.str("repeatDurationUnit") ?: "DAY"),
        endDate = json.num("endDate"),
        endOccurrences = json.int("endOccurrences"),
    )

    @Test
    fun goldenVectors() {
        val text = javaClass.classLoader!!.getResourceAsStream("recurrence-vectors.json")!!
            .readBytes().decodeToString()
        val cases = Json.parseToJsonElement(text).jsonObject["cases"]!!.jsonArray
        assertTrue("not enough vectors: ${cases.size}", cases.size >= 25)

        cases.forEach { caseEl ->
            val case = caseEl.jsonObject
            val name = case["name"]!!.jsonPrimitive.content
            val alarm = alarmFrom(case["alarm"]!!.jsonObject)
            val now = LocalDateTime.parse(case["now"]!!.jsonPrimitive.content)
            val zone = ZoneId.of(case["zone"]!!.jsonPrimitive.content)
            val fdow = DayOfWeek.of(case["firstDayOfWeek"]!!.jsonPrimitive.content.toInt())
            val skip = case.bool("skipToday") == true
            val exp = case["expect"]!!.jsonObject

            val expectOccurrence = exp.str("nextOccurrence")?.let { LocalDate.parse(it, fmt) }
            val expectAlarmTime = exp.num("alarmTime")
            val expectEnded = exp.bool("hasRecurrenceEnded") == true
            val expectRepStart = exp.str("nextRepetitionStart")?.let { LocalDate.parse(it, fmt) }

            assertEquals("$name: nextOccurrence", expectOccurrence, AlarmHelper.getNextOccurrence(alarm, skip, now, zone, fdow))
            assertEquals("$name: alarmTime", expectAlarmTime, AlarmHelper.getAlarmTime(alarm, skip, now, zone, fdow))
            assertEquals("$name: hasRecurrenceEnded", expectEnded, AlarmHelper.hasRecurrenceEnded(alarm, now, zone, fdow))
            assertEquals("$name: nextRepetitionStart", expectRepStart, AlarmHelper.getNextRepetitionStart(alarm, now, zone, fdow))
        }
    }
}
