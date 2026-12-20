package com.bnyro.clock.presentation.screens.settings

import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.bnyro.clock.telemetry.Telemetry
import com.bnyro.clock.telemetry.TelemetryCredentials
import com.bnyro.clock.telemetry.TelemetryCredentialsStore
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bnyro.clock.App
import com.bnyro.clock.BuildConfig
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.PickerStyle
import com.bnyro.clock.domain.model.VolumeButtonAction
import com.bnyro.clock.navigation.NavRoutes
import com.bnyro.clock.navigation.homeRoutes
import com.bnyro.clock.presentation.components.ClickableIcon
import com.bnyro.clock.presentation.components.ScrollPickerDialog
import com.bnyro.clock.presentation.screens.settings.components.ButtonGroupPref
import com.bnyro.clock.presentation.screens.settings.components.ColorPref
import com.bnyro.clock.presentation.screens.settings.components.IconPreference
import com.bnyro.clock.presentation.screens.settings.components.SettingsCategory
import com.bnyro.clock.presentation.screens.settings.components.SwitchPref
import com.bnyro.clock.presentation.screens.settings.model.SettingsModel
import com.bnyro.clock.presentation.screens.timer.model.TimerModel
import com.bnyro.clock.sync.SyncConfig
import com.bnyro.clock.sync.SyncState
import com.bnyro.clock.sync.SyncTokenStore
import com.bnyro.clock.sync.SyncWorker
import com.bnyro.clock.util.AlarmHelper
import com.bnyro.clock.util.Preferences
import com.bnyro.clock.util.services.AlarmService
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.text.font.FontWeight
import com.bnyro.clock.telemetry.AdbImport
import androidx.compose.foundation.clickable

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onClickBack: () -> Unit,
    onNavigate: (String) -> Unit,
    settingsModel: SettingsModel,
    timerModel: TimerModel
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        rememberTopAppBarState()
    )
    var showAlarmTimeoutDialog by remember { mutableStateOf(false) }
    var alarmTimeoutMinutes by remember {
        mutableIntStateOf(
            Preferences.instance.getInt(
                Preferences.alarmTimeoutMinutesKey,
                AlarmService.ALARM_TIMEOUT_MINUTES
            )
        )
    }
    var showLeadDialog by remember { mutableStateOf(false) }
    var showTelemetryDialog by remember { mutableStateOf(false) }
    var showSyncUrlDialog by remember { mutableStateOf(false) }
    var preAlarmLeadMinutes by remember {
        mutableIntStateOf(
            Preferences.instance.getInt(
                Preferences.preAlarmLeadMinutesKey,
                AlarmHelper.DEFAULT_PRE_ALARM_LEAD_MINUTES
            )
        )
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { fileUri ->
            fileUri?.let { settingsModel.importAlarmsFromFosssify(context, it) }
        }
    )

    val exportDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
        onResult = { fileUri ->
            fileUri?.let { settingsModel.exportAlarms(context, it) }
        }
    )

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    ClickableIcon(imageVector = Icons.AutoMirrored.Filled.ArrowBack) {
                        onClickBack.invoke()
                    }
                },
                scrollBehavior = scrollBehavior
            )
        }
    ) { pv ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
                .padding(pv)
                .verticalScroll(scrollState)
        ) {
            val uriHandler = LocalUriHandler.current
            SettingsCategory(stringResource(R.string.general))

            ButtonGroupPref(
                title = stringResource(R.string.theme),
                options = SettingsModel.Theme.entries.map { stringResource(it.resId) },
                values = SettingsModel.Theme.entries,
                currentValue = settingsModel.themeMode
            ) {
                settingsModel.themeMode = it
                Preferences.edit { putString(Preferences.themeKey, it.name) }
            }

            ButtonGroupPref(
                title = stringResource(R.string.color_scheme),
                options = SettingsModel.ColorTheme.entries.map { stringResource(it.resId) },
                values = SettingsModel.ColorTheme.entries,
                currentValue = settingsModel.colorTheme
            ) {
                settingsModel.colorTheme = it
                Preferences.edit { putString(Preferences.colorThemeKey, it.name) }
            }

            AnimatedVisibility(
                visible = settingsModel.colorTheme == SettingsModel.ColorTheme.CATPPUCCIN
            ) {
                ColorPref(
                    selectedColor = settingsModel.customColor,
                    onSelect = {
                        settingsModel.customColor = it
                        Preferences.edit { putInt(Preferences.customColorKey, it) }
                    }
                )
            }


            ButtonGroupPref(
                title = "Name",
                options = SettingsModel.AppName.entries.map {
                    if (it == SettingsModel.AppName.DEFAULT) "Clock You" else "Clock"
                },
                values = SettingsModel.AppName.entries,
                currentValue = settingsModel.appName
            ) { selectedName ->
                settingsModel.updateAppName(context, selectedName)
            }

            ButtonGroupPref(
                title = stringResource(R.string.plus_button_position),
                options = SettingsModel.FabAlignment.entries.map {
                    it.name.lowercase().replaceFirstChar { char -> char.uppercase() }
                },
                values = SettingsModel.FabAlignment.entries,
                currentValue = settingsModel.fabAlignment
            ) { alignment ->
                settingsModel.updateFabAlignment(alignment)
            }

            ButtonGroupPref(
                title = stringResource(R.string.start_tab),
                options = homeRoutes.map { stringResource(it.stringRes) },
                values = homeRoutes,
                currentValue = settingsModel.homeTab
            ) {
                settingsModel.homeTab = it
                Preferences.edit { putString(Preferences.startTabKey, it.route) }
            }

            val tabItems = listOf(
                "alarm" to R.string.alarm,
                "clock" to R.string.clock,
                "timer" to R.string.timer,
                "stopwatch" to R.string.stopwatch
            )
            ButtonGroupPref(
                title = stringResource(R.string.show_clock_bottom_tab),
                options = tabItems.map { stringResource(it.second) },
                values = tabItems.map { it.first },
                currentValue = settingsModel.enabledTabs
            ) { selectedKey ->
                val key = selectedKey as String
                val currentState = Preferences.instance.getBoolean("show_tab_$key", true)
                settingsModel.toggleTab(key, !currentState)
            }

            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )

            SettingsCategory(stringResource(R.string.alarm))

            ButtonGroupPref(
                title = stringResource(R.string.alarm_picker_style),
                options = PickerStyle.entries.map {
                    stringResource(
                        when (it) {
                            PickerStyle.WHEEL -> R.string.scroll
                            PickerStyle.NUMBER_PAD -> R.string.number_pad
                            PickerStyle.CLOCK -> R.string.clock
                        }
                    )
                },
                values = PickerStyle.entries,
                currentValue = settingsModel.alarmPickerStyle
            ) {
                settingsModel.alarmPickerStyle = it
                Preferences.edit { putString(Preferences.alarmPickerStyleKey, it.name) }
            }

            ButtonGroupPref(
                title = stringResource(R.string.volume_buttons_during_alarm),
                options = listOf(
                    stringResource(R.string.snooze),
                    stringResource(R.string.dismiss),
                    stringResource(R.string.control_volume),
                    stringResource(R.string.do_nothing)
                ),
                values = VolumeButtonAction.entries,
                currentValue = settingsModel.volumeButtonAction
            ) { action ->
                settingsModel.volumeButtonAction = action
                Preferences.edit {
                    putString(Preferences.volumeButtonActionKey, action.name)
                }
            }

            IconPreference(
                title = stringResource(R.string.timeout_after),
                summary = pluralStringResource(
                    R.plurals.minutes,
                    alarmTimeoutMinutes,
                    alarmTimeoutMinutes
                ),
                imageVector = Icons.Rounded.Timer
            ) {
                showAlarmTimeoutDialog = true
            }

            IconPreference(
                title = stringResource(R.string.upcoming_alarm_lead),
                summary = stringResource(R.string.upcoming_alarm_lead_summary, preAlarmLeadMinutes),
                imageVector = Icons.Rounded.Alarm
            ) {
                showLeadDialog = true
            }

            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )

            SettingsCategory(stringResource(R.string.clock))

            SwitchPref(
                prefKey = Preferences.showSecondsKey,
                title = stringResource(R.string.show_seconds),
                defaultValue = true
            )

            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )

            SettingsCategory(stringResource(R.string.timer))

            ButtonGroupPref(
                title = stringResource(R.string.timer_picker_style),
                options = PickerStyle.entries.map {
                    stringResource(
                        when (it) {
                            PickerStyle.WHEEL -> R.string.scroll
                            PickerStyle.NUMBER_PAD -> R.string.number_pad
                            PickerStyle.CLOCK -> R.string.clock
                        }
                    )
                },
                values = PickerStyle.entries,
                currentValue = settingsModel.timerPickerStyle
            ) {
                settingsModel.timerPickerStyle = it
                Preferences.edit { putString(Preferences.timerPickerStyleKey, it.name) }
                timerModel.timePickerFakeUnits = 0
                timerModel.timePickerSeconds = 0
            }

            SwitchPref(
                prefKey = Preferences.timerShowExamplesKey,
                title = stringResource(R.string.show_timer_quick_selection),
                defaultValue = true
            )

            SwitchPref(
                prefKey = "timer_BIG_start_button",
                title = stringResource(R.string.timer_use_big_start),
                defaultValue = false
            )

            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )


            SettingsCategory(stringResource(R.string.widgets))

            IconPreference(
                title = stringResource(R.string.widgets_summary),

                imageVector = Icons.Rounded.Widgets
            ) {
                onNavigate(NavRoutes.Widgets.route)
            }

            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )

            SettingsCategory(stringResource(R.string.migrate_title))
            IconPreference(
                title = stringResource(R.string.Import_Alarms),
                summary = stringResource(R.string.importdescr),
                imageVector = Icons.Default.Restore
            ) {
                documentPickerLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
            IconPreference(
                title = stringResource(R.string.export),
                summary = stringResource(R.string.exportdesc),
                imageVector = Icons.Default.Backup
            ) {
                exportDocumentLauncher.launch("clockyou_export.json")
            }
            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )

            // fork divergence: sync with the clock sync API
            SettingsCategory(stringResource(R.string.sync))
            val syncState by produceState<SyncState?>(initialValue = null, producer = {
                (context.applicationContext as App).container.syncDao.stateStream().collect { value = it }
            })
            val lastSynced = syncState?.lastSyncedAt?.let {
                stringResource(
                    R.string.sync_last_synced,
                    DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                )
            } ?: stringResource(R.string.sync_never)
            IconPreference(
                title = stringResource(R.string.sync_status),
                summary = syncState?.lastError?.let { stringResource(R.string.sync_last_error, it) } ?: lastSynced,
                imageVector = Icons.Rounded.Sync
            ) {
                SyncWorker.request(context, expedited = true)
            }
    // The ADB pairing: when allowed, an adb shell can apply a bundle
    // for this app without the tap (data/AdbImport.kt). Toggled here
    // so it can also be revoked without touching app data.
    var adbAllowed by remember { mutableStateOf(AdbImport.approved(context)) }
    Spacer(Modifier.height(4.dp))
    Row {
        Text(
            "ADB import: " + if (adbAllowed) "always allowed" else "asks every time",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
        )
        Text(
            if (adbAllowed) "Revoke" else "Allow",
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clickable {
                    AdbImport.setApproved(context, !adbAllowed)
                    adbAllowed = !adbAllowed
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        )
    }

            ImportSettingsEntry()

            IconPreference(
                title = stringResource(R.string.telemetry_credentials),
                summary = stringResource(R.string.telemetry_credentials_summary),
                imageVector = Icons.Rounded.Sync
            ) {
                showTelemetryDialog = true
            }
            IconPreference(
                title = stringResource(R.string.sync_server_url),
                summary = stringResource(
                    if (Preferences.syncBaseUrl.isNotBlank() && SyncConfig.token().isNotBlank()) {
                        R.string.sync_server_configured
                    } else {
                        R.string.sync_server_url_summary
                    }
                ),
                imageVector = Icons.Rounded.Sync
            ) {
                showSyncUrlDialog = true
            }

            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )

            SettingsCategory(stringResource(R.string.about))
            IconPreference(
                title = stringResource(R.string.source_code),
                summary = stringResource(R.string.source_code_summary),
                imageVector = Icons.AutoMirrored.Filled.OpenInNew
            ) {
                uriHandler.openUri("https://github.com/you-apps/ClockYou")
            }
            IconPreference(
                title = stringResource(R.string.clock_you_version), summary = stringResource(
                    R.string.version_value, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE
                ), imageVector = Icons.Default.History
            ) {
                uriHandler.openUri("https://github.com/you-apps/ClockYou/releases/latest")
            }
            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )
            Text(stringResource(R.string.credits))
            HorizontalDivider(
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            )
        }
    }
    if (showAlarmTimeoutDialog) {
        ScrollPickerDialog(
            onDismissRequest = { showAlarmTimeoutDialog = false },
            title = stringResource(R.string.select_alarm_timeout),
            unit = stringResource(R.string.minutes),
            value = alarmTimeoutMinutes,
            maxValue = 120,
            offset = 1,
            label = { it.toString() },
            onValueSet = {
                alarmTimeoutMinutes = it
                Preferences.edit { putInt(Preferences.alarmTimeoutMinutesKey, it) }
                showAlarmTimeoutDialog = false
            }
        )
    }
    if (showLeadDialog) {
        ScrollPickerDialog(
            onDismissRequest = { showLeadDialog = false },
            title = stringResource(R.string.select_upcoming_alarm_lead),
            unit = stringResource(R.string.minutes),
            value = preAlarmLeadMinutes,
            maxValue = 360,
            offset = 5,
            label = { it.toString() },
            onValueSet = {
                preAlarmLeadMinutes = it
                Preferences.edit { putInt(Preferences.preAlarmLeadMinutesKey, it) }
                showLeadDialog = false
            }
        )
    }
    if (showSyncUrlDialog) {
        var syncUrl by remember { mutableStateOf(Preferences.syncBaseUrl) }
        var syncToken by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSyncUrlDialog = false },
            title = { Text(stringResource(R.string.sync_server)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = syncUrl,
                        onValueChange = { syncUrl = it },
                        label = { Text(stringResource(R.string.sync_server_url)) },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = syncToken,
                        onValueChange = { syncToken = it },
                        label = { Text(stringResource(R.string.sync_api_token)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    Preferences.edit { putString(Preferences.syncBaseUrlKey, syncUrl.trim()) }
                    // A blank token field keeps the stored token: the stored
                    // value is never shown, so re-saving the URL must not
                    // wipe it.
                    if (syncToken.isNotBlank()) {
                        SyncTokenStore.create(context).save(syncToken)
                    }
                    showSyncUrlDialog = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                // Test connection: the values as typed, raw result shown,
                // beside the dialog's Cancel.
                var testResult by remember { mutableStateOf<String?>(null) }
                var testing by remember { mutableStateOf(false) }
                val testScope = rememberCoroutineScope()
                Column {
                    TextButton(onClick = {
                        if (testing) return@TextButton
                        testing = true
                        testResult = null
                        testScope.launch {
                            testResult = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                try {
                                    val conn = java.net.URL(
                                        syncUrl.trim().trimEnd('/') + "/clock/state"
                                    ).openConnection() as java.net.HttpURLConnection
                                    conn.connectTimeout = 10_000
                                    conn.readTimeout = 15_000
                                    conn.setRequestProperty(
                                        "x-clock-token",
                                        syncToken.ifBlank { SyncConfig.token() },
                                    )
                                    conn.setRequestProperty("Accept", "application/json")
                                    val code = conn.responseCode
                                    val body = (conn.errorStream ?: conn.inputStream)
                                        ?.bufferedReader()?.use { it.readText() }
                                        .orEmpty().take(300)
                                    val verdict = if (code in 200..299) "OK" else "Failed"
                                    "$verdict: HTTP $code\n$body".trimEnd()
                                } catch (e: Exception) {
                                    "Failed: ${e.javaClass.name}: ${e.message}"
                                }
                            }
                            testing = false
                        }
                    }) {
                        Text(if (testing) "Testing..." else "Test connection")
                    }
                    testResult?.let {
                        Text(
                            it.replace("\n", " | ").take(220),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (it.startsWith("OK")) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(onClick = { showSyncUrlDialog = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        )
    }
    if (showTelemetryDialog) {
        val store = remember { TelemetryCredentialsStore.create(context) }
        var couchUrl by remember { mutableStateOf(store.url()) }
        var couchDb by remember { mutableStateOf(store.database()) }
        var couchUser by remember { mutableStateOf(store.username()) }
        var couchPassword by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTelemetryDialog = false },
            title = { Text(stringResource(R.string.telemetry_credentials)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = couchUrl,
                        onValueChange = { couchUrl = it },
                        label = { Text(stringResource(R.string.telemetry_url)) },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = couchDb,
                        onValueChange = { couchDb = it },
                        label = { Text(stringResource(R.string.telemetry_database)) },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = couchUser,
                        onValueChange = { couchUser = it },
                        label = { Text(stringResource(R.string.telemetry_username)) },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = couchPassword,
                        onValueChange = { couchPassword = it },
                        label = { Text(stringResource(R.string.telemetry_password)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    // A blank password field keeps the stored password:
                    // the stored value is never shown, so re-saving the
                    // URL or username must not wipe it.
                    val existing = store.load()
                    val password = couchPassword.ifEmpty { existing?.password.orEmpty() }
                    if (couchUrl.isNotBlank() && couchDb.isNotBlank() && couchUser.isNotBlank() && password.isNotEmpty()) {
                        store.save(TelemetryCredentials(couchUrl, couchUser, password, couchDb))
                        Telemetry.refresh(context)
                    }
                    showTelemetryDialog = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showTelemetryDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}
