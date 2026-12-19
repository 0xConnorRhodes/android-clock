package com.bnyro.clock.telemetry

import android.content.Context
import org.json.JSONObject

/**
 * Settings import: a settings bundle is a small JSON file with this
 * app's server values, so first setup is one file open and one
 * approval tap instead of typing each value by hand. The file lives
 * in the synced settings folder and carries only the values the
 * settings screen itself stores.
 *
 * Format (generic across apps, version 1):
 *
 *     {
 *       "appId": "com.bnyro.clock",
 *       "formatVersion": 1,
 *       "fields": { "Sync server URL": "https://…", … }
 *     }
 *
 * Field keys are the settings-page field names. A bundle for another
 * app is rejected outright: importing the wrong app's file would
 * silently write nonsense into the server settings.
 */
data class ImportBundle(
    val appId: String,
    val formatVersion: Int,
    val fields: Map<String, String>,
)

/** The file exists but is not a readable settings bundle. */
class InvalidBundleException(message: String) : Exception(message)

/** The bundle parses but belongs to a different app. */
class WrongAppException(val bundleAppId: String) : Exception(
    "This settings file is for $bundleAppId, not for this app."
)

object SettingsImport {

    const val FORMAT_VERSION = 1
    const val APP_ID = "com.bnyro.clock"

    /** The settings-page fields this app consumes, grouped by the
     *  section each one belongs to. The import summary is driven from
     *  this. */
    val FIELD_SECTIONS: Map<String, String> = mapOf(
        "Sync server URL" to "Sync server",
        "Sync token" to "Sync server",
        "Telemetry server URL" to "Telemetry",
        "Telemetry database" to "Telemetry",
        "Telemetry username" to "Telemetry",
        "Telemetry password" to "Telemetry",
    )

    /** Parses and validates bundle text. Throws [WrongAppException]
     *  for another app's bundle, [InvalidBundleException] for
     *  anything that is not a version-1 bundle at all. */
    fun parse(text: String): ImportBundle {
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw InvalidBundleException("Not a settings file: $e")
        }
        val appId = root.optString("appId", "")
        if (appId.isEmpty()) {
            throw InvalidBundleException("The settings file has no appId.")
        }
        if (appId != APP_ID) throw WrongAppException(appId)
        val version = root.optInt("formatVersion", -1)
        if (version != FORMAT_VERSION) {
            throw InvalidBundleException(
                "Unsupported settings format version: $version"
            )
        }
        val fieldsJson = root.optJSONObject("fields")
            ?: throw InvalidBundleException("The settings file has no fields object.")
        val fields = LinkedHashMap<String, String>()
        for (key in fieldsJson.keys()) {
            when (val value = fieldsJson.get(key)) {
                is String -> fields[key] = value
                is Boolean -> fields[key] = value.toString()
                is Int -> fields[key] = value.toString()
                is Long -> fields[key] = value.toString()
                is Double -> fields[key] = value.toString()
                else -> throw InvalidBundleException(
                    "Field \"$key\" is not a simple value."
                )
            }
        }
        return ImportBundle(appId, version, fields)
    }

    /** Writes the bundle's known fields through the same stores the
     *  settings dialogs write (the sync token and the telemetry
     *  password land Keystore-encrypted through them), and returns
     *  the applied field names. Unknown fields are skipped. Secrets
     *  never pass through any visible state: the section UI shows
     *  field names only. */
    fun apply(bundle: ImportBundle, context: Context): List<String> =
        apply(
            bundle,
            context,
            com.bnyro.clock.sync.SyncTokenStore.create(context),
            TelemetryCredentialsStore.create(context),
        )

    /** Injectable-store form: tests pass cipher doubles instead of the
     *  Android Keystore. */
    fun apply(
        bundle: ImportBundle,
        context: Context,
        syncTokenStore: com.bnyro.clock.sync.SyncTokenStore,
        telemetryStore: TelemetryCredentialsStore,
    ): List<String> {
        val applied = mutableListOf<String>()
        for ((name, value) in bundle.fields) {
            when (name) {
                "Sync server URL" -> {
                    com.bnyro.clock.util.Preferences.edit {
                        putString(com.bnyro.clock.util.Preferences.syncBaseUrlKey, value.trim())
                    }
                    applied.add(name)
                }
                "Sync token" -> {
                    syncTokenStore.save(value)
                    applied.add(name)
                }
                else -> continue
            }
        }
        // Telemetry fields commit as one group: the store's load() refuses
        // an incomplete credential set, so field-at-a-time writes through
        // load/save would wipe the earlier ones.
        val telemetryNames = setOf(
            "Telemetry server URL", "Telemetry database",
            "Telemetry username", "Telemetry password",
        )
        if (bundle.fields.keys.any { it in telemetryNames }) {
            val existing = telemetryStore.load() ?: TelemetryCredentials("", "", "", "")
            val updated = existing.copy(
                url = bundle.fields["Telemetry server URL"]?.trim() ?: existing.url,
                database = bundle.fields["Telemetry database"]?.trim() ?: existing.database,
                username = bundle.fields["Telemetry username"]?.trim() ?: existing.username,
                password = bundle.fields["Telemetry password"] ?: existing.password,
            )
            telemetryStore.save(updated)
            applied.addAll(bundle.fields.keys.filter { it in telemetryNames })
        }
        return applied
    }
}

/** One post-import probe outcome, shown verbatim. */
data class ImportSectionResult(
    val section: String,
    val ok: Boolean,
    val detail: String,
)
