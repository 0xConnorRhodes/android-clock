package com.bnyro.clock.util

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.bnyro.clock.domain.model.PickerStyle
import com.bnyro.clock.navigation.homeRoutes

object Preferences {
    lateinit var instance: SharedPreferences

    const val showSecondsKey = "showSeconds"
    const val themeKey = "theme"
    const val timerPickerStyleKey = "timerUsePicker"
    const val alarmPickerStyleKey = "alarm_use_scroll_picker"
    const val timerShowExamplesKey = "timerShowExamples"
    const val clockSortOrder = "clockSortOrder"
    const val persistentTimerKey = "persistentTimers"
    const val snoozeTimeMinutesKey = "snoozeTimeMinutes"
    const val alarmTimeoutMinutesKey = "alarmTimeoutMinutes"
    const val customColorKey = "customColor"
    const val colorThemeKey = "colorTheme"
    const val startTabKey = "startTab"
    const val volumeButtonActionKey = "volumeButtonAction"
    const val preAlarmLeadMinutesKey = "preAlarmLeadMinutes"
    const val presetsMigratedKey = "persistentTimersMigratedToRoom"
    const val dpsMigratedKey = "deviceProtectedStorageMigrated"
    const val pushEndpointRegisteredKey = "syncPushEndpointRegistered"
    const val syncBaseUrlKey = "syncBaseUrl"

    /** Sync server base URL, entered once in Settings; empty until set. */
    val syncBaseUrl: String
        get() = instance.getString(syncBaseUrlKey, "") ?: ""


    fun init(context: Context) {
        instance = context.getSharedPreferences("clock_you", Context.MODE_PRIVATE)

        val timerPickerStyle = instance.all[timerPickerStyleKey]
        val alarmPickerStyle = instance.all[alarmPickerStyleKey]
        instance.edit {
            if (timerPickerStyle is Boolean) {
                putString(
                    timerPickerStyleKey,
                    if (timerPickerStyle) PickerStyle.NUMBER_PAD.name else PickerStyle.WHEEL.name
                )
            }
            if (alarmPickerStyle is Boolean) {
                putString(
                    alarmPickerStyleKey,
                    if (alarmPickerStyle) PickerStyle.NUMBER_PAD.name else PickerStyle.WHEEL.name
                )
            }
        }
    }

    fun edit(action: SharedPreferences.Editor.() -> Unit) = instance.edit(true, action)
}
