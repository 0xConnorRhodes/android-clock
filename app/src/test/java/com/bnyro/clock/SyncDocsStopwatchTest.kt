package com.bnyro.clock

import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.sync.SyncDocs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Stopwatch wire contract (multiple stopwatches with optional names):
 * Room row ⇄ sync doc must round-trip id, label, state and laps 1:1, and ids
 * must NOT be collapsed onto the legacy "stopwatch" singleton anymore.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncDocsStopwatchTest {
    private fun doc(id: String, label: String?, state: String, laps: List<Long>) =
        org.json.JSONObject()
            .put("type", "stopwatch")
            .put("id", id)
            .put("updatedAt", 1_000L)
            .put("deleted", false)
            .put("originDevice", "api")
            .put("label", label ?: org.json.JSONObject.NULL)
            .put("state", state)
            .put("startedAt", 5_000L)
            .put("accumulatedMs", 6_000L)
            .put("laps", org.json.JSONArray(laps))

    @Test
    fun namedStopwatchKeepsItsIdAndLabel() {
        val doc = doc("123e4567-e89b-12d3-a456-426614174000", "walk", "running", listOf(1_000, 2_000))
        val row = SyncDocs.stopwatchFromDoc(doc)
        assertEquals("123e4567-e89b-12d3-a456-426614174000", row.id)
        assertEquals("walk", row.label)
        assertEquals(StopwatchStates.RUNNING, row.state)
        assertEquals(listOf(1_000L, 2_000L), StopwatchEntity.lapsFromString(row.laps))

        val wire = SyncDocs.stopwatchToDoc(row, "device-1")
        assertEquals(row.id, wire.getString("id"))
        assertEquals("walk", wire.getString("label"))
        assertEquals(0, wire.getInt("sortOrder"))
        assertEquals(listOf(1_000L, 2_000L), (0 until wire.getJSONArray("laps").length())
            .map { wire.getJSONArray("laps").getLong(it) })
    }

    @Test
    fun sortOrderRoundTripsAndKeepsExistingWhenAbsent() {
        val doc = doc("abc", "walk", "running", emptyList()).put("sortOrder", 3)
        val row = SyncDocs.stopwatchFromDoc(doc)
        assertEquals(3, row.sortOrder)
        val back = SyncDocs.stopwatchToDoc(row, "d")
        assertEquals(3, back.getInt("sortOrder"))

        val without = doc("abc", "walk", "running", emptyList())
        without.remove("sortOrder")
        val kept = SyncDocs.stopwatchFromDoc(without, existing = row)
        assertEquals(3, kept.sortOrder)
    }

    @Test
    fun legacySingletonStaysUnnamedDefault() {
        val doc = doc("stopwatch", null, "idle", emptyList())
        val row = SyncDocs.stopwatchFromDoc(doc)
        assertEquals(StopwatchEntity.ID, row.id)
        assertNull(row.label)
    }

    @Test
    fun tombstoneSurvivesTheWire() {
        val row = StopwatchEntity(id = "abc", label = "x", deleted = true)
        val doc = SyncDocs.stopwatchToDoc(row, "device-1")
        assertTrue(doc.getBoolean("deleted"))
        assertEquals("abc", doc.getString("id"))
    }

    @Test
    fun startedAtConvertsBetweenLocalAndServerTime() {
        val row = StopwatchEntity(id = "s", state = StopwatchStates.RUNNING, startedAt = 10_000L)
        try {
            SyncClock.offsetMs = 1_000L // server - local
            val doc = SyncDocs.stopwatchToDoc(row, "d")
            assertEquals(11_000L, doc.getLong("startedAt")) // server time = local + offset
            val back = SyncDocs.stopwatchFromDoc(doc)
            assertEquals(10_000L, back.startedAt) // and back to local
        } finally {
            SyncClock.offsetMs = 0L
        }
    }

    @Test
    fun elapsedUsesWallClockAccumulation() {
        val paused = StopwatchEntity(id = "s", state = StopwatchStates.PAUSED, accumulatedMs = 7_000)
        assertEquals(7_000L, paused.elapsed(now = 99_000))

        val running = StopwatchEntity(
            id = "s", state = StopwatchStates.RUNNING,
            startedAt = 90_000, accumulatedMs = 7_000
        )
        assertEquals(12_000L, running.elapsed(now = 95_000))
        assertFalse(running.elapsed(now = 95_000) == running.elapsed(now = 96_000))
    }
}
