package com.bnyro.clock.presentation.screens.stopwatch.model

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bnyro.clock.App
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.repository.StopwatchRepository
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.util.services.ServiceKicker
import com.bnyro.clock.util.services.StopwatchService
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Multi-stopwatch view model: observes the (synced) stopwatch table directly instead of the
 * service - every action is a repository write the service projects. [rows] holds every live
 * (non-deleted) stopwatch; a row that is idle has been stopped/reset.
 */
class StopwatchModel(application: Application) : AndroidViewModel(application) {
    private val repository: StopwatchRepository by lazy {
        (application as App).container.stopwatchRepository
    }

    val rows: StateFlow<List<StopwatchEntity>> = repository.stream()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The legacy unnamed singleton row, when it exists. */
    fun defaultRow(): StopwatchEntity? = rows.value.firstOrNull { it.id == StopwatchEntity.ID }

    /**
     * Ring (single big stopwatch) UI iff the legacy unnamed default is the only row that
     * exists - running, paused or freshly reset. Everything else shows the list UI.
     */
    fun ringMode(): Boolean {
        val all = rows.value
        return all.isEmpty() || (all.size == 1 && all.first().id == StopwatchEntity.ID)
    }

    fun newId(): String = java.util.UUID.randomUUID().toString()

    /** Start (or resume) a stopwatch. [label] names it; null/blank = unnamed. */
    fun start(context: Context, label: String?, id: String = newId()) {
        val now = System.currentTimeMillis()
        viewModelScope.launch {
            val row = repository.findByUuid(id)
            val next = when {
                row == null -> StopwatchEntity(
                    id = id,
                    label = label?.takeIf { it.isNotBlank() },
                    state = StopwatchStates.RUNNING,
                    startedAt = now,
                    sortOrder = repository.nextSortOrder()
                )
                row.state == StopwatchStates.PAUSED -> row.copy(
                    state = StopwatchStates.RUNNING,
                    startedAt = now
                )
                row.state == StopwatchStates.IDLE -> row.copy(
                    state = StopwatchStates.RUNNING,
                    startedAt = now,
                    accumulatedMs = 0,
                    laps = ""
                )
                else -> return@launch // already running
            }
            save(context, next)
        }
    }

    fun pauseResume(context: Context, id: String) {
        viewModelScope.launch {
            val row = repository.findByUuid(id) ?: return@launch
            val next = when (row.state) {
                StopwatchStates.RUNNING -> row.copy(
                    state = StopwatchStates.PAUSED,
                    startedAt = null,
                    accumulatedMs = row.elapsed(System.currentTimeMillis())
                )
                StopwatchStates.PAUSED -> row.copy(
                    state = StopwatchStates.RUNNING,
                    startedAt = System.currentTimeMillis()
                )
                else -> return@launch
            }
            save(context, next)
        }
    }

    fun lap(context: Context, id: String) {
        viewModelScope.launch {
            val row = repository.findByUuid(id) ?: return@launch
            if (row.state == StopwatchStates.IDLE) return@launch
            save(context, row.copy(laps = StopwatchEntity.lapsToString(
                StopwatchEntity.lapsFromString(row.laps) + row.elapsed(System.currentTimeMillis())
            )))
        }
    }

    /** Stop = remove the stopwatch (tombstone, like the API's `stop`). */
    fun stop(context: Context, id: String) {
        viewModelScope.launch {
            val row = repository.findByUuid(id) ?: return@launch
            save(
                context,
                row.copy(state = StopwatchStates.IDLE, startedAt = null, deleted = true)
            )
        }
    }

    /** Legacy behavior for the unnamed default: reset back to a fresh idle row. */
    fun reset(context: Context, id: String) {
        viewModelScope.launch {
            val row = repository.findByUuid(id) ?: return@launch
            save(
                context,
                row.copy(state = StopwatchStates.IDLE, startedAt = null, accumulatedMs = 0, laps = "")
            )
        }
    }

    /**
     * Persist a new list order after a drag. [from]/[to] are indices in the
     * currently displayed (sortOrder) list; the moved row becomes the live
     * activity when dragged to index 0.
     */
    fun reorder(from: Int, to: Int) {
        if (from == to) return
        viewModelScope.launch {
            val list = repository.getAll().toMutableList()
            if (from !in list.indices || to !in list.indices) return@launch
            val item = list.removeAt(from)
            list.add(to, item)
            val stamp = SyncClock.now()
            list.forEachIndexed { i, row ->
                if (row.sortOrder != i) {
                    repository.saveLocal(row.copy(sortOrder = i, updatedAt = stamp))
                }
            }
        }
    }

    private suspend fun save(context: Context, row: StopwatchEntity) {
        repository.saveLocal(row.copy(updatedAt = SyncClock.now()))
        // make sure the projection service is alive to show the notification
        if (!StopwatchService.isAlive) ServiceKicker.kickStopwatch(context)
    }
}
