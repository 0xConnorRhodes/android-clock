package com.bnyro.clock.sync

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Minimal blocking client for the clock API; always call from a background thread. */
object SyncApi {
    class HttpException(val code: Int, message: String) : IOException("HTTP $code: $message")

    /** `POST /clock/sync`: push dirty docs + acks, pull everything changed since the cursor. */
    fun sync(body: JSONObject): JSONObject = request("POST", "/sync", body)

    fun registerPush(deviceId: String, endpoint: String): JSONObject =
        request(
            "POST",
            "/push/register",
            JSONObject().put("deviceId", deviceId).put("endpoint", endpoint)
        )

    fun unregisterPush(deviceId: String): JSONObject =
        request("DELETE", "/push/register/${URLEncoder.encode(deviceId, "UTF-8")}", null)

    private fun request(method: String, path: String, body: JSONObject?): JSONObject {
        val connection = URL(SyncConfig.BASE_URL + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = SyncConfig.CONNECT_TIMEOUT_MS
            connection.readTimeout = SyncConfig.READ_TIMEOUT_MS
            connection.setRequestProperty(SyncConfig.TOKEN_HEADER, SyncConfig.CLOCK_TOKEN)
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw HttpException(code, text.take(300))
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }
}
