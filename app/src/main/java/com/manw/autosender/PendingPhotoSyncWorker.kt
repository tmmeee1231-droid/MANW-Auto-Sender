package com.manw.autosender

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.ExistingWorkPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Durable retry queue for a photo that was captured during a visible,
 * user-approved camera session. WorkManager waits for a network connection.
 */
class PendingPhotoSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val KEY_FILE = "pending_photo_path"
        private const val KEY_TELEGRAM_DONE = "telegram_done"
        private const val KEY_WEBSITE_DONE = "website_done"
        private val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(150, TimeUnit.SECONDS)
            .build()

        fun enqueue(context: Context, file: File, telegramDone: Boolean, websiteDone: Boolean) {
            val data = Data.Builder()
                .putString(KEY_FILE, file.absolutePath)
                .putBoolean(KEY_TELEGRAM_DONE, telegramDone)
                .putBoolean(KEY_WEBSITE_DONE, websiteDone)
                .build()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<PendingPhotoSyncWorker>()
                .setInputData(data)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "manw_pending_photo_" + file.name,
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val path = inputData.getString(KEY_FILE).orEmpty()
        val file = File(path)
        if (path.isBlank() || !file.isFile || file.length() <= 0L) return@withContext Result.success()

        val prefs = SecurePrefs.get(applicationContext)
        val token = prefs.getString("bot_token", "").orEmpty()
        val chatId = prefs.getString("chat_id", "").orEmpty()
        val webEnabled = prefs.getBoolean("web_paired", false)
        val webBase = prefs.getString("web_base_url", "").orEmpty()
        val webToken = prefs.getString("web_device_token", "").orEmpty()

        val telegramKey = "pending_photo_" + file.name + "_telegram_done"
        val websiteKey = "pending_photo_" + file.name + "_website_done"
        var telegramDone = inputData.getBoolean(KEY_TELEGRAM_DONE, false) ||
            prefs.getBoolean(telegramKey, false)
        var websiteDone = inputData.getBoolean(KEY_WEBSITE_DONE, false) ||
            prefs.getBoolean(websiteKey, false) || !webEnabled

        if (!telegramDone) {
            if (token.isBlank() || chatId.isBlank()) return@withContext Result.retry()
            telegramDone = sendTelegram(file, token, chatId)
            if (telegramDone) prefs.edit().putBoolean(telegramKey, true).apply()
        }
        if (!websiteDone) {
            if (webBase.isBlank() || webToken.isBlank()) return@withContext Result.retry()
            websiteDone = try {
                WebControlClient.upload(webBase, webToken, file, "MANW_" + file.name).isNotBlank()
            } catch (_: Exception) { false }
            if (websiteDone) prefs.edit().putBoolean(websiteKey, true).apply()
        }

        if (telegramDone && websiteDone) {
            file.delete()
            prefs.edit().remove(telegramKey).remove(websiteKey).apply()
            ImageSyncWorker.showStatus(applicationContext, "اكتمل إرسال صورة معلّقة", "تم إرسال الصورة المحفوظة بعد عودة الاتصال.")
            Result.success()
        } else {
            ImageSyncWorker.showStatus(applicationContext, "الصورة محفوظة — إعادة المحاولة", "تعذر إكمال الإرسال. ستتم إعادة المحاولة تلقائيًا عند توفر الاتصال.")
            Result.retry()
        }
    }

    private fun sendTelegram(file: File, token: String, chatId: String): Boolean {
        val compressed = try { WeakNetworkImage.compress(file, applicationContext.cacheDir) } catch (_: Exception) { file }
        try {
            val photoBody = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("photo", compressed.name, compressed.asRequestBody("image/jpeg".toMediaType()))
                .addFormDataPart("caption", "صورة محفوظة — إرسال تلقائي بعد عودة الإنترنت")
                .build()
            val photoRequest = Request.Builder()
                .url("https://api.telegram.org/bot" + token + "/sendPhoto")
                .post(photoBody).build()
            client.newCall(photoRequest).execute().use { response ->
                val json = JSONObject(response.body?.string().orEmpty())
                if (response.isSuccessful && json.optBoolean("ok")) return true
            }

            val documentBody = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("document", compressed.name, compressed.asRequestBody("image/jpeg".toMediaType()))
                .addFormDataPart("caption", "صورة محفوظة — إرسال تلقائي بعد عودة الإنترنت")
                .build()
            val documentRequest = Request.Builder()
                .url("https://api.telegram.org/bot" + token + "/sendDocument")
                .post(documentBody).build()
            client.newCall(documentRequest).execute().use { response ->
                val json = JSONObject(response.body?.string().orEmpty())
                return response.isSuccessful && json.optBoolean("ok")
            }
        } catch (_: Exception) {
            return false
        } finally {
            if (compressed != file) compressed.delete()
        }
    }
}
