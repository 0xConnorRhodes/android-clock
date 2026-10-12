package com.bnyro.clock.sync

import android.util.Log
import com.bnyro.clock.App
import com.bnyro.clock.telemetry.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * UnifiedPush wake (hosted ntfy.sh via the distributor app; see
 * the shared android learnings/unifiedpush-realtime-notifications.md). The server POSTs the changed
 * docs themselves here, so an API change shows up in ~1–3 s even in Doze. Registration is
 * idempotent: MainActivity calls [register] on every launch, the distributor answers with the
 * endpoint, and the next sync ships it to the server.
 */
class ClockPushService : PushService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val url = endpoint.url
        Telemetry.event("push_endpoint")
        scope.launch {
            val container = (applicationContext as App).container
            val syncDao = container.syncDao
            val deviceId = SyncClock.load(syncDao)
            val state = syncDao.getState() ?: SyncState()
            syncDao.upsertState(state.copy(pushEndpoint = url))
            runCatching { SyncApi.registerPush(deviceId, url) }
                .onFailure { Log.w(TAG, "push register failed: ${it.message}") }
            SyncWorker.request(this@ClockPushService, expedited = true)
        }
    }

    override fun onMessage(message: PushMessage, instance: String) {
        val raw = runCatching { String(message.content) }.getOrDefault("")
        val json = runCatching { JSONObject(raw) }.getOrNull()
        if (json?.optString("kind") != "clock") {
            Log.w(TAG, "unexpected push payload")
            return
        }
        Telemetry.event("push_message")
        scope.launch {
            val container = (applicationContext as App).container
            // apply what came in the payload; the returned acks go out on the next sync
            val docs: JSONArray = json.optJSONArray("docs") ?: JSONArray()
            val list = (0 until docs.length()).mapNotNull { docs.optJSONObject(it) }
            if (list.isNotEmpty()) {
                val appliedAcks = runCatching { SyncEngine.apply(applicationContext, list).acks }
                    .onFailure { Log.w(TAG, "applying push docs failed", it) }
                    .getOrDefault(emptyList())
                for (ack in appliedAcks) container.syncDao.addAck(ack)
            }
            // never touch the cursor from a push: always pull to self-heal gaps
            SyncWorker.request(applicationContext, expedited = true)
        }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Telemetry.event("push_register_fail", mapOf("reason" to reason.name))
    }

    override fun onUnregistered(instance: String) {
        scope.launch {
            val container = (applicationContext as App).container
            val syncDao = container.syncDao
            val state = syncDao.getState()
            syncDao.upsertState((state ?: SyncState()).copy(pushEndpoint = null))
            SyncClock.load(syncDao).takeIf { state?.pushEndpoint != null }?.let {
                runCatching { SyncApi.unregisterPush(it) }
            }
        }
    }

    companion object {
        private const val TAG = "ClockPush"

        /** Idempotent: safe on every app open. First use saves the distributor
         *  (connector 3.x `register` silently no-ops until one is saved). */
        fun register(activity: android.app.Activity) {
            if (org.unifiedpush.android.connector.UnifiedPush.getDistributors(activity).isEmpty()) {
                Telemetry.event("push_no_distributor")
                return
            }
            org.unifiedpush.android.connector.UnifiedPush.tryUseCurrentOrDefaultDistributor(activity) { success ->
                if (!success) {
                    Telemetry.event("push_register_attempt", mapOf("ok" to false))
                    return@tryUseCurrentOrDefaultDistributor
                }
                org.unifiedpush.android.connector.UnifiedPush.register(
                    activity, messageForDistributor = "Clock"
                )
            }
        }
    }
}
