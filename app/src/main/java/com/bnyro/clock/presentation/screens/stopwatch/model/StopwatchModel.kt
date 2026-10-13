package com.bnyro.clock.presentation.screens.stopwatch.model

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import com.bnyro.clock.domain.model.TimeObject
import com.bnyro.clock.domain.model.WatchState
import com.bnyro.clock.util.TimeHelper
import com.bnyro.clock.util.services.StopwatchService

class StopwatchModel : ViewModel() {
    /**
     * List of laps with overall time <> lap time
     */
    val rememberedTimeStamps = mutableStateListOf<Pair<TimeObject, TimeObject>>()
    var currentPosition by mutableLongStateOf(0L)
    var state: WatchState by mutableStateOf(WatchState.IDLE)

    private fun startStopwatch(context: Context) {
        val intent = Intent(context, StopwatchService::class.java)
        ContextCompat.startForegroundService(context, intent)

        rememberedTimeStamps.clear()
        val startIntent = Intent(StopwatchService.STOPWATCH_INTENT_ACTION).setPackage(context.packageName).putExtra(
            StopwatchService.ACTION_EXTRA_KEY,
            StopwatchService.ACTION_START
        )
        context.sendBroadcast(startIntent)
    }

    fun onLapClicked(context: Context) {
        val overallTime = TimeHelper.millisToTime(currentPosition.toLong())
        if (rememberedTimeStamps.isNotEmpty()) {
            val lastLap = rememberedTimeStamps.last()
            rememberedTimeStamps.add(Pair(overallTime, overallTime - lastLap.first))
        } else {
            rememberedTimeStamps.add(Pair(overallTime, overallTime))
        }
        // laps live in the (synced) stopwatch row; the service echoes them back via setLaps
        val lapIntent = Intent(StopwatchService.STOPWATCH_INTENT_ACTION).setPackage(context.packageName).putExtra(
            StopwatchService.ACTION_EXTRA_KEY,
            StopwatchService.ACTION_LAP
        )
        context.sendBroadcast(lapIntent)
    }

    /** Rebuild the lap list from the service's lap totals (local or synced from elsewhere). */
    fun setLaps(laps: List<Long>) {
        val stamps = laps.mapIndexed { index, total ->
            val overall = TimeHelper.millisToTime(total)
            val previous = laps.getOrNull(index - 1)?.let { TimeHelper.millisToTime(it) }
            Pair(overall, if (previous == null) overall else overall - previous)
        }
        rememberedTimeStamps.clear()
        rememberedTimeStamps.addAll(stamps)
    }

    fun pauseResumeStopwatch(context: Context) {
        when (state) {
            WatchState.IDLE -> startStopwatch(context)
            else -> {
                val pauseResumeIntent = Intent(StopwatchService.STOPWATCH_INTENT_ACTION).setPackage(context.packageName).putExtra(
                    StopwatchService.ACTION_EXTRA_KEY,
                    StopwatchService.ACTION_PAUSE_RESUME
                )
                context.sendBroadcast(pauseResumeIntent)
            }
        }
    }

    fun stopStopwatch(context: Context) {
        val stopIntent = Intent(StopwatchService.STOPWATCH_INTENT_ACTION).setPackage(context.packageName).putExtra(
            StopwatchService.ACTION_EXTRA_KEY,
            StopwatchService.ACTION_STOP
        )
        context.sendBroadcast(stopIntent)
    }
}
