package com.bnyro.clock.navigation

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import com.bnyro.clock.ui.MainActivity

/**
 * Notification-tap routing (fork divergence): every timer / stopwatch notification carries a tap
 * destination naming its specific item - the tab plus the item's stable id (timer localId Int,
 * stopwatch uuid String). MainActivity consumes it on cold start AND via onNewIntent when the
 * activity is already running, switching to the right tab and scrolling to + highlighting the
 * card. Label is display text, never the routing key.
 *
 * Delivery uses FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP on the notification intents:
 * MainActivity stays standard launchMode (external SET_ALARM/SET_TIMER intents keep creating a
 * stacked dialog instance as before), while a tap on our own notification is delivered as
 * onNewIntent to the live instance instead of stacking a second MainActivity.
 *
 * The delivery nonce guards against activity RECREATION re-consuming a stale intent: a rotation
 * after a notification tap re-delivers the original intent to onCreate, and the pager's saved
 * state (not the intent) must win then. Same approach as audiobook_player's launch-intent
 * re-anchor (see the shared android learnings/activity-recreate-ignores-launch-intent.md).
 */
object NotificationRouting {
    const val EXTRA_DELIVERY_NONCE = "com.bnyro.clock.EXTRA_DELIVERY_NONCE"
    const val EXTRA_TARGET_TIMER_ID = "com.bnyro.clock.EXTRA_TARGET_TIMER_ID"
    const val EXTRA_TARGET_STOPWATCH_ID = "com.bnyro.clock.EXTRA_TARGET_STOPWATCH_ID"

    /** Timer notifications (running, finished/ringing, missed) land here. */
    const val SHOW_TIMER_ACTION = "com.bnyro.clock.SHOW_TIMER_ACTION"

    /** Stable identity of the tapped notification's subject. */
    sealed interface Target {
        data class Timer(val id: Int) : Target
        data class Stopwatch(val id: String) : Target
    }

    @Volatile
    private var lastDeliveredNonce = Long.MIN_VALUE

    /** Pure intent → target mapping (no nonce bookkeeping). */
    fun targetFor(intent: Intent?): Target? {
        intent ?: return null
        return when (intent.action) {
            MainActivity.SHOW_STOPWATCH_ACTION ->
                intent.getStringExtra(EXTRA_TARGET_STOPWATCH_ID)?.let { Target.Stopwatch(it) }
            SHOW_TIMER_ACTION, AlarmClock.ACTION_SHOW_TIMERS ->
                intent.getIntExtra(EXTRA_TARGET_TIMER_ID, Int.MIN_VALUE)
                    .takeIf { it != Int.MIN_VALUE }
                    ?.let { Target.Timer(it) }
            else -> null
        }
    }

    /**
     * Consume a delivery: the target for [intent], once. A recreate that re-delivers the same
     * intent (same nonce) returns null so the restored UI state is not fought by the intent.
     */
    fun consume(intent: Intent?): Target? {
        val nonce = intent?.getLongExtra(EXTRA_DELIVERY_NONCE, Long.MIN_VALUE) ?: Long.MIN_VALUE
        if (nonce == Long.MIN_VALUE) return null
        synchronized(this) {
            if (nonce == lastDeliveredNonce) return null
            lastDeliveredNonce = nonce
        }
        return targetFor(intent)
    }

    /**
     * A delivery identified by its nonce plus the resolved target. UI effects must key on the
     * WHOLE delivery: data-class-equal targets (the same timer tapped again after navigating
     * away) must still re-fire the tab switch - only the nonce distinguishes deliveries.
     */
    data class Delivery(val nonce: Long, val target: Target?) {
        companion object {
            val NONE = Delivery(Long.MIN_VALUE, null)
        }
    }

    fun consumeDelivery(intent: Intent?): Delivery {
        val nonce = intent?.getLongExtra(EXTRA_DELIVERY_NONCE, Long.MIN_VALUE) ?: Long.MIN_VALUE
        if (nonce == Long.MIN_VALUE) return Delivery.NONE
        synchronized(this) {
            if (nonce == lastDeliveredNonce) return Delivery(nonce, null)
            lastDeliveredNonce = nonce
        }
        return Delivery(nonce, targetFor(intent))
    }

    /** Content intent for a timer notification (running / finished / missed). */
    fun timerTapIntent(context: Context, timerId: Int): Intent = baseTapIntent(context)
        .setAction(SHOW_TIMER_ACTION)
        .putExtra(EXTRA_TARGET_TIMER_ID, timerId)

    /**
     * Content intent for the stopwatch notification. [stopwatchId] is the featured row's uuid;
     * null (no rows) keeps the plain open-the-app intent.
     */
    fun stopwatchTapIntent(context: Context, stopwatchId: String?): Intent = baseTapIntent(context)
        .setAction(MainActivity.SHOW_STOPWATCH_ACTION)
        .putExtra(EXTRA_TARGET_STOPWATCH_ID, stopwatchId)

    private fun baseTapIntent(context: Context) = Intent(context, MainActivity::class.java)
        .addFlags(
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
        .putExtra(EXTRA_DELIVERY_NONCE, System.nanoTime())
}
