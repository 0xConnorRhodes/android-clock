package com.bnyro.clock.presentation.screens.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.bnyro.clock.telemetry.ImportSectionResult
import com.bnyro.clock.telemetry.InvalidBundleException
import com.bnyro.clock.telemetry.SettingsImport
import com.bnyro.clock.telemetry.WrongAppException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Settings import: pick (or be handed) a settings bundle from the
 * synced settings folder, see which sections it fills in the approval
 * dialog, and one tap writes every value through the same stores the
 * settings dialogs write. The sync API is then probed and the raw
 * outcome shown.
 *
 * Values are never displayed: the summary names fields, the result
 * names the section. A bundle addressed to another app is refused
 * outright.
 */
@Composable
fun ImportSettingsEntry(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var bundleText by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<ImportSectionResult?>(null) }
    var showApproval by remember { mutableStateOf(false) }

    fun loadBundle(uri: Uri) {
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.use { it.readText() }
                        ?: throw InvalidBundleException("Could not read the selected file.")
                }
                SettingsImport.parse(text) // validate first
                bundleText = text
                error = null
                result = null
                showApproval = true
            } catch (e: WrongAppException) {
                bundleText = null
                result = null
                error = e.message
            } catch (e: Exception) {
                bundleText = null
                result = null
                error = e.message ?: e.toString()
            }
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) loadBundle(uri) }

    val pending = com.bnyro.clock.telemetry.ClockImportState.pendingUri
    LaunchedEffect(pending) {
        if (pending != null) {
            val uri = pending
            com.bnyro.clock.telemetry.ClockImportState.pendingUri = null
            loadBundle(uri)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        TextButtonOrPreference(
            label = "Import settings",
            summary = "Fill the sync and telemetry settings from a file in your synced folder. You approve what it changes first.",
            onClick = {
                picker.launch(
                    arrayOf("application/json", "text/plain", "application/octet-stream")
                )
            },
        )

        result?.let { line ->
            Text(
                "${line.section}: ${line.detail.replace("\n", " | ")}",
                style = MaterialTheme.typography.bodySmall,
                color = if (line.ok) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        error?.let { message ->
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }

    if (showApproval) {
        val parsed = bundleText?.let {
            try { SettingsImport.parse(it) } catch (_: Exception) { null }
        }
        AlertDialog(
            onDismissRequest = { showApproval = false },
            title = { Text("Import settings") },
            text = {
                Column {
                    if (parsed == null) {
                        Text(error ?: "Could not read the settings file.")
                    } else {
                        val sections = parsed.fields
                            .mapNotNull { SettingsImport.FIELD_SECTIONS[it.key] }
                            .distinct()
                        Text("Fills: " + sections.joinToString(", "))
                        val skipped = parsed.fields.keys
                            .filter { it !in SettingsImport.FIELD_SECTIONS }
                        if (skipped.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Not used by this app: " + skipped.joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "The values are written on Import, then the sync API is probed.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = parsed != null && parsed.fields.keys.any {
                        it in SettingsImport.FIELD_SECTIONS
                    },
                    onClick = {
                        if (parsed == null) return@TextButton
                        showApproval = false
                        scope.launch {
                            SettingsImport.apply(parsed, context)
                            val base = com.bnyro.clock.sync.SyncConfig.baseUrl()
                            val token = com.bnyro.clock.sync.SyncConfig.token()
                            val detail = if (base.isBlank() || token.isBlank()) {
                                "Failed: sync server URL and token are both needed."
                            } else {
                                withContext(Dispatchers.IO) {
                                    try {
                                        val conn = URL("$base/clock/state")
                                            .openConnection() as HttpURLConnection
                                        conn.connectTimeout = 10_000
                                        conn.readTimeout = 15_000
                                        conn.setRequestProperty("x-clock-token", token)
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
                            }
                            result = ImportSectionResult(
                                "Sync server",
                                detail.startsWith("OK"),
                                detail,
                            )
                        }
                    },
                ) { Text("Import") }
            },
            dismissButton = {
                TextButton(onClick = { showApproval = false }) { Text("Cancel") }
            },
        )
    }
}

/** A tappable preference row matching the fork's IconPreference shape,
 *  without an icon (the import is a file action, not a destination). */
@Composable
private fun TextButtonOrPreference(
    label: String,
    summary: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(top = 12.dp, bottom = 8.dp),
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        Text(
            summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
