package com.bnyro.clock.external

import android.app.Application
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bnyro.clock.AppContainer
import com.bnyro.clock.data.database.AppDatabase
import com.bnyro.clock.domain.model.TimerStates
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The AlarmClock intent contract the phone's assistant uses: silent
 * sets are applied with no dialog, and no gadget protocol remains.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExternalCommandsTest {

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
        db.close()
    }

    @Test
    fun `set timer with skip UI is silent and starts the timer`() = runBlocking {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, 90)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "tea")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        assertTrue(ExternalCommands.isSilentSet(intent))
        ExternalCommands.createTimer(
            context, container,
            ExternalCommands.timerSeconds(intent)!!,
            ExternalCommands.timerLabel(intent)
        )
        val timers = container.timerRepository.getAll().filter { !it.deleted }
        assertEquals(1, timers.size)
        assertEquals(TimerStates.RUNNING, timers[0].state)
        assertEquals(90_000L, timers[0].durationMs)
        assertEquals("tea", timers[0].label)
        assertNotNull(timers[0].endsAt)
    }

    @Test
    fun `set timer without skip UI is not silent`() {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, 90)
        assertFalse(ExternalCommands.isSilentSet(intent))
    }

    @Test
    fun `set alarm with skip UI creates an enabled alarm`() = runBlocking {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, 23)
            .putExtra(AlarmClock.EXTRA_MINUTES, 45)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "late")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        assertTrue(ExternalCommands.isSilentSet(intent))
        val alarm = ExternalCommands.alarmFrom(intent)
        assertTrue(alarm.enabled)
        ExternalCommands.createAlarm(context, container, alarm)
        val alarms = container.alarmRepository.getAlarms().filter { !it.deleted }
        assertEquals(1, alarms.size)
        assertEquals("late", alarms[0].label)
        assertTrue(alarms[0].enabled)
    }

    @Test
    fun `one-shot alarm for a time already passed today stays enabled for tomorrow`() = runBlocking {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, 7)
            .putExtra(AlarmClock.EXTRA_MINUTES, 0)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        // Tuesday 2026-12-22, 09:00: 07:00 has passed, so the alarm rings
        // Wednesday. Wednesday is day 3 in the model's 0 = Sunday numbering.
        val alarm = ExternalCommands.alarmFrom(
            intent, java.time.LocalDateTime.of(2026, 12, 22, 9, 0)
        )
        assertEquals(listOf(3), alarm.days)
        assertEquals(1, alarm.endOccurrences)
        ExternalCommands.createAlarm(context, container, alarm)
        val alarms = container.alarmRepository.getAlarms().filter { !it.deleted }
        assertEquals(1, alarms.size)
        assertTrue(alarms[0].enabled)
    }

    @Test
    fun `dismiss timer cancels active timers`() = runBlocking {
        ExternalCommands.createTimer(context, container, 60)
        val count = ExternalCommands.dismissTimers(context, container)
        assertEquals(1, count)
        assertTrue(container.timerRepository.getAll().all { it.deleted })
    }

    @Test
    fun `dismiss alarm skips the next upcoming alarm`() = runBlocking {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, 23)
            .putExtra(AlarmClock.EXTRA_MINUTES, 59)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        ExternalCommands.createAlarm(context, container, ExternalCommands.alarmFrom(intent))
        assertTrue(ExternalCommands.dismissAlarm(context, container))
        val alarms = container.alarmRepository.getAlarms().filter { !it.deleted }
        assertEquals(1, alarms.size)
        assertNotNull(alarms[0].dismissedAt)
    }

    @Test
    fun `no gadget protocol remains in manifest or sources`() {
        val manifest = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).first { it.exists() }.readText()
        assertFalse(manifest.contains("RemoteCommandReceiver"))
        assertFalse(manifest.contains("remote.COMMAND"))
        assertFalse(manifest.contains("REMOTE_COMMAND"))
        assertTrue(manifest.contains("android.intent.action.DISMISS_ALARM"))
        assertTrue(manifest.contains("android.intent.action.DISMISS_TIMER"))
        val srcRoot = listOf(File("src/main/java"), File("app/src/main/java"))
            .first { it.exists() }
        val sources = srcRoot.walkTopDown()
            .filter { it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        assertFalse(sources.contains("RemoteCommand"))
        assertFalse(sources.contains("remote_cmd_ids"))
    }
}
