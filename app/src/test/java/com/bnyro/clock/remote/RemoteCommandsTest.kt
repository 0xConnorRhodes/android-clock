package com.bnyro.clock.remote

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bnyro.clock.AppContainer
import com.bnyro.clock.data.database.AppDatabase
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.TimerStates
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The remote command executor against an in-memory Room database: one
 * command in, the same local write a UI tap would have made. Sync and
 * the service projections are kicked but no-op in tests (no server,
 * ServiceKicker falls back to its exact-alarm hop).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemoteCommandsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        container = AppContainer(db).apply { onLocalChange = {} }
    }

    @After
    fun tearDown() {
        RemoteCommandReceiver.execute = { ctx, cmd -> RemoteCommands.execute(ctx, cmd) }
        db.close()
    }

    private fun exec(json: String) = runBlocking {
        RemoteCommands.apply(context, container, json)
    }

    private fun fail(json: String): String = try {
        exec(json)
        throw AssertionError("expected failure for $json")
    } catch (e: RemoteCommandException) {
        e.message ?: ""
    }

    // -- timers ---------------------------------------------------------

    @Test
    fun `receiver delivers the cmd extra like the executor`() {
        // the v33 broadcast front door: no activity, no UI - the receiver
        // must apply the command in the background exactly like execute()
        // inject the executor with this test's in-memory container (the
        // receiver normally casts the app context to App)
        RemoteCommandReceiver.execute = { ctx, cmd ->
            RemoteCommands.apply(ctx, container, cmd)
        }
        val receiver = RemoteCommandReceiver()
        receiver.onReceive(
            context,
            Intent(context, RemoteCommandReceiver::class.java).putExtra(
                "cmd", """{"action":"timer_create","seconds":90,"label":"tea"}""",
            ),
        )
        val deadline = System.currentTimeMillis() + 10_000
        var created = false
        while (System.currentTimeMillis() < deadline) {
            val rows = runBlocking { container.timerRepository.getActive() }
            if (rows.any { it.label == "tea" }) { created = true; break }
            Thread.sleep(100)
        }
        assertTrue(created)
    }

    @Test
    fun `timer create runs and stays app-local`() = runBlocking {
        exec("""{"action":"timer_create","seconds":90,"label":"tea"}""")
        val timer = container.timerRepository.getActive().single()
        assertEquals("tea", timer.label)
        assertEquals(TimerStates.RUNNING, timer.state)
        assertEquals(90_000L, timer.durationMs)
        assertTrue(timer.endsAt!! > System.currentTimeMillis())
        // Timers are app-local since v30: no dirty flag, no sync plane.
        assertFalse(timer.dirty)
    }

    @Test
    fun `timer create vibrates by default and honors an explicit vibrate flag`() = runBlocking {
        exec("""{"action":"timer_create","seconds":90,"label":"defaulted"}""")
        assertTrue(container.timerRepository.getActive().single { it.label == "defaulted" }.vibrate)
        exec("""{"action":"timer_create","seconds":90,"label":"muted","vibrate":false}""")
        assertFalse(container.timerRepository.getActive().single { it.label == "muted" }.vibrate)
        exec("""{"action":"timer_create","seconds":90,"label":"explicit","vibrate":true}""")
        assertTrue(container.timerRepository.getActive().single { it.label == "explicit" }.vibrate)
    }

    @Test
    fun `timer mutations resolve by label prefix`() = runBlocking {
        exec("""{"action":"timer_create","seconds":300,"label":"pasta water"}""")
        exec("""{"action":"timer_create","seconds":600,"label":"tea"}""")
        // unique label prefix resolves; uuid prefixes still work
        exec("""{"action":"timer_pause","id":"pasta"}""")
        assertEquals(TimerStates.PAUSED, container.timerRepository.getActive()
            .single { it.label == "pasta water" }.state)
        exec("""{"action":"timer_resume","id":"pas"}""")
        assertEquals(TimerStates.RUNNING, container.timerRepository.getActive()
            .single { it.label == "pasta water" }.state)
        // ambiguous prefix refuses with the match count
        exec("""{"action":"timer_create","seconds":90,"label":"pasta sauce"}""")
        assertTrue(fail("""{"action":"timer_pause","id":"pasta"}""")
            .startsWith("ambiguous timer id pasta: 2 matches"))
        exec("""{"action":"timer_cancel","id":"pasta water"}""")
        assertTrue(container.timerRepository.getAll()
            .single { it.label == "pasta water" }.deleted)
    }

    @Test
    fun `mutations restamp updatedAt so the write wins LWW`() = runBlocking {
        // TimerRepository.saveLocal does not stamp; the executor must. A
        // tombstone with the creation stamp would never beat the live row
        // in TimerService's reconcile (row.updatedAt > obj.updatedAt).
        exec("""{"action":"timer_create","seconds":60}""")
        val created = container.timerRepository.getActive().single()
        assertTrue("created stamp", created.updatedAt > 0)
        exec("""{"action":"timer_cancel","id":"${created.uuid}"}""")
        val cancelled = container.timerRepository.getAll().single()
        assertTrue("cancel is newer than create", cancelled.updatedAt > created.updatedAt)
        assertTrue(cancelled.deleted)
    }

    @Test
    fun `timer create accepts durationMs and start=false`() = runBlocking {
        exec("""{"action":"timer_create","durationMs":1500,"start":false}""")
        val timer = container.timerRepository.getActive().single()
        assertEquals(1500L, timer.durationMs)
        assertEquals(TimerStates.PAUSED, timer.state)
        assertNull(timer.endsAt)
        assertEquals(1500L, timer.remainingMs)
    }

    @Test
    fun `timer pause resume add cancel round trip`() = runBlocking {
        exec("""{"action":"timer_create","seconds":100,"label":"t"}""")
        val id = container.timerRepository.getActive().single().uuid
        exec("""{"action":"timer_pause","id":"$id"}""")
        val paused = container.timerRepository.findByUuid(id)!!
        assertEquals(TimerStates.PAUSED, paused.state)
        assertTrue(paused.remainingMs!! in 95_000..100_000)

        exec("""{"action":"timer_add","id":"$id","ms":30000}""")
        val afterAdd = container.timerRepository.findByUuid(id)!!.remainingMs!!
        assertTrue("remainingMs=$afterAdd", afterAdd in 125_000..130_000)

        exec("""{"action":"timer_resume","id":"$id"}""")
        val resumed = container.timerRepository.findByUuid(id)!!
        assertEquals(TimerStates.RUNNING, resumed.state)
        assertNull(resumed.remainingMs)

        exec("""{"action":"timer_cancel","id":"$id"}""")
        assertTrue(container.timerRepository.findByUuid(id)!!.deleted)
    }

    @Test
    fun `timer ids resolve by unique prefix`() = runBlocking {
        exec("""{"action":"timer_create","seconds":60}""")
        exec("""{"action":"timer_create","seconds":600}""")
        val timers = container.timerRepository.getActive()
        assertTrue(timers.size == 2)
        val first = timers[0].uuid
        exec("""{"action":"timer_pause","id":"${first.take(8)}"}""")
        assertEquals(TimerStates.PAUSED, container.timerRepository.findByUuid(first)!!.state)
    }

    @Test
    fun `ambiguous and missing ids fail with raw reasons`() = runBlocking {
        // two rows sharing a uuid prefix (crafted - real uuids rarely collide)
        val shared = "deadbeef"
        for (i in 0..1) {
            container.timerRepository.saveLocal(
                com.bnyro.clock.domain.model.TimerEntity(
                    uuid = "$shared-$i", localId = i, durationMs = 60_000,
                    state = TimerStates.RUNNING, endsAt = System.currentTimeMillis() + 60_000,
                ),
            )
        }
        assertTrue(fail("""{"action":"timer_pause","id":"deadbe"}""").contains("ambiguous"))
        assertTrue(fail("""{"action":"timer_pause","id":"zzzz"}""").contains("not found"))
    }

    // -- alarms ---------------------------------------------------------

    @Test
    fun `alarm create one-shot and repeating`() = runBlocking {
        exec("""{"action":"alarm_create","time":25200000,"endOccurrences":1,"label":"once"}""")
        exec("""{"action":"alarm_create","time":21600000,"days":[1,2,3,4,5],"label":"weekday"}""")
        val alarms = container.alarmRepository.getAlarms()
        assertEquals(2, alarms.size)
        val once = alarms.single { it.label == "once" }
        assertTrue(once.isOneTime)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6), once.days)
        assertEquals(listOf(1, 2, 3, 4, 5), alarms.single { it.label == "weekday" }.days)
        assertTrue(once.enabled)
        assertTrue(once.dirty)
    }

    @Test
    fun `alarm enable disable skip delete by prefix`() = runBlocking {
        exec("""{"action":"alarm_create","time":25200000,"endOccurrences":1}""")
        val id = container.alarmRepository.getAlarms().single().uuid
        exec("""{"action":"alarm_disable","id":"${id.take(6)}"}""")
        assertFalse(container.alarmRepository.findByUuid(id)!!.enabled)
        exec("""{"action":"alarm_enable","id":"$id"}""")
        assertTrue(container.alarmRepository.findByUuid(id)!!.enabled)
        exec("""{"action":"alarm_skip","id":"$id"}""")
        assertNotNull(container.alarmRepository.findByUuid(id)!!.dismissedAt)
        exec("""{"action":"alarm_delete","id":"$id"}""")
        // alarms keep their tombstone row (unlike stopwatches, whose
        // findByUuid filters deleted) - the flag is the assertion
        assertTrue(container.alarmRepository.findByUuid(id)!!.deleted)
    }

    @Test
    fun `alarm create rejects out-of-range time`() {
        assertTrue(fail("""{"action":"alarm_create","time":99999999}""").contains("0..<24h"))
    }

    // -- stopwatches ------------------------------------------------------

    @Test
    fun `stopwatch default singleton start lap pause reset`() = runBlocking {
        exec("""{"action":"stopwatch_start"}""")
        val sw = container.stopwatchRepository.findByUuid("stopwatch")!!
        assertEquals(StopwatchStates.RUNNING, sw.state)
        // start while running is a no-op
        exec("""{"action":"stopwatch_start"}""")
        assertEquals(1, container.stopwatchRepository.getAll().size)
        exec("""{"action":"stopwatch_lap"}""")
        assertTrue(container.stopwatchRepository.findByUuid("stopwatch")!!.laps.isNotBlank())
        exec("""{"action":"stopwatch_pause"}""")
        assertEquals(StopwatchStates.PAUSED, container.stopwatchRepository.findByUuid("stopwatch")!!.state)
        exec("""{"action":"stopwatch_resume"}""")
        assertEquals(StopwatchStates.RUNNING, container.stopwatchRepository.findByUuid("stopwatch")!!.state)
        exec("""{"action":"stopwatch_reset"}""")
        val reset = container.stopwatchRepository.findByUuid("stopwatch")!!
        assertEquals(StopwatchStates.IDLE, reset.state)
        assertEquals(0L, reset.accumulatedMs)
        assertEquals("", reset.laps)
    }

    @Test
    fun `named stopwatches create resolve by name and stop`() = runBlocking {
        exec("""{"action":"stopwatch_start","label":"boeuf"}""")
        exec("""{"action":"stopwatch_start","label":"eggs"}""")
        assertEquals(2, container.stopwatchRepository.getAll().size)
        exec("""{"action":"stopwatch_pause","ref":"BOEUF"}""")
        val boeuf = container.stopwatchRepository.getAll().single { it.label == "boeuf" }
        assertEquals(StopwatchStates.PAUSED, boeuf.state)
        exec("""{"action":"stopwatch_stop","ref":"boeuf"}""")
        // tombstoned rows vanish from the live list (and from findByUuid)
        assertEquals(1, container.stopwatchRepository.getAll().size)
        assertNull(container.stopwatchRepository.findByUuid(boeuf.id))
    }

    @Test
    fun `duplicate stopwatch name fails`() {
        exec("""{"action":"stopwatch_start","label":"walk"}""")
        assertTrue(fail("""{"action":"stopwatch_start","label":"Walk"}""").contains("already in use"))
    }

    @Test
    fun `stopwatch stop without ref is refused`() {
        assertTrue(fail("""{"action":"stopwatch_stop"}""").contains("needs a ref"))
    }

    // -- lag compensation (originMs) -------------------------------------

    /** Server-frame originMs N seconds in the past (SyncClock offset is 0
     *  under Robolectric, so server frame == local frame in tests). */
    private fun originSecondsAgo(s: Long) = System.currentTimeMillis() - s * 1000

    @Test
    fun `timer create anchors endsAt at originMs`() = runBlocking {
        // the whole point of the feature: a 60s timer commanded 10s ago rings 50s from NOW
        exec("""{"action":"timer_create","seconds":60,"originMs":${originSecondsAgo(10)}}""")
        val timer = container.timerRepository.getActive().single()
        val now = System.currentTimeMillis()
        assertEquals(60_000L, timer.durationMs)
        assertTrue("endsAt=${timer.endsAt} now=$now",
            timer.endsAt!! in now + 45_000..now + 55_000)
    }

    @Test
    fun `timer create without originMs anchors at execution like before`() = runBlocking {
        exec("""{"action":"timer_create","seconds":60}""")
        val timer = container.timerRepository.getActive().single()
        val now = System.currentTimeMillis()
        assertTrue("endsAt=${timer.endsAt} now=$now",
            timer.endsAt!! in now + 57_000..now + 63_000)
    }

    @Test
    fun `timer create with future origin falls back to execution`() = runBlocking {
        // >5s tolerance: unusable stamp, today's behavior, telemetry records the fallback
        exec("""{"action":"timer_create","seconds":60,"originMs":${System.currentTimeMillis() + 300_000}}""")
        val timer = container.timerRepository.getActive().single()
        val now = System.currentTimeMillis()
        assertTrue("endsAt=${timer.endsAt} now=$now",
            timer.endsAt!! in now + 57_000..now + 63_000)
    }

    @Test
    fun `timer create with stale origin falls back to execution`() = runBlocking {
        exec("""{"action":"timer_create","seconds":60,"originMs":${originSecondsAgo(25 * 3600)}}""")
        val timer = container.timerRepository.getActive().single()
        val now = System.currentTimeMillis()
        assertTrue(timer.endsAt!! in now + 57_000..now + 63_000)
    }

    @Test
    fun `lag past the duration clamps endsAt to now - no silent missed path`() = runBlocking {
        // Anchored end is 4min in the past (> MISSED_GRACE_MS): unclamped it
        // would restore as a silent "missed timer" notification + tombstone.
        // The clamp puts endsAt≈now, which TimerService.restore expires at
        // once, audibly. No cap on the compensation; the clamp only guards
        // the restore path.
        exec("""{"action":"timer_create","seconds":60,"originMs":${originSecondsAgo(300)}}""")
        val timer = container.timerRepository.getActive().single()
        assertEquals(TimerStates.RUNNING, timer.state)
        val now = System.currentTimeMillis()
        assertTrue("endsAt=${timer.endsAt} now=$now", timer.endsAt!! >= now - 5_000)
        // and it must not be schedulable either (endsAt <= now expires immediately)
        assertTrue(timer.endsAt!! <= now + 1_000)
    }

    @Test
    fun `stopwatch start anchors startedAt at originMs`() = runBlocking {
        exec("""{"action":"stopwatch_start","label":"walk","originMs":${originSecondsAgo(15)}}""")
        val sw = container.stopwatchRepository.getAll().single()
        val now = System.currentTimeMillis()
        assertTrue("startedAt=${sw.startedAt} now=$now", sw.startedAt!! in now - 20_000..now - 10_000)
        // first read already shows ~15s elapsed
        val elapsed = sw.elapsed(now)
        assertTrue("elapsed=$elapsed", elapsed in 10_000..20_000)
    }

    @Test
    fun `stopwatch default start anchors and paused resume anchors`() = runBlocking {
        // fresh unnamed default, origin 15s in the past
        exec("""{"action":"stopwatch_start","originMs":${originSecondsAgo(15)}}""")
        val running = container.stopwatchRepository.findByUuid(com.bnyro.clock.domain.model.StopwatchEntity.ID)!!
        val now = System.currentTimeMillis()
        assertTrue("startedAt=${running.startedAt}", running.startedAt!! in now - 20_000..now - 10_000)

        // pause, then resume with an origin: the resumed run counts from the origin,
        // accumulated time is kept, updatedAt is a fresh stamp (never backdated LWW)
        exec("""{"action":"stopwatch_pause"}""")
        val paused = container.stopwatchRepository.findByUuid(com.bnyro.clock.domain.model.StopwatchEntity.ID)!!
        assertEquals(com.bnyro.clock.domain.model.StopwatchStates.PAUSED, paused.state)
        val stampBeforeResume = paused.updatedAt
        Thread.sleep(5)
        exec("""{"action":"stopwatch_start","originMs":${originSecondsAgo(15)}}""")
        val resumed = container.stopwatchRepository.findByUuid(com.bnyro.clock.domain.model.StopwatchEntity.ID)!!
        val now2 = System.currentTimeMillis()
        assertTrue("startedAt=${resumed.startedAt}", resumed.startedAt!! in now2 - 20_000..now2 - 10_000)
        assertTrue("updatedAt must restamp", resumed.updatedAt > stampBeforeResume)
        // elapsed = accumulated (pause moment) + 15s-ish of resumed run
        val elapsed = resumed.elapsed(now2)
        assertTrue("elapsed=$elapsed", elapsed >= paused.accumulatedMs + 10_000)
    }

    @Test
    fun `stopwatch start without originMs unchanged and running start stays no-op`() = runBlocking {
        exec("""{"action":"stopwatch_start"}""")
        val fresh = container.stopwatchRepository.getAll().single()
        val now = System.currentTimeMillis()
        assertTrue("startedAt=${fresh.startedAt}", fresh.startedAt!! in now - 3_000..now)

        // a second start (running no-op) must stay a no-op even with an origin
        exec("""{"action":"stopwatch_start","originMs":${originSecondsAgo(15)}}""")
        assertEquals(1, container.stopwatchRepository.getAll().size)
        assertEquals(fresh.startedAt,
            container.stopwatchRepository.getAll().single().startedAt)
    }

    @Test
    fun `duplicate cmdId is ignored within ttl then honored again`() = runBlocking {
        exec("""{"action":"timer_create","seconds":60,"cmdId":"same-uuid"}""")
        exec("""{"action":"timer_create","seconds":60,"cmdId":"same-uuid"}""")
        assertEquals("second delivery ignored", 1, container.timerRepository.getAll().size)

        // a different cmdId is a different command
        exec("""{"action":"timer_create","seconds":60,"cmdId":"other-uuid"}""")
        assertEquals(2, container.timerRepository.getAll().size)

        // past the 24h ttl the same cmdId executes again (inject a stale stamp)
        val prefs = context.getSharedPreferences("remote_cmd_ids", Context.MODE_PRIVATE)
        prefs.edit().putLong("same-uuid", System.currentTimeMillis() - 25 * 3600_000L).apply()
        exec("""{"action":"timer_create","seconds":60,"cmdId":"same-uuid"}""")
        assertEquals(3, container.timerRepository.getAll().size)
    }

    @Test
    fun `commands without cmdId are never deduped`() = runBlocking {
        exec("""{"action":"timer_create","seconds":60}""")
        exec("""{"action":"timer_create","seconds":60}""")
        assertEquals(2, container.timerRepository.getAll().size)
    }

    // -- protocol -------------------------------------------------------

    @Test
    fun `unknown action and malformed json fail raw`() {
        assertTrue(fail("""{"action":"nonsense"}""").contains("unknown action"))
        assertTrue(fail("""{not json""").contains("malformed"))
        assertTrue(fail("""{"action":"timer_pause"}""").contains("id is required"))
        assertTrue(fail("""{"action":"timer_create"}""").contains("durationMs or seconds"))
    }

    @Test
    fun `sync action succeeds`() {
        exec("""{"action":"sync"}""")
    }
}
