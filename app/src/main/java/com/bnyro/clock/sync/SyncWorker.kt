package com.bnyro.clock.sync

import android.content.Context
import android.media.RingtoneManager
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.bnyro.clock.App
import com.bnyro.clock.BuildConfig
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.util.Preferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Push dirty rows + acks, pull everything changed, apply it, store the cursor. Triggered by
 * local changes (debounced), push receipts, app open and a periodic fallback (~15 min).
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        runCatching { Runner.sync(applicationContext) }
            .fold({
                Result.success()
            }, { e ->
                // cancelled (e.g. REPLACE'd by a newer sync request) is not a
                // failure: rethrow so the result is ignored and nothing records
                // a bogus error state
                if (e is CancellationException) throw e
                Log.w(TAG, "sync failed", e)
                Telemetry.event("sync_fail", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
                recordError(applicationContext, e.message ?: e.javaClass.simpleName)
                if (runAttemptCount < 3) Result.retry() else Result.failure()
            })
    }

    companion object {
        private const val TAG = "SyncWorker"
        private const val UNIQUE = "clock-sync"
        private const val PERIODIC = "clock-sync-periodic"
        private const val DEBOUNCE_MS = 1_000L

        /** Debounced sync after a local change (or immediate for a push / app open).
         *
         * E2E builds (gradle property app.e2e) never sync: their local timers must not
         * reach the real clock-state, ring other devices via ntfy fan-out, or register
         * emulator push endpoints. Keyed on BuildConfig.E2E, NOT BuildConfig.DEBUG -
         * the release channel ships debug variants, so DEBUG is true on the phone. */
        fun request(context: Context, expedited: Boolean = false) {
            if (BuildConfig.E2E) return
            val wm = WorkManager.getInstance(context)
            // note: WorkRequest.Builder throws "Expedited jobs cannot be delayed" if a request
            // is both expedited and delayed, so expedited here just skips the debounce delay
            wm.enqueueUniqueWork(
                UNIQUE,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInitialDelay(
                        if (expedited) 0L else DEBOUNCE_MS,
                        TimeUnit.MILLISECONDS
                    )
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            )
            wm.enqueueUniquePeriodicWork(
                PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            )
            Telemetry.event("sync_requested", mapOf("expedited" to expedited))
        }

        private suspend fun recordError(context: Context, message: String) {
            val container = (context.applicationContext as App).container
            val state = container.syncDao.getState() ?: SyncState()
            container.syncDao.upsertState(
                state.copy(lastAttemptAt = SyncClock.now(), lastError = message.take(200))
            )
        }
    }

    /* ---- the round trip (also used by the push receiver's pull) ---- */

    internal object Runner {
        /** One push+pull; returns true on success. Shared with ClockPushService. */
        suspend fun sync(context: Context): Boolean {
            val container = (context.applicationContext as App).container
            val syncDao = container.syncDao
            val deviceId = SyncClock.load(syncDao)
            val state = syncDao.getState() ?: SyncState()
            val sentAt = System.currentTimeMillis()

            // 1. dirty rows -> docs, remembering their stamps so unchanged rows go clean
            val pushed = mutableListOf<Triple<String, String, Long>>() // type, id, updatedAt
            val docs = JSONArray()
            for (alarm in container.alarmRepository.getDirty()) {
                docs.put(SyncDocs.alarmToDoc(alarm, deviceId))
                pushed.add(Triple(SyncDocs.ALARM, alarm.uuid, alarm.updatedAt))
            }
            for (timer in container.timerRepository.getDirty()) {
                docs.put(SyncDocs.timerToDoc(timer, deviceId))
                pushed.add(Triple(SyncDocs.TIMER, timer.uuid, timer.updatedAt))
            }
            for (sw in container.stopwatchRepository.getDirty()) {
                docs.put(SyncDocs.stopwatchToDoc(sw, deviceId))
                pushed.add(Triple(SyncDocs.STOPWATCH, sw.id, sw.updatedAt))
            }
            for (preset in container.presetRepository.getDirty()) {
                docs.put(SyncDocs.presetToDoc(preset, deviceId))
                pushed.add(Triple(SyncDocs.PRESET, preset.uuid, preset.updatedAt))
            }
            for (zone in container.timezoneRepository.getDirty()) {
                docs.put(SyncDocs.worldclockToDoc(zone, deviceId))
                pushed.add(Triple(SyncDocs.WORLDCLOCK, zone.uuid, zone.updatedAt))
            }
            for (occurrence in container.occurrenceRepository.getDirty()) {
                docs.put(SyncDocs.occurrenceToDoc(occurrence, deviceId))
                pushed.add(Triple(SyncDocs.OCCURRENCE, occurrence.id, occurrence.updatedAt))
            }

            // 2. acks of everything applied from the last response / push
            val sentAcks = syncDao.getAcks()
            val acks = JSONArray()
            sentAcks.forEach {
                acks.put(JSONObject().put("type", it.type).put("id", it.id).put("updatedAt", it.updatedAt))
            }

            val body = JSONObject()
                .put("deviceId", deviceId)
                .putOpt("since", state.cursor)
                .put("device", deviceState(context))
                .put("docs", docs)
                .put("acks", acks)

            // 3. round trip; refresh the clock offset from the server Date of this exchange
            val response = SyncApi.sync(body)
            val midpoint = (sentAt + System.currentTimeMillis()) / 2
            SyncClock.offsetMs = response.optLong("serverTime", midpoint) - midpoint

            // 4. apply what came back, ack what applied. The cursor only advances
            // when every doc applied - a doc that threw would otherwise be
            // stranded past the cursor and never redelivered (it re-arrives on
            // the next sync instead, same as a worker cancelled mid-apply).
            val responseDocs = response.optJSONArray("docs") ?: JSONArray()
            val outcome = SyncEngine.apply(
                context,
                (0 until responseDocs.length()).map { responseDocs.optJSONObject(it) }
            )
            for (ack in outcome.acks) syncDao.addAck(ack)

            // 5. rows we pushed whose stamp is still ours are clean; acks were delivered.
            // (A newer local write changed updatedAt, so the guard skips it; a rejected row's
            // winner was applied in step 4 and already sits clean in the table.)
            for ((type, id, stamp) in pushed) {
                when (type) {
                    SyncDocs.ALARM -> container.alarmRepository.markClean(id, stamp)
                    SyncDocs.TIMER -> container.timerRepository.markClean(id, stamp)
                    SyncDocs.STOPWATCH -> container.stopwatchRepository.markClean(id, stamp)
                    SyncDocs.PRESET -> container.presetRepository.markClean(id, stamp)
                    SyncDocs.WORLDCLOCK -> container.timezoneRepository.markClean(id, stamp)
                    else -> container.occurrenceRepository.markClean(id, stamp)
                }
            }
            // acks that went out with this request are delivered; new ones (from step 4) stay
            for (ack in sentAcks) syncDao.removeAck(ack.type, ack.id, ack.updatedAt)

            // 6. keep the push endpoint registered with the server (only when it changed)
            state.pushEndpoint?.takeIf { it.isNotBlank() }?.let { endpoint ->
                val registered = Preferences.instance.getString(Preferences.pushEndpointRegisteredKey, null)
                if (registered != endpoint) {
                    SyncApi.registerPush(deviceId, endpoint)
                    Preferences.edit { putString(Preferences.pushEndpointRegisteredKey, endpoint) }
                }
            }

            syncDao.upsertState(
                state.copy(
                    cursor = if (outcome.failed == 0)
                        response.optString("cursor").takeIf { it.isNotBlank() }
                    else
                        state.cursor,
                    offsetMs = SyncClock.offsetMs,
                    lastSyncedAt = SyncClock.now(),
                    lastAttemptAt = SyncClock.now(),
                    lastError = if (outcome.failed == 0) null
                    else "${outcome.failed} doc(s) failed to apply; cursor held"
                )
            )
            Telemetry.event(
                "sync",
                mapOf(
                    "pushed" to pushed.size,
                    "pulled" to responseDocs.length(),
                    "applied" to outcome.acks.size,
                    "failed" to outcome.failed
                )
            )

            val stale = (state.lastSyncedAt ?: 0L) < SyncClock.now() - 24 * 3600_000L
            if (state.cursor == null || stale) purgeOld(context)
            return true
        }

        private fun deviceState(context: Context): JSONObject {
            val ringtones = runCatching {
                val cursor = RingtoneManager(context).cursor
                val out = JSONArray()
                while (cursor.moveToNext()) {
                    val name = cursor.getString(RingtoneManager.TITLE_COLUMN_INDEX) ?: continue
                    val uri = cursor.getString(RingtoneManager.URI_COLUMN_INDEX) ?: continue
                    val id = cursor.getString(RingtoneManager.ID_COLUMN_INDEX) ?: continue
                    out.put(JSONObject().put("name", name).put("uri", "$uri/$id"))
                }
                out
            }.getOrDefault(JSONArray())

            return JSONObject()
                .put("deviceId", SyncClock.deviceIdOrEmpty)
                .put("tz", TimeZone.getDefault().id)
                .put(
                    "firstDayOfWeek",
                    java.time.temporal.WeekFields.of(Locale.getDefault()).firstDayOfWeek.value
                )
                .put(
                    "preAlarmLeadMin",
                    Preferences.instance.getInt(
                        Preferences.preAlarmLeadMinutesKey,
                        com.bnyro.clock.util.AlarmHelper.DEFAULT_PRE_ALARM_LEAD_MINUTES
                    )
                )
                .put("ringtones", ringtones)
                .put("appVersion", BuildConfig.VERSION_NAME)
        }

        private suspend fun purgeOld(context: Context) {
            val container = (context.applicationContext as App).container
            val before = SyncClock.now() - SyncConfig.RETENTION_MS
            container.alarmRepository.purgeTombstones(before)
            container.timerRepository.purgeTombstones(before)
            container.presetRepository.purgeTombstones(before)
            container.timezoneRepository.purgeTombstones(before)
            container.occurrenceRepository.purgeOld(before)
        }
    }
}
