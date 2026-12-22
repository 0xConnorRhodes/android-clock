package com.bnyro.clock.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.provider.AlarmClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bnyro.clock.App
import kotlinx.coroutines.launch
import com.bnyro.clock.domain.model.Alarm
import com.bnyro.clock.external.ExternalCommands
import com.bnyro.clock.navigation.HomeRoutes
import com.bnyro.clock.navigation.MainNavContainer
import com.bnyro.clock.navigation.NavRoutes
import com.bnyro.clock.navigation.NotificationRouting
import com.bnyro.clock.navigation.homeRoutes
import com.bnyro.clock.presentation.features.AlarmReceiverDialog
import com.bnyro.clock.presentation.features.TimerReceiverDialog
import com.bnyro.clock.presentation.screens.permission.PermissionModel
import com.bnyro.clock.presentation.screens.settings.model.SettingsModel
import com.bnyro.clock.presentation.screens.stopwatch.model.StopwatchModel
import com.bnyro.clock.presentation.screens.timer.model.TimerModel
import com.bnyro.clock.ui.theme.ClockYouTheme
import com.bnyro.clock.util.Preferences
import com.bnyro.clock.util.ThemeUtil
import com.bnyro.clock.util.services.StopwatchService
import com.bnyro.clock.util.services.TimerService

class MainActivity : ComponentActivity() {

    val stopwatchModel by viewModels<StopwatchModel>()
    val timerModel by viewModels<TimerModel>()
    private var initialTab: HomeRoutes = HomeRoutes.Alarm

    /**
     * Notification-tap destination, consumed once per delivery (cold start in onCreate, warm
     * start in [onNewIntent]). The nonce keys the UI effects: an EQUAL target (the same timer
     * tapped again after navigating away) must still re-fire the tab switch.
     */
    private var routedDelivery by mutableStateOf(NotificationRouting.Delivery.NONE)

    lateinit var stopwatchService: StopwatchService

    // Stopwatches live in the synced Room table; the model reads it directly. Binding only
    // keeps the projection service (notifications) alive while the app is open.
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            stopwatchService = (service as StopwatchService.LocalBinder).getService()
        }

        override fun onServiceDisconnected(p0: ComponentName?) {}
    }

    lateinit var timerService: TimerService

    private val timerServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(component: ComponentName, service: IBinder) {
            val binder = (service as TimerService.LocalBinder)
            timerService = binder.getService()
            timerService.onChangeTimers = timerModel::onChangeTimers

            timerModel.onEnqueue = {
                timerService.enqueueNew(it)
            }
            timerModel.updateLabel = timerService::updateLabel
            timerModel.updateRingtone = timerService::updateRingtone
            timerModel.updateVibrate = timerService::updateVibrate

            timerService.invokeChangeListener()
        }

        override fun onServiceDisconnected(p0: ComponentName?) {
            timerService.onChangeTimers = {}
            timerModel.onEnqueue = null
            timerModel.updateLabel = { _, _ -> }
            timerModel.updateRingtone = { _, _ -> }
            timerModel.updateVibrate = { _, _ -> }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Assistant commands that must not show UI: a SET_TIMER / SET_ALARM
        // with EXTRA_SKIP_UI is applied in the background and the activity
        // finishes before any content is set; the DISMISS intents are
        // commands too, not show requests, so they are applied the same way.
        if (ExternalCommands.isSilentSet(intent) || ExternalCommands.isDismiss(intent)) {
            handleExternalCommand(intent)
            finish()
            return
        }
        // A settings bundle opened from the synced settings folder (a
        // VIEW intent for a JSON file): park it for the settings screen's
        // import entry, which offers the one approval tap. One super call
        // only: a second super.onCreate re-runs the SavedStateRegistry
        // restore and throws "already restored" on every launch.
        if (intent?.action == Intent.ACTION_VIEW && intent.type == "application/json") {
            intent.data?.let { com.bnyro.clock.telemetry.ClockImportState.pendingUri = it }
        }

        val allPermissions = PermissionModel.allPermissions
        val requiredPermissions = allPermissions.any {
            !it.hasPermission(this)
        }
        val startDestination = if (requiredPermissions) {
            NavRoutes.Permissions.route
        } else {
            NavRoutes.Home.route
        }

        initialTab = when (intent?.action) {
            SHOW_STOPWATCH_ACTION -> HomeRoutes.Stopwatch
            NotificationRouting.SHOW_TIMER_ACTION -> HomeRoutes.Timer
            AlarmClock.ACTION_SET_ALARM, AlarmClock.ACTION_SHOW_ALARMS -> HomeRoutes.Alarm
            AlarmClock.ACTION_SET_TIMER, AlarmClock.ACTION_SHOW_TIMERS -> HomeRoutes.Timer
            else -> homeRoutes.first {
                Preferences.instance.getString(
                    Preferences.startTabKey,
                    HomeRoutes.Alarm.route
                ) == it.route
            }
        }
        routedDelivery = NotificationRouting.consumeDelivery(intent)
        enableEdgeToEdge()
        setContent {
            val settingsModel: SettingsModel = viewModel()
            val darkTheme = when (settingsModel.themeMode) {
                SettingsModel.Theme.SYSTEM -> isSystemInDarkTheme()
                SettingsModel.Theme.DARK, SettingsModel.Theme.AMOLED -> true
                else -> false
            }
            ClockYouTheme(
                darkTheme = darkTheme,
                customColorScheme = ThemeUtil.getSchemeFromSeed(
                    settingsModel.customColor,
                    darkTheme
                ),
                dynamicColor = settingsModel.colorTheme == SettingsModel.ColorTheme.SYSTEM,
                amoledDark = settingsModel.themeMode == SettingsModel.Theme.AMOLED
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    getInitialAlarm()?.let {
                        AlarmReceiverDialog(this, it)
                    }
                    getInitialTimer()?.let {
                        TimerReceiverDialog(it)
                    }
                    MainNavContainer(settingsModel, initialTab, startDestination, routedDelivery)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // notification taps carry CLEAR_TOP|SINGLE_TOP: the live instance gets them here and
        // routedDelivery drives the tab switch + item scroll through recomposition
        android.util.Log.d("NotifTap", "onNewIntent action=${intent.action} nonce=${intent.getLongExtra(NotificationRouting.EXTRA_DELIVERY_NONCE, Long.MIN_VALUE)} timerId=${intent.getIntExtra(NotificationRouting.EXTRA_TARGET_TIMER_ID, Int.MIN_VALUE)} swId=${intent.getStringExtra(NotificationRouting.EXTRA_TARGET_STOPWATCH_ID)}")
        setIntent(intent)
        routedDelivery = NotificationRouting.consumeDelivery(intent)
            .also { android.util.Log.d("NotifTap", "consume -> ${it.target} nonce=${it.nonce}") }
    }

    override fun onStart() {
        super.onStart()
        Intent(this, StopwatchService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
        Intent(this, TimerService::class.java).also { intent ->
            bindService(intent, timerServiceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        unbindService(serviceConnection)
        unbindService(timerServiceConnection)
    }


    private fun handleExternalCommand(command: Intent) {
        val container = (application as App).container
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        )
        scope.launch {
            runCatching {
                when {
                    ExternalCommands.isDismiss(command) &&
                        command.action == AlarmClock.ACTION_DISMISS_TIMER ->
                        ExternalCommands.dismissTimers(this@MainActivity, container)
                    ExternalCommands.isDismiss(command) ->
                        ExternalCommands.dismissAlarm(this@MainActivity, container)
                    command.action == AlarmClock.ACTION_SET_TIMER ->
                        ExternalCommands.timerSeconds(command)?.let {
                            ExternalCommands.createTimer(
                                this@MainActivity, container, it,
                                ExternalCommands.timerLabel(command)
                            )
                        }
                    command.action == AlarmClock.ACTION_SET_ALARM ->
                        ExternalCommands.createAlarm(
                            this@MainActivity, container,
                            ExternalCommands.alarmFrom(command)
                        )
                }
            }.onFailure {
                android.util.Log.w("ExternalCommand", "failed: ${it.message}")
            }
        }
    }

    private fun getInitialAlarm(): Alarm? {
        if (intent?.action != AlarmClock.ACTION_SET_ALARM) return null

        val hours = intent.getIntExtra(AlarmClock.EXTRA_HOUR, 0)
        val minutes = intent.getIntExtra(AlarmClock.EXTRA_MINUTES, 0)
        val days = intent.getIntArrayExtra(AlarmClock.EXTRA_DAYS)
            ?.map { it - 1 }
            ?.takeIf { it.isNotEmpty() }
        val ringingTone = intent.getStringExtra(AlarmClock.EXTRA_RINGTONE)
            .takeIf { it != AlarmClock.VALUE_RINGTONE_SILENT }

        return Alarm(
            time = ((hours * 60 + minutes) * 60000).toLong(),
            label = intent.getStringExtra(AlarmClock.EXTRA_MESSAGE),
            enabled = false,
            days = days ?: listOf(0, 1, 2, 3, 4, 5, 6),
            endOccurrences = 1.takeIf { days == null },
            soundUri = ringingTone,
            vibrate = intent.getBooleanExtra(AlarmClock.EXTRA_VIBRATE, false),
            soundEnabled = ringingTone != null
        )
    }

    private fun getInitialTimer(): Int? {
        if (intent?.action != AlarmClock.ACTION_SET_TIMER) return null

        return intent.getIntExtra(AlarmClock.EXTRA_LENGTH, 0).takeIf { it > 0 }
    }

    companion object {
        const val SHOW_STOPWATCH_ACTION = "com.bnyro.clock.SHOW_STOPWATCH_ACTION"
    }
}