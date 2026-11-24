package com.bnyro.clock.presentation.screens.settings.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.bnyro.clock.util.Preferences
import kotlin.math.roundToInt

/**
 * Settings row with a slider, persisted to [Preferences] on release (a drag
 * fires onValueChange continuously; the pref is only written once settled).
 * [sliderDescription] labels the slider node for accessibility and e2e
 * (uiautomator finds the track by content-desc).
 */
@Composable
fun SliderPref(
    prefKey: String,
    title: String,
    summary: String? = null,
    defaultValue: Int = 0,
    valueRange: IntRange = 0..100,
    sliderDescription: String? = null,
    onValueSet: (Int) -> Unit = {}
) {
    var value by remember {
        mutableIntStateOf(Preferences.instance.getInt(prefKey, defaultValue))
    }
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PreferenceItem(
                modifier = Modifier.weight(1f),
                title = title,
                summary = summary
            )
            Text(
                text = "$value%",
                style = MaterialTheme.typography.bodyMedium
            )
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { value = it.roundToInt() },
            onValueChangeFinished = {
                Preferences.edit { putInt(prefKey, value) }
                onValueSet(value)
            },
            valueRange = valueRange.first.toFloat()..valueRange.last.toFloat(),
            modifier = sliderDescription?.let { desc ->
                Modifier.semantics { contentDescription = desc }
            } ?: Modifier
        )
    }
}
