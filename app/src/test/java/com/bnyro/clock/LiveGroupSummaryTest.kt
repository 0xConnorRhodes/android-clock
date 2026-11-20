package com.bnyro.clock

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bnyro.clock.navigation.NotificationRouting
import com.bnyro.clock.navigation.NotificationRouting.Target
import com.bnyro.clock.util.LiveGroupSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The app-owned live group summary exists so a tap on the collapsed autogroup "Clock" card
 * (which the system summary delivers as a dead bring-to-front) routes to a live item:
 * the featured timer wins over a running stopwatch; a solo live notification must NOT
 * post a summary (it renders standalone and promoted); clearing both cancels it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveGroupSummaryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setup() {
        // the singleton persists across tests in one JVM - reset its entries
        shadowOf(context as android.app.Application).grantPermissions(
            android.Manifest.permission.POST_NOTIFICATIONS
        )
        LiveGroupSummary.setTimerEntry(context, null, null)
        LiveGroupSummary.setStopwatchEntry(context, null, null)
    }

    private fun postedSummaries(): List<Notification> {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return shadowOf(nm).allNotifications.filter {
            it.flags and Notification.FLAG_GROUP_SUMMARY != 0
        }
    }

    @Test
    fun `summary suppressed for a solo live notification`() {
        LiveGroupSummary.setTimerEntry(context, Target.Timer(5), "tea")
        assertTrue(postedSummaries().isEmpty())
    }

    @Test
    fun `summary posts when timer and stopwatch are both live`() {
        LiveGroupSummary.setTimerEntry(context, Target.Timer(5), "tea")
        LiveGroupSummary.setStopwatchEntry(context, Target.Stopwatch("sw-1"), "walk")
        val posted = postedSummaries()
        assertEquals(1, posted.size)
        assertTrue(posted[0].flags and Notification.FLAG_GROUP_SUMMARY != 0)
    }

    @Test
    fun `clearing one side keeps the other alive`() {
        LiveGroupSummary.setTimerEntry(context, Target.Timer(5), "tea")
        LiveGroupSummary.setStopwatchEntry(context, Target.Stopwatch("sw-1"), "walk")
        LiveGroupSummary.setTimerEntry(context, null, null)
        // stopwatch solo now - summary suppressed, back to a standalone live card
        assertTrue(postedSummaries().isEmpty())
    }

    @Test
    fun `clearing both cancels the summary`() {
        LiveGroupSummary.setTimerEntry(context, Target.Timer(5), "tea")
        LiveGroupSummary.setStopwatchEntry(context, Target.Stopwatch("sw-1"), "walk")
        LiveGroupSummary.setStopwatchEntry(context, null, null)
        LiveGroupSummary.setTimerEntry(context, null, null)
        assertTrue(postedSummaries().isEmpty())
    }

    @Test
    fun `resolveTarget prefers the timer`() {
        assertEquals(
            Target.Timer(7),
            LiveGroupSummary.resolveTarget(Target.Timer(7), Target.Stopwatch("sw"))
        )
        assertEquals(Target.Stopwatch("sw"), LiveGroupSummary.resolveTarget(null, Target.Stopwatch("sw")))
        assertNull(LiveGroupSummary.resolveTarget(null, null))
    }

    @Test
    fun `summary group key matches what children join`() {
        LiveGroupSummary.setTimerEntry(context, Target.Timer(5), "tea")
        LiveGroupSummary.setStopwatchEntry(context, Target.Stopwatch("sw-1"), "walk")
        val posted = postedSummaries().first()
        assertEquals(LiveGroupSummary.GROUP_KEY, posted.group)
    }
}
