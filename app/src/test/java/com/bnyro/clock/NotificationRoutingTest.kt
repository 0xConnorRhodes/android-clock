package com.bnyro.clock

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import androidx.test.core.app.ApplicationProvider
import com.bnyro.clock.navigation.NotificationRouting
import com.bnyro.clock.navigation.NotificationRouting.Target
import com.bnyro.clock.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Notification-tap routing: every timer/stopwatch notification must resolve to its specific
 * item (stable id, not label), and a delivery must be consumed exactly once so an activity
 * recreation re-delivering the same intent does not re-route.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationRoutingTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun routedIntent(timerId: Int) = NotificationRouting.timerTapIntent(context, timerId)
    private fun routedIntent(stopwatchId: String?) =
        NotificationRouting.stopwatchTapIntent(context, stopwatchId)

    @Test
    fun `timer action with id resolves to that timer`() {
        val target = NotificationRouting.targetFor(routedIntent(timerId = 12345))
        assertEquals(Target.Timer(12345), target)
    }

    @Test
    fun `missed-timer action with id resolves to that timer`() {
        val intent = routedIntent(timerId = 77)
            .setAction(AlarmClock.ACTION_SHOW_TIMERS)
        assertEquals(Target.Timer(77), NotificationRouting.targetFor(intent))
    }

    @Test
    fun `stopwatch action with uuid resolves to that stopwatch`() {
        val target = NotificationRouting.targetFor(routedIntent("e2e-stretch-0000001"))
        assertEquals(Target.Stopwatch("e2e-stretch-0000001"), target)
    }

    @Test
    fun `stopwatch action without id resolves to nothing (plain open intent)`() {
        val intent = routedIntent(stopwatchId = null)
        intent.removeExtra(NotificationRouting.EXTRA_TARGET_STOPWATCH_ID)
        assertNull(NotificationRouting.targetFor(intent))
    }

    @Test
    fun `timer action without id resolves to nothing`() {
        val intent = routedIntent(timerId = 5)
        intent.removeExtra(NotificationRouting.EXTRA_TARGET_TIMER_ID)
        assertNull(NotificationRouting.targetFor(intent))
    }

    @Test
    fun `launcher and public actions carry no routing target`() {
        assertNull(NotificationRouting.targetFor(Intent(Intent.ACTION_MAIN)))
        assertNull(NotificationRouting.targetFor(Intent(AlarmClock.ACTION_SET_TIMER)))
        assertNull(NotificationRouting.targetFor(Intent(MainActivity.SHOW_STOPWATCH_ACTION)))
    }

    @Test
    fun `delivery is consumed exactly once per nonce`() {
        val intent = routedIntent(timerId = 42)
        val first = NotificationRouting.consumeDelivery(intent)
        assertEquals(Target.Timer(42), first.target)
        assertTrue(first.nonce != Long.MIN_VALUE)
        val repeat = NotificationRouting.consumeDelivery(intent)
        assertNull(
            "same intent re-delivered (activity recreation) must not re-route",
            repeat.target
        )
        assertEquals(first.nonce, repeat.nonce)
        // a new notification build carries a fresh nonce and routes again
        assertEquals(
            Target.Timer(42),
            NotificationRouting.consumeDelivery(routedIntent(timerId = 42)).target
        )
    }

    @Test
    fun `consume ignores intents without a nonce`() {
        assertEquals(
            NotificationRouting.Delivery.NONE,
            NotificationRouting.consumeDelivery(Intent(NotificationRouting.SHOW_TIMER_ACTION))
        )
    }
}
