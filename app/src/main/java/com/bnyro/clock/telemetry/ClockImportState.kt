package com.bnyro.clock.telemetry

import android.net.Uri

/** App-scoped hand-off for a settings bundle opened from outside
 *  (the synced settings folder): MainActivity captures the VIEW
 *  intent here, navigation lands on Settings, and the import entry
 *  takes the file with one approval tap, then this clears. */
object ClockImportState {
    var pendingUri: Uri? = null
}
