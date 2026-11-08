package com.bnyro.clock.sync

import android.content.Context
import android.util.Log
import com.bnyro.clock.App
import com.bnyro.clock.AppContainer
import com.bnyro.clock.domain.model.OccurrenceStates
import com.bnyro.clock.domain.usecase.CreateUpdateDeleteAlarmUseCase
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.util.services.RingingOccurrence
import com.bnyro.clock.util.services.ServiceKicker
import com.bnyro.clock.util.services.StopwatchService
import com.bnyro.clock.util.services.TimerService
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * The apply engine: docs that arrived from the server (sync response or push payload) are
 * checked against local LWW and, when they win, stored through the repositories and turned
 * into live behavior exactly like the matching local action would have.
 */
object SyncEngine {
    private const val TAG = "SyncEngine"

    /** A `ringing` occurrence older than this was never rung here: record it as missed. */
    private const val MISSED_GRACE_MS = 5 * 60_000L

    private class Applied {
        var timers = false
        var stopwatches = false
    }

    /** Result of [apply]: winning docs as acks, plus docs that threw while applying.
     * A non-zero [failed] must stop the caller from advancing the sync cursor,
     * or those docs are stranded past the cursor and never redelivered. */
    data class ApplyOutcome(val acks: List<SyncAck>, val failed: Int)

    /** Apply [docs] (any order); returns the ids that won and were stored, as `acks`. */
    suspend fun apply(context: Context, docs: List<JSONObject>): ApplyOutcome {
        val container = (context.applicationContext as App).container
        val applied = Applied()
        val acks = mutableListOf<SyncAck>()
        var failed = 0
        val sorted = docs.sortedBy { SyncDocs.TYPE_ORDER.indexOf(SyncDocs.meta(it).type) }

        for (doc in sorted) {
            val m = SyncDocs.meta(doc)
            if (m.id.isBlank()) continue
            runCatching {
                when (m.type) {
                    SyncDocs.ALARM -> applyAlarm(context, container, m, doc, acks)
                    SyncDocs.TIMER -> {
                        val repo = container.timerRepository
                        val local = repo.findByUuid(m.id)
                        if (wins(m, local?.updatedAt, local?.originDevice)) {
                            repo.saveRemote(SyncDocs.timerFromDoc(doc, local))
                            applied.timers = true
                            acks.add(SyncAck(m.type, m.id, m.updatedAt))
                        }
                    }
                    SyncDocs.STOPWATCH -> {
                        val repo = container.stopwatchRepository
                        val local = repo.findByUuid(m.id)
                        if (wins(m, local?.updatedAt, local?.originDevice)) {
                            repo.saveRemote(SyncDocs.stopwatchFromDoc(doc, local))
                            applied.stopwatches = true
                            acks.add(SyncAck(m.type, m.id, m.updatedAt))
                        }
                    }
                    SyncDocs.PRESET -> {
                        val repo = container.presetRepository
                        val local = repo.findByUuid(m.id)
                        if (wins(m, local?.updatedAt, local?.originDevice)) {
                            repo.saveRemote(SyncDocs.presetFromDoc(doc, local))
                            acks.add(SyncAck(m.type, m.id, m.updatedAt))
                        }
                    }
                    SyncDocs.WORLDCLOCK -> {
                        val repo = container.timezoneRepository
                        val local = repo.findByUuid(m.id)
                        if (wins(m, local?.updatedAt, local?.originDevice)) {
                            repo.saveRemote(SyncDocs.worldclockFromDoc(doc, local))
                            acks.add(SyncAck(m.type, m.id, m.updatedAt))
                        }
                    }
                    SyncDocs.OCCURRENCE -> applyOccurrence(context, container, m, doc, acks)
                }
            }.onFailure {
                // A cancelled worker must abort the whole apply: swallowing this
                // here let Runner.sync store the response cursor with nothing
                // applied, stranding every doc in that response forever
                // (WorkManager REPLACE cancels a running sync ~400 ms after app
                // open, when the push endpoint re-registers and re-requests).
                if (it is CancellationException) throw it
                failed++
                Log.w(TAG, "applying ${m.type}:${m.id.take(8)} failed", it)
                Telemetry.event("apply_fail", mapOf("type" to m.type, "error" to it.message))
            }
        }

        if (applied.timers) ensureTimerService(context)
        if (applied.stopwatches) ensureStopwatchService(context)
        Telemetry.event("apply", mapOf("docs" to docs.size, "applied" to acks.size, "failed" to failed))
        return ApplyOutcome(acks, failed)
    }

    /** Contract LWW: an incoming doc wins against the local row (null = unknown = accept). */
    private fun wins(incoming: SyncDocs.Meta, localUpdatedAt: Long?, localOrigin: String?): Boolean {
        val lu = localUpdatedAt ?: return true
        val lo = localOrigin.orEmpty()
        return incoming.updatedAt > lu || (incoming.updatedAt == lu && incoming.origin > lo)
    }

    private suspend fun applyAlarm(
        context: Context,
        container: AppContainer,
        m: SyncDocs.Meta,
        doc: JSONObject,
        acks: MutableList<SyncAck>
    ) {
        val repo = container.alarmRepository
        val local = repo.findByUuid(m.id)
        if (!wins(m, local?.updatedAt, local?.originDevice)) return
        val useCase = CreateUpdateDeleteAlarmUseCase(context, repo)
        useCase.applyRemoteAlarm(SyncDocs.alarmFromDoc(doc, local))
        acks.add(SyncAck(m.type, m.id, m.updatedAt))
    }

    private suspend fun applyOccurrence(
        context: Context,
        container: AppContainer,
        m: SyncDocs.Meta,
        doc: JSONObject,
        acks: MutableList<SyncAck>
    ) {
        val repo = container.occurrenceRepository
        val local = repo.findById(m.id)
        if (!wins(m, local?.updatedAt, local?.originDevice)) return
        val occurrence = SyncDocs.occurrenceFromDoc(doc, local)

        // A ring that started elsewhere and went stale before this phone saw it (or while it
        // was dead) never gets rung here: record it missed and tell the user silently.
        // `at` is a nominal instant (local wall clock, like every alarm instant).
        val ringingHere = RingingOccurrence.current
            ?.let { com.bnyro.clock.domain.model.OccurrenceEntity.idOf(it.alarmUuid, it.at) }
        if (occurrence.status == OccurrenceStates.RINGING &&
            occurrence.at < System.currentTimeMillis() - MISSED_GRACE_MS &&
            ringingHere != occurrence.id
        ) {
            val alarm = container.alarmRepository.findByUuid(occurrence.alarmId)
            if (alarm != null && !alarm.deleted) MissedNotifier.alarm(context, alarm)
            repo.saveRemote(occurrence)
            val stamp = repo.record(occurrence.alarmId, occurrence.at, OccurrenceStates.MISSED)
            acks.add(SyncAck(m.type, m.id, stamp))
            return
        }

        repo.saveRemote(occurrence)
        acks.add(SyncAck(m.type, m.id, m.updatedAt))
    }

    /** Timers live in TimerService; make sure it exists to project the change.
     * [ServiceKicker.kickTimer] tries a direct start and falls back to an exact-alarm hop
     * when a background start is refused. */
    private fun ensureTimerService(context: Context) {
        if (!TimerService.isAlive) ServiceKicker.kickTimer(context)
    }

    /** Same for stopwatches (StopwatchService projects the whole table). */
    private fun ensureStopwatchService(context: Context) {
        if (!StopwatchService.isAlive) ServiceKicker.kickStopwatch(context)
    }
}
