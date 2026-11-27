package com.bnyro.clock

import android.app.Application
import android.content.Context
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.bnyro.clock.data.database.AppDatabase
import com.bnyro.clock.domain.model.PersistentTimer
import com.bnyro.clock.sync.SyncClock
import com.bnyro.clock.sync.SyncWorker
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.util.AlarmHelper
import com.bnyro.clock.util.BluetoothRinger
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
        // Debug builds only: flag main-thread disk IO in logcat
        // (StrictMode) - the cold-start e2e scenario asserts on these.
        // See the shared android learnings.
        if (BuildConfig.DEBUG) {
            android.os.StrictMode.setThreadPolicy(
                android.os.StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build()
            )
            android.os.StrictMode.setVmPolicy(
                android.os.StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build()
            )
        }
        Preferences.init(safeContext)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            migrateToDeviceProtectedStorage()
        }

        NotificationHelper.createStaticNotificationChannels(this)

        Telemetry.init(this)

        // e2e-only (BuildConfig.E2E, never set on release): root broadcasts from
        // the scenario scripts exercise the Bluetooth copy's PCM decoder against
        // real content:// URI shapes (settings aliases, media store) on the AVD,
        // where no Bluetooth device exists to drive that path naturally
        if (BuildConfig.E2E) {
            ContextCompat.registerReceiver(
                this,
                BluetoothRinger.decodeProbeReceiver(this),
                IntentFilter(BluetoothRinger.ACTION_DECODE_PROBE),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }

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
            // Belt & suspenders for the alarm schedule: a package update, force-stop or an
            // OEM clear wipes every AlarmManager alarm, and nothing else would re-arm them
            // until the next reboot or a manual alarm edit. Re-enqueueing is idempotent and
            // only arms what Room says should ring (disabled alarms stay disarmed).
            runCatching {
                AlarmHelper.rescheduleAll(this@App, "app_open")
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
        // One-time migration (cold-start gardening): without the done
        // flag, moveDatabaseFrom listed the database directory on the
        // main thread at every launch (StrictMode DiskReadViolation).
        if (Preferences.instance.getBoolean(Preferences.dpsMigratedKey, false)) return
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
        Preferences.edit { putBoolean(Preferences.dpsMigratedKey, true) }
    }
}