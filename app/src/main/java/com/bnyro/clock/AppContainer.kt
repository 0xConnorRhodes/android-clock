package com.bnyro.clock

import com.bnyro.clock.data.database.AppDatabase
import com.bnyro.clock.domain.repository.AlarmRepository
import com.bnyro.clock.domain.repository.OccurrenceRepository
import com.bnyro.clock.domain.repository.PresetRepository
import com.bnyro.clock.domain.repository.StopwatchRepository
import com.bnyro.clock.domain.repository.TimerRepository
import com.bnyro.clock.domain.repository.TimezoneRepository

class AppContainer(database: AppDatabase) {
    /** Called after every local write that has to reach the server; [App] points it at the sync scheduler. */
    var onLocalChange: () -> Unit = {}
    private val notifyLocalChange: () -> Unit = { onLocalChange() }

    val syncDao by lazy { database.syncDao() }

    val alarmRepository: AlarmRepository by lazy {
        AlarmRepository(database.alarmsDao(), syncDao, notifyLocalChange)
    }
    val timezoneRepository: TimezoneRepository by lazy {
        TimezoneRepository(database.timeZonesDao(), syncDao, notifyLocalChange)
    }
    val timerRepository: TimerRepository by lazy {
        // Timers are app-local since v30: no sync dao, no local-change poke.
        TimerRepository(database.timersDao())
    }
    val stopwatchRepository: StopwatchRepository by lazy {
        StopwatchRepository(database.stopwatchDao(), syncDao, notifyLocalChange)
    }
    val presetRepository: PresetRepository by lazy {
        PresetRepository(database.presetsDao(), syncDao, notifyLocalChange)
    }
    val occurrenceRepository: OccurrenceRepository by lazy {
        OccurrenceRepository(database.occurrencesDao(), syncDao, notifyLocalChange)
    }
}
