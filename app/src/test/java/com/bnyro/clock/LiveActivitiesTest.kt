package com.bnyro.clock

import android.app.Notification
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.TimerObject
import com.bnyro.clock.domain.model.WatchState
import com.bnyro.clock.util.LiveActivities
import com.bnyro.clock.util.LiveActivities.applyLiveChronometer
import com.bnyro.clock.util.NotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveActivitiesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun sw(id: String, sort: Int, state: String = StopwatchStates.RUNNING) =
        StopwatchEntity(id = id, label = id, state = state, sortOrder = sort)

    private fun timer(id: Int, endsAt: Long, running: Boolean, ringing: Boolean = false) =
        TimerObject(
            id = id,
            state = mutableStateOf(if (running) WatchState.RUNNING else WatchState.PAUSED),
            endsAt = endsAt,
            ringing = ringing
        )

    @Test
    fun featuredStopwatchIsLowestSortOrder() {
        val rows = listOf(sw("b", 2), sw("a", 0), sw("c", 1))
        assertEquals("a", LiveActivities.featuredStopwatch(rows)?.id)
        assertNull(LiveActivities.featuredStopwatch(emptyList()))
    }

    @Test
    fun featuredStopwatchSkipsPausedAndIdle() {
        val rows = listOf(
            sw("paused-top", 0, StopwatchStates.PAUSED),
            sw("running", 1, StopwatchStates.RUNNING),
            sw("idle", 2, StopwatchStates.IDLE)
        )
        assertEquals("running", LiveActivities.featuredStopwatch(rows)?.id)
        assertNull(
            LiveActivities.featuredStopwatch(
                listOf(sw("paused", 0, StopwatchStates.PAUSED))
            )
        )
    }

    @Test
    fun featuredTimerIsSoonestRunning() {
        val soon = timer(1, 10_000, running = true)
        val later = timer(2, 50_000, running = true)
        val paused = timer(3, 1_000, running = false)
        val ringing = timer(4, 500, running = true, ringing = true)
        assertEquals(1, LiveActivities.featuredTimer(listOf(later, paused, ringing, soon))?.id)
        assertNull(LiveActivities.featuredTimer(listOf(paused, ringing)))
        assertNull(LiveActivities.featuredTimer(emptyList()))
    }

    @Test
    fun runningChronometerRequestsLiveUpdate() {
        NotificationHelper.createStaticNotificationChannels(context)
        val n = NotificationCompat.Builder(context, NotificationHelper.STOPWATCH_CHANNEL)
            .setContentTitle("Stopwatch")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .applyLiveChronometer(running = true, countDown = false, whenMs = 1_000L)
            .build()
        assertTrue(n.extras.getBoolean("android.showChronometer"))
        assertTrue(n.extras.getBoolean("android.requestPromotedOngoing"))
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertFalse(n.extras.getBoolean("android.chronometerCountDown"))
        assertEquals(1_000L, n.`when`)
    }

    @Test
    fun countdownChronometerForTimer() {
        NotificationHelper.createStaticNotificationChannels(context)
        val n = NotificationCompat.Builder(context, NotificationHelper.TIMER_CHANNEL)
            .setContentTitle("Timer")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .applyLiveChronometer(running = true, countDown = true, whenMs = 9_000L)
            .build()
        assertTrue(n.extras.getBoolean("android.showChronometer"))
        assertTrue(n.extras.getBoolean("android.chronometerCountDown"))
        assertTrue(n.extras.getBoolean("android.requestPromotedOngoing"))
        assertEquals(9_000L, n.`when`)
    }

    @Test
    fun pausedDoesNotPromote() {
        NotificationHelper.createStaticNotificationChannels(context)
        val n = NotificationCompat.Builder(context, NotificationHelper.STOPWATCH_CHANNEL)
            .setContentTitle("Stopwatch")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .applyLiveChronometer(running = false, countDown = false, whenMs = 0L)
            .build()
        assertFalse(n.extras.getBoolean("android.showChronometer"))
        assertFalse(n.extras.getBoolean("android.requestPromotedOngoing"))
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }
}
