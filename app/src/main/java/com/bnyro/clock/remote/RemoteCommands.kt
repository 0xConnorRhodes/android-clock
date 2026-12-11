package com.bnyro.clock.remote

import android.content.Context
import android.util.Log
import com.bnyro.clock.App
import com.bnyro.clock.AppContainer
import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.TimerEntity
import com.bnyro.clock.domain.model.TimerStates
import com.bnyro.clock.domain.usecase.CreateUpdateDeleteAlarmUseCase
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.sync.SyncWorker
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.util.services.ServiceKicker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Why a remote command failed. The raw message goes to the failure
 *  notification and logcat verbatim (no sanitizing). */
class RemoteCommandException(message: String) : Exception(message)

/**
 * Executes one remote command (the `cmd` JSON string extra the launcher
 * delivers to [RemoteCommandReceiver]) against the local Room tables, the
 * same write path a UI tap takes: repositories stamp + mark dirty, the
 * timer/stopwatch services project the change, and the next sync pushes
 * it to the server. This replaced the old trigger route (REST writes on
 * api.example.invalid/clock + the UnifiedPush wake).
 *
 * Every command returns Unit or throws [RemoteCommandException]; the
 * caller shows the raw reason. Identifiers (timer/alarm uuid, stopwatch
 * id) may be any unique prefix, case-insensitive, resolved against the
 * local tables - the same rule scripts/agents used over the API.
 */
object RemoteCommands {

    private const val DEFAULT_TIMER_ADD_MS = 60_000L
    private const val TAG = "RemoteCommands"

    // -- lag compensation (originMs) ----------------------------------------

    /** How far the converted origin may sit in the future and still anchor
     *  (offset-measurement noise between server and phone frames). */
    private const val ORIGIN_FUTURE_TOLERANCE_MS = 5_000L

    /** Origins older than this are unusable (clock skew, stale queue) -
     *  anchor at execution time instead. */
    private const val ORIGIN_MAX_AGE_MS = 24 * 60 * 60_000L

    /** A cmdId blocks redelivery for this long. */
    private const val CMD_ID_TTL_MS = 24 * 60 * 60_000L

    /**
     * Lag compensation: a command that carries `originMs` (epoch ms in the
     * SERVER frame, stamping when it was GIVEN - the agent's clock CLI sends
     * it) anchors its measured instants there instead of at the execution
     * instant, so relay/processing/cold-start delay stops shifting timers
     * late and stopwatches under-reading. NO cap on the compensation: lag
     * beyond the duration rings/reads immediately, that is the intended
     * outcome. Absent originMs = today's behavior, exactly.
     *
     * Returns the phone-local anchor instant, or null when the command must
     * anchor at execution time (absent origin, or an origin that failed
     * validation - future/stale/unparsable - recorded in telemetry). Emits
     * the per-command `remote_command` lag record either way; this is the
     * deterministic record the agent reads back from the telemetry database.
     */
    private fun resolveAnchor(action: String, cmd: JSONObject): Long? {
        if (!cmd.has("originMs") || cmd.isNull("originMs")) return null
        val originMs = cmd.optLong("originMs", Long.MIN_VALUE)
        val executedAt = SyncClock.now()
        var anchored: Long? = null
        var fallback: String? = null
        if (originMs == Long.MIN_VALUE) {
            fallback = "originMs unparsable"
        } else {
            val local = SyncClock.toLocal(originMs)
            val now = System.currentTimeMillis()
            when {
                local > now + ORIGIN_FUTURE_TOLERANCE_MS -> fallback = "future origin"
                local < now - ORIGIN_MAX_AGE_MS -> fallback = "stale origin"
                else -> anchored = local
            }
        }
        val payload = mutableMapOf<String, Any?>(
            "action" to action,
            "executedAt" to executedAt,
            "anchored" to (anchored != null),
            "fallback" to fallback,
        )
        if (originMs != Long.MIN_VALUE) {
            payload["originMs"] = originMs // server frame, as received
            payload["lagMs"] = executedAt - originMs
        } else {
            payload["originMs"] = cmd.opt("originMs")?.toString()
        }
        Telemetry.event("remote_command", payload)
        return anchored
    }

    /**
     * cmdId dedupe: a second delivery of a cmdId seen in the last 24 h is
     * ignored (at-least-once broadcast delivery). Consumed on first
     * processing attempt, success or failure - the agent's CLI issues a new
     * cmdId per logical command. Inert today: nothing sends cmdId yet.
     * SharedPreferences is the whole store: durable across process death,
     * no schema, pruned on every check.
     */
    private fun duplicateCmdId(context: Context, cmd: JSONObject): Boolean {
        val cmdId = cmd.optStringOrNull("cmdId") ?: return false
        val prefs = context.getSharedPreferences("remote_cmd_ids", Context.MODE_PRIVATE)
        synchronized(prefs) {
            val cutoff = System.currentTimeMillis() - CMD_ID_TTL_MS
            val stale = prefs.all.filterValues { (it as? Long ?: 0L) < cutoff }.keys
            if (stale.isNotEmpty()) {
                val edit = prefs.edit()
                stale.forEach { edit.remove(it) }
                edit.apply()
            }
            if (prefs.contains(cmdId)) {
                Log.i(TAG, "duplicate cmdId $cmdId ignored")
                return true
            }
            prefs.edit().putLong(cmdId, System.currentTimeMillis()).apply()
            return false
        }
    }

    /** Short human summary of a command (the action), for logs. */
    fun summary(cmdJson: String): String =
        runCatching { org.json.JSONObject(cmdJson).optString("action", "?") }.getOrDefault("?")

    /** The activity entry: parse, apply, then poke an expedited sync (the
     *  change is already applied - a broken sync enqueue must never crash
     *  the trampoline or lose the command; WorkManager is uninitialized in
     *  some phone processes (app_init_fail telemetry since 2026-11-08), and
     *  the IllegalStateException from getInstance() used to kill the
     *  activity after the timer was already stored). E2E builds never sync -
     *  request() no-ops there. */
    suspend fun execute(context: Context, cmdJson: String) = withContext(Dispatchers.IO) {
        val app = context.applicationContext as App
        apply(context, app.container, cmdJson)
        try {
            SyncWorker.request(context, expedited = true)
        } catch (e: Exception) {
            // The next periodic sync (armed by a healthy process) still pushes
            // the change; log + telemetry, never crash the caller.
            Telemetry.event("remote_sync_poke_fail", mapOf("error" to (e.message ?: e.javaClass.simpleName)))
            Log.w(TAG, "post-command sync request failed: ${e.message}")
        }
    }

    /** Parse and run one command against [container]. Throws
     *  [RemoteCommandException] with the raw reason on refusal. Test seam:
     *  the executor without the sync side effect. */
    suspend fun apply(context: Context, container: AppContainer, cmdJson: String) = withContext(Dispatchers.IO) {
        val cmd = try {
            JSONObject(cmdJson)
        } catch (e: Exception) {
            throw RemoteCommandException("malformed cmd: ${e.message ?: e.javaClass.simpleName}")
        }
        val action = cmd.optString("action", "")
        if (action.isBlank()) throw RemoteCommandException("cmd needs an action")
        if (duplicateCmdId(context, cmd)) return@withContext
        try {
            run(context, container, action, cmd)
        } catch (e: RemoteCommandException) {
            throw e
        } catch (e: Exception) {
            throw RemoteCommandException(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun run(context: Context, container: AppContainer, action: String, cmd: JSONObject) {
        when (action) {
            "timer_create" -> timerCreate(context, container, cmd)
            "timer_pause" -> timerPause(context, container, cmd)
            "timer_resume" -> timerResume(context, container, cmd)
            "timer_add" -> timerAdd(context, container, cmd)
            "timer_cancel" -> timerCancel(context, container, cmd)

            "alarm_create" -> alarmCreate(context, container, cmd)
            "alarm_enable" -> alarmSetEnabled(context, container, cmd, true)
            "alarm_disable" -> alarmSetEnabled(context, container, cmd, false)
            "alarm_skip" -> alarmSkip(context, container, cmd)
            "alarm_delete" -> alarmDelete(context, container, cmd)

            "stopwatch_start" -> stopwatchStart(context, container, cmd)
            "stopwatch_pause" -> stopwatchAction(context, container, cmd, "pause")
            "stopwatch_resume" -> stopwatchAction(context, container, cmd, "resume")
            "stopwatch_lap" -> stopwatchAction(context, container, cmd, "lap")
            "stopwatch_reset" -> stopwatchAction(context, container, cmd, "reset")
            "stopwatch_stop" -> stopwatchAction(context, container, cmd, "stop")

            "sync" -> Unit // the expedited sync below is the whole command

            else -> throw RemoteCommandException("unknown action: $action")
        }
    }

    // -- timers ------------------------------------------------------------

    private suspend fun timerCreate(context: Context, container: AppContainer, cmd: JSONObject) {
        val durationMs = when {
            cmd.has("durationMs") -> cmd.getLong("durationMs")
            cmd.has("seconds") -> cmd.getLong("seconds") * 1000
            else -> throw RemoteCommandException("durationMs or seconds required")
        }
        if (durationMs <= 0) throw RemoteCommandException("duration must be positive")
        val start = cmd.optBoolean("start", true)
        val now = System.currentTimeMillis()
        // Anchored countdown: runs from when the command was GIVEN, no cap
        // on the compensation. An end already in the past clamps to now -
        // the ring cannot happen in the past, and TimerService.restore turns
        // a RUNNING row older than MISSED_GRACE_MS into a SILENT missed
        // notification, while endsAt≈now expires at once, audibly.
        val localOrigin = resolveAnchor("timer_create", cmd)
        val endsAt = when {
            !start -> null
            localOrigin == null -> now + durationMs
            else -> maxOf(now, localOrigin + durationMs)
        }
        container.timerRepository.saveLocal(
            TimerEntity(
                uuid = UUID.randomUUID().toString(),
                // Same id scheme the UI timer picker uses (TimerModel.startTimer).
                localId = (now % Int.MAX_VALUE).toInt(),
                label = cmd.optStringOrNull("label"),
                durationMs = durationMs,
                state = if (start) TimerStates.RUNNING else TimerStates.PAUSED,
                endsAt = endsAt,
                remainingMs = if (start) null else durationMs,
                // Remote-created timers vibrate by default; an explicit
                // "vibrate": false in the command JSON turns it off.
                vibrate = cmd.optBoolean("vibrate", true),
                updatedAt = SyncClock.now(),
            ),
        )
        ServiceKicker.kickTimer(context)
    }

    private suspend fun timerPause(context: Context, container: AppContainer, cmd: JSONObject) {
        val now = System.currentTimeMillis()
        mutateTimer(context, container, cmd) { timer ->
            if (timer.state != TimerStates.RUNNING) return@mutateTimer timer
            timer.copy(
                state = TimerStates.PAUSED,
                remainingMs = maxOf(0, (timer.endsAt ?: now) - now),
                endsAt = null,
            )
        }
    }

    private suspend fun timerResume(context: Context, container: AppContainer, cmd: JSONObject) {
        val now = System.currentTimeMillis()
        mutateTimer(context, container, cmd) { timer ->
            if (timer.state != TimerStates.PAUSED) return@mutateTimer timer
            timer.copy(
                state = TimerStates.RUNNING,
                endsAt = now + (timer.remainingMs ?: 0),
                remainingMs = null,
            )
        }
    }

    private suspend fun timerAdd(context: Context, container: AppContainer, cmd: JSONObject) {
        val now = System.currentTimeMillis()
        val add = if (cmd.has("ms")) cmd.getLong("ms") else DEFAULT_TIMER_ADD_MS
        mutateTimer(context, container, cmd) { timer ->
            when {
                timer.state == TimerStates.RUNNING && (timer.endsAt ?: 0) > now ->
                    timer.copy(endsAt = timer.endsAt!! + add)
                timer.state == TimerStates.PAUSED ->
                    timer.copy(remainingMs = (timer.remainingMs ?: 0) + add)
                // ringing, or overdue while the process was dead: restart from now
                else -> timer.copy(
                    state = TimerStates.RUNNING,
                    endsAt = now + add,
                    remainingMs = null,
                )
            }
        }
    }

    private suspend fun timerCancel(context: Context, container: AppContainer, cmd: JSONObject) {
        mutateTimer(context, container, cmd) { it.copy(deleted = true) }
    }

    /** Resolve (exact uuid or unique prefix, non-deleted), apply, persist when changed. */
    private suspend fun mutateTimer(
        context: Context,
        container: AppContainer,
        cmd: JSONObject,
        op: (TimerEntity) -> TimerEntity,
    ) {
        val timer = resolveTimer(container, cmd.requireId())
        val updated = op(timer)
        if (updated != timer) {
            // saveLocal does not stamp: the fresh updatedAt IS the change,
            // and TimerService reconciles only strictly-newer rows
            container.timerRepository.saveLocal(updated.copy(updatedAt = SyncClock.now()))
            ServiceKicker.kickTimer(context)
        }
    }

    /** Resolve a timer ref: exact uuid or unique case-insensitive prefix of
     *  the uuid OR the label - since 2026-11-15 timers are app-local (the
     *  server no longer tracks them), so the caller (the agent) can no longer
     *  resolve ids against a server read and must be able to say "pause
     *  pasta". Label prefixes run case-insensitively; ambiguity still
     *  refuses with the match count. */
    private suspend fun resolveTimer(container: AppContainer, id: String): TimerEntity {
        val ref = id.lowercase()
        val hits = container.timerRepository.getAll()
            .filter { !it.deleted }
            .filter {
                it.uuid.lowercase().startsWith(ref) ||
                    it.label?.lowercase()?.startsWith(ref) == true
            }
        return resolveHits("timer", id, hits) { it.uuid }
    }

    // -- alarms --------------------------------------------------------------

    private suspend fun alarmCreate(context: Context, container: AppContainer, cmd: JSONObject) {
        if (!cmd.has("time")) throw RemoteCommandException("time (ms since local midnight) is required")
        val time = cmd.getLong("time")
        if (time < 0 || time >= 24 * 60 * 60_000L) {
            throw RemoteCommandException("time must be 0..<24h in ms since local midnight")
        }
        val days = cmd.optJSONArrayOrNull("days")?.let { arr ->
            (0 until arr.length()).map { arr.optInt(it) }.ifEmpty { null }
        }
        val alarm = Alarm(
            time = time,
            label = cmd.optStringOrNull("label"),
            enabled = cmd.optBoolean("enabled", true),
            days = days ?: listOf(0, 1, 2, 3, 4, 5, 6),
            endOccurrences = if (cmd.has("endOccurrences")) cmd.optInt("endOccurrences") else null,
            snoozeMinutes = cmd.optInt("snoozeMinutes", 10),
        )
        // One-shot semantics live in the caller: the clock skill sends
        // endOccurrences=1 (rings once, then self-disables); recurring
        // alarms name their days.
        CreateUpdateDeleteAlarmUseCase(context, container.alarmRepository).createAlarm(alarm)
    }

    private suspend fun alarmSetEnabled(
        context: Context,
        container: AppContainer,
        cmd: JSONObject,
        enabled: Boolean,
    ) {
        val alarm = resolveAlarm(container, cmd.requireId())
        CreateUpdateDeleteAlarmUseCase(context, container.alarmRepository)
            .updateAlarm(alarm.copy(enabled = enabled))
    }

    private suspend fun alarmSkip(context: Context, container: AppContainer, cmd: JSONObject) {
        val alarm = resolveAlarm(container, cmd.requireId())
        CreateUpdateDeleteAlarmUseCase(context, container.alarmRepository).dismissUpcomingAlarm(alarm)
    }

    private suspend fun alarmDelete(context: Context, container: AppContainer, cmd: JSONObject) {
        val alarm = resolveAlarm(container, cmd.requireId())
        CreateUpdateDeleteAlarmUseCase(context, container.alarmRepository).deleteAlarm(alarm)
    }

    private suspend fun resolveAlarm(container: AppContainer, id: String): Alarm {
        val ref = id.lowercase()
        val hits = container.alarmRepository.getAlarms()
            .filter { it.uuid.lowercase().startsWith(ref) }
        return resolveHits("alarm", id, hits) { it.uuid }
    }

    // -- stopwatches -----------------------------------------------------------

    private suspend fun stopwatchStart(context: Context, container: AppContainer, cmd: JSONObject) {
        val label = cmd.optStringOrNull("label")
        val now = System.currentTimeMillis()
        // Anchored run: elapsed counts from when the command was GIVEN (all
        // three start shapes below). updatedAt stays a fresh stamp - never
        // backdate the LWW key (learnings/remote-writes-must-restamp-updatedat.md).
        val startedAt = resolveAnchor("stopwatch_start", cmd) ?: now
        val entity = if (label == null) {
            // No name: the legacy unnamed default (fixed id), API semantics:
            // idle starts fresh, paused resumes, running is a no-op.
            val existing = container.stopwatchRepository.findByUuid(StopwatchEntity.ID)
            when (existing?.state) {
                StopwatchStates.RUNNING -> return
                StopwatchStates.PAUSED -> existing.copy(
                    state = StopwatchStates.RUNNING, startedAt = startedAt, updatedAt = SyncClock.now())
                else -> newStopwatch(StopwatchEntity.ID, null, container, startedAt)
            }
        } else {
            val clash = container.stopwatchRepository.getAll()
                .any { (it.label ?: "").lowercase() == label.lowercase() }
            if (clash) throw RemoteCommandException("stopwatch name $label is already in use")
            newStopwatch(UUID.randomUUID().toString(), label, container, startedAt)
        }
        container.stopwatchRepository.saveLocal(entity)
        ServiceKicker.kickStopwatch(context)
    }

    private suspend fun newStopwatch(
        id: String,
        label: String?,
        container: AppContainer,
        startedAt: Long,
    ): StopwatchEntity = StopwatchEntity(
        id = id,
        label = label,
        state = StopwatchStates.RUNNING,
        startedAt = startedAt,
        sortOrder = container.stopwatchRepository.nextSortOrder(),
        updatedAt = SyncClock.now(),
    )

    private suspend fun stopwatchAction(
        context: Context,
        container: AppContainer,
        cmd: JSONObject,
        action: String,
    ) {
        if (action == "stop" && !cmd.has("ref")) {
            // Stopping the unnamed default was never a thing (the legacy
            // API endpoint had no stop; reset is its remove-shape).
            throw RemoteCommandException("stopwatch stop needs a ref (id or name); use reset for the default")
        }
        val ref = cmd.optStringOrNull("ref")
        val stopwatch = if (ref == null) {
            container.stopwatchRepository.findByUuid(StopwatchEntity.ID)
        } else {
            resolveStopwatch(container, ref)
        }
        val now = System.currentTimeMillis()
        // Missing base row: an idle phantom, exactly what the API's
        // stopwatch_action operated on (a lap/reset against it stays a
        // no-op; a start creates the row).
        val base = stopwatch ?: StopwatchEntity(id = ref ?: StopwatchEntity.ID)
        val updated = when (action) {
            "pause" ->
                if (base.state == StopwatchStates.RUNNING) base.copy(
                    state = StopwatchStates.PAUSED,
                    accumulatedMs = base.elapsed(now),
                    startedAt = null,
                ) else base
            "resume" ->
                if (base.state == StopwatchStates.PAUSED) base.copy(
                    state = StopwatchStates.RUNNING,
                    startedAt = now,
                ) else base
            "lap" ->
                if (base.state == StopwatchStates.IDLE) base else base.copy(
                    laps = StopwatchEntity.lapsToString(
                        StopwatchEntity.lapsFromString(base.laps) + base.elapsed(now),
                    ),
                )
            "reset" -> base.copy(
                state = StopwatchStates.IDLE,
                startedAt = null,
                accumulatedMs = 0,
                laps = "",
            )
            "stop" -> base.copy(
                state = StopwatchStates.IDLE,
                startedAt = null,
                deleted = true,
            )
            else -> throw RemoteCommandException("unknown stopwatch action: $action")
        }
        if (updated != base) {
            container.stopwatchRepository.saveLocal(updated.copy(updatedAt = SyncClock.now()))
            ServiceKicker.kickStopwatch(context)
        }
    }

    private suspend fun resolveStopwatch(container: AppContainer, ref: String): StopwatchEntity {
        val byId = container.stopwatchRepository.findByUuid(ref)
        if (byId != null) return byId
        val refLower = ref.lowercase()
        val hits = container.stopwatchRepository.getAll()
            .filter { (it.label ?: "").lowercase() == refLower }
        return resolveHits("stopwatch", ref, hits) { it.id }
    }

    // -- shared helpers ----------------------------------------------------------

    private fun <T> resolveHits(kind: String, ref: String, hits: List<T>, id: (T) -> String): T =
        when (hits.size) {
            0 -> throw RemoteCommandException("$kind $ref not found")
            1 -> hits[0]
            else -> throw RemoteCommandException(
                "ambiguous $kind id $ref: ${hits.size} matches (${hits.joinToString(", ") { id(it).take(8) }})",
            )
        }

    private fun JSONObject.requireId(): String =
        optStringOrNull("id") ?: throw RemoteCommandException("id is required")

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key, "").ifBlank { null }
    }

    private fun JSONObject.optJSONArrayOrNull(key: String): JSONArray? {
        if (!has(key) || isNull(key)) return null
        return optJSONArray(key)
    }
}
