package com.bnyro.clock.telemetry

import android.content.Context
import android.util.Log
import com.bnyro.clock.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Best-effort telemetry into `the telemetry database` (same shape as the other apps:
 * queue on the caller, batched CouchDB `_bulk_docs` on a dedicated thread; see
 * the shared android learnings/telemetry-batch-and-ui-thread.md). Uses HttpURLConnection -
 * the app has no OkHttp dependency and doesn't need one for this.
 */
object Telemetry {
    private const val TAG = "Telemetry"
    private const val DB_NAME = "the telemetry database"
    private const val COALESCE_MS = 75L
    private const val MAX_BATCH = 64

    private val thread = Thread(this::loop, "telemetry").apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY - 1
    }
    private val started = AtomicBoolean(false)
    private val queue = ConcurrentLinkedQueue<Pair<String, JSONObject?>>()
    @Volatile
    private var pending = true

    @Volatile
    private var endpoint: String? = null
    @Volatile
    private var authHeader: String = ""
    private val rng = SecureRandom()
    private var session = newId()

    fun init(context: Context) {
        refresh(context)
        if (started.compareAndSet(false, true)) thread.start()
        // no network here: App.onCreate calls this on the main thread.
    }

    /** (Re)load the scoped CouchDB credentials entered once in
     *  Settings. No credentials entered means telemetry stays off:
     *  no endpoint, no network, events are dropped in [event].
     *  The database itself is provisioned server-side for the
     *  scoped user; the app never creates it. */
    fun refresh(context: Context) {
        val creds = TelemetryCredentialsStore.create(context).load()
        if (creds == null) {
            endpoint = null
            authHeader = ""
            return
        }
        endpoint = "${creds.url.trimEnd('/')}/$DB_NAME"
        authHeader = "Basic " + android.util.Base64.encodeToString(
            "${creds.username}:${creds.password}".toByteArray(),
            android.util.Base64.NO_WRAP
        )
    }

    fun event(type: String, payload: Map<String, Any?> = emptyMap()) {
        if (endpoint == null) return
        queue.add(type to payload.takeIf { it.isNotEmpty() }?.let { toJson(it) })
        synchronized(this) {
            pending = true
            // Kotlin's Any hides Object.wait/notify; cast to reach them
            (this as Object).notifyAll()
        }
    }

    private fun loop() {
        while (true) {
            synchronized(this) {
                while (!pending) try { (this as Object).wait() } catch (_: InterruptedException) {}
                pending = false
            }
            try { Thread.sleep(COALESCE_MS) } catch (_: InterruptedException) {}
            flush()
        }
    }

    private fun flush() {
        val ep = endpoint ?: return
        while (true) {
            val batch = ArrayList<Pair<String, JSONObject?>>(MAX_BATCH)
            while (batch.size < MAX_BATCH) queue.poll()?.let { batch.add(it) } ?: break
            if (batch.isEmpty()) return
            if (!postBulk(ep, batch)) {
                batch.forEach { post(ep, docFrom(it)) }
            }
        }
    }

    private fun docFrom(event: Pair<String, JSONObject?>): JSONObject =
        JSONObject().apply {
            event.second?.let { put("payload", it) }
            put("type", event.first)
            // e2e builds (gradle property app.e2e) run on the emulator; tag them so
            // emulator events are distinguishable (and assertable) next to phone events.
            // NOT BuildConfig.DEBUG: the phone ships debug variants too.
            put("device", if (BuildConfig.E2E) "e2e-clock" else "phone-clock")
            put("session", session)
            put("ts", Instant.now().toString())
            put("source_hash", BuildConfig.SOURCE_HASH)
            put("_id", "e-${System.currentTimeMillis()}-${newId()}")
        }

    private fun postBulk(ep: String, batch: List<Pair<String, JSONObject?>>): Boolean {
        val docs = JSONArray()
        batch.forEach { docs.put(docFrom(it)) }
        val code = request("POST", "$ep/_bulk_docs", JSONObject().put("docs", docs)) { c, body ->
            if (c !in 200..299) Log.w(TAG, "bulk $c: ${body.take(200)}")
        }
        return code in 200..299
    }

    private fun post(ep: String, doc: JSONObject) {
        request("POST", "$ep/_bulk_docs", JSONObject().put("docs", JSONArray().put(doc))) { _, _ -> }
    }

    private fun toJson(map: Map<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in map) when (v) {
            null -> {}
            is Map<*, *> -> @Suppress("UNCHECKED_CAST") o.put(k, toJson(v as Map<String, Any?>))
            is List<*> -> o.put(k, JSONArray(v))
            is Number, is Boolean, is String -> o.put(k, v)
            else -> o.put(k, v.toString())
        }
        return o
    }

    private fun request(method: String, url: String, body: JSONObject?, onResp: (Int, String) -> Unit): Int {
        return runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = 4_000
                conn.readTimeout = 6_000
                conn.setRequestProperty("Authorization", authHeader)
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                onResp(code, text)
                code
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w(TAG, "$method $url failed: ${it.message}") }.getOrDefault(0)
    }

    private fun newId(): String {
        val bytes = ByteArray(8)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
