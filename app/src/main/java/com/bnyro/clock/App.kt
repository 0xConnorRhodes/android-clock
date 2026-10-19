package com.bnyro.clock

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import com.bnyro.clock.data.database.AppDatabase
import com.bnyro.clock.domain.model.PersistentTimer
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.sync.SyncWorker
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.util.AlarmHelper
import com.bnyro.clock.util.NotificationHelper
import com.bnyro.clock.util.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class App : Application() {
    lateinit var container: AppContainer
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    //should work for android 6 OR all higher
    private val safeContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            createDeviceProtectedStorageContext()
        } else {
            this
        }
    }
    private val database by lazy {
        AppDatabase.getDatabase(safeContext)
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            migrateToDeviceProtectedStorage()
        }

        Preferences.init(safeContext)

        NotificationHelper.createStaticNotificationChannels(this)

        Telemetry.init(this)

        container = AppContainer(database)
        // every local write lands here (via the repositories) -> debounced sync
        container.onLocalChange = { SyncWorker.request(this) }

        appScope.launch {
            // runCatching: a failed Room migration must not crash-loop the app at launch
            runCatching {
                SyncClock.load(container.syncDao)
                migrateLegacyPresets()
                // sync on app open; the periodic fallback is (re-)armed by the same call
                SyncWorker.request(this@App, expedited = true)
            }.onFailure {
                Log.e("App", "async init failed", it)
                Telemetry.event("app_init_fail", mapOf("error" to it.message))
            }
            // Belt & suspenders for the alarm schedule: a package update force-stop or an
            // OEM clear wipes every AlarmManager alarm, and nothing else would re-arm them
            // until the next reboot or a manual alarm edit. Re-enqueueing is idempotent.
            runCatching {
                val alarms = container.alarmRepository.getAlarms()
                alarms.forEach { alarm -> AlarmHelper.enqueue(this@App, alarm) }
                Telemetry.event("alarm_reschedule", mapOf("source" to "app_open", "count" to alarms.size))
            }.onFailure { Log.e("App", "alarm reschedule on open failed", it) }
        }
    }

    /** One-time: seed the presets table from the upstream SharedPreferences CSV. */
    private suspend fun migrateLegacyPresets() {
        if (Preferences.instance.getBoolean(Preferences.presetsMigratedKey, false)) return
        if (container.presetRepository.countAll() == 0) {
            for (seconds in PersistentTimer.legacyTimerSeconds()) {
                container.presetRepository.add(seconds)
            }
        }
        Preferences.edit { putBoolean(Preferences.presetsMigratedKey, true) }
    }
    private fun migrateToDeviceProtectedStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val dbName = "app_database"
            val prefName = "${packageName}_preferences"
            if (!safeContext.getDatabasePath(dbName).exists()) {
                safeContext.moveDatabaseFrom(this, dbName)
            }
            if (!safeContext.getSharedPreferences(prefName, MODE_PRIVATE).all.isNotEmpty()) {
                safeContext.moveSharedPreferencesFrom(this, prefName)
            }
        }
    }
}