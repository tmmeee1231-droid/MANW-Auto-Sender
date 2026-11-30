package com.manw.autosender

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

object WebControlClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    fun normalizeBase(raw: String): String {
        val value = raw.trim().trimEnd('/')
        require(value.startsWith("https://")) { "استخدم رابط الموقع الآمن الذي يبدأ بـ https://" }
        return value
    }

    fun pair(base: String, code: String): String {
        val json = JSONObject().put("code", code.trim().uppercase()).toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(normalizeBase(base) + "/api/device/pair")
            .post(json).build()
        client.newCall(request).execute().use { response ->
            val body = JSONObject(response.body?.string().orEmpty())
            if (!response.isSuccessful) throw IllegalStateException(body.optString("error", "فشل الاقتران"))
            return body.getString("deviceToken")
        }
    }

    private fun request(base: String, token: String, path: String, body: String? = null): Request {
        val builder = Request.Builder().url(normalizeBase(base) + path)
            .header("X-MANW-Device", token)
        if (body == null) builder.get() else builder.post(body.toRequestBody("application/json".toMediaType()))
        return builder.build()
    }

    fun heartbeat(
        base: String, token: String, battery: Int, cameraActive: Boolean, accessibilityEnabled: Boolean,
        networkType: String = "غير متاح", downstreamKbps: Int = 0, upstreamKbps: Int = 0,
        signalDbm: Int? = null, latencyMs: Long = 0L
    ) {
        val network = JSONObject()
            .put("type", networkType.take(32))
            .put("downstreamKbps", downstreamKbps.coerceAtLeast(0))
            .put("upstreamKbps", upstreamKbps.coerceAtLeast(0))
            .put("signalDbm", signalDbm ?: JSONObject.NULL)
            .put("latencyMs", latencyMs.coerceAtLeast(0L))
        val body = JSONObject().put("battery", battery).put("cameraActive", cameraActive)
            .put("accessibilityEnabled", accessibilityEnabled).put("network", network).toString()
        client.newCall(request(base, token, "/api/device/heartbeat", body)).execute().close()
    }

    fun publishLocation(base: String, token: String, latitude: Double, longitude: Double, accuracy: Float, timestamp: Long) {
        val body = JSONObject().put("latitude", latitude).put("longitude", longitude)
            .put("accuracy", accuracy.toDouble()).put("timestamp", timestamp).toString()
        client.newCall(request(base, token, "/api/device/location", body)).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("تعذر تحديث الموقع على لوحة التحكم")
        }
    }

    data class RemoteCommand(val command: String, val phone: String = "", val message: String = "")

    fun pollCommands(base: String, token: String): List<RemoteCommand> {
        client.newCall(request(base, token, "/api/device/commands")).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            val json = JSONObject(response.body?.string().orEmpty())
            val commands = json.optJSONArray("commands") ?: return emptyList()
            return (0 until commands.length()).mapNotNull { i ->
                commands.optJSONObject(i)?.let { item ->
                    val name = item.optString("command")
                    if (name.isBlank()) null else RemoteCommand(
                        name, item.optString("phone"), item.optString("message")
                    )
                }
            }
        }
    }

    fun upload(base: String, token: String, file: File, displayName: String = file.name): String {
        if (!file.exists() || file.length() <= 0L) return ""
        val mime = "image/jpeg"
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", displayName, file.asRequestBody(mime.toMediaType()))
            .build()
        val request = Request.Builder().url(normalizeBase(base) + "/api/device/media")
            .header("X-MANW-Device", token).post(body).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return ""
            return JSONObject(response.body?.string().orEmpty()).optJSONObject("item")?.optString("id").orEmpty()
        }
    }

    fun updateMediaText(base: String, token: String, mediaId: String, text: String) {
        if (mediaId.isBlank() || text.isBlank()) return
        val body = JSONObject().put("text", text.take(8000)).toString()
        client.newCall(request(base, token, "/api/device/media/" + java.net.URLEncoder.encode(mediaId, "UTF-8") + "/text", body))
            .execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("تعذر تحديث نص الصورة على الموقع")
            }
    }
}
