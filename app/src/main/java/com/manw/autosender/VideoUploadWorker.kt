package com.manw.autosender

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.FormBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Durable Telegram upload: the captured file is deleted only after Telegram confirms success. */
class VideoUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        private const val KEY_PATH = "video_file_path"
        private const val MAX_BOT_API_BYTES = 50L * 1024L * 1024L
        private val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .callTimeout(210, TimeUnit.SECONDS)
            .build()

        fun enqueue(context: Context, file: File) {
            require(file.exists() && file.length() > 0L) { "ملف الفيديو غير موجود" }
            val request = OneTimeWorkRequestBuilder<VideoUploadWorker>()
                .setInputData(workDataOf(KEY_PATH to file.absolutePath))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "manw_video_upload_${file.name}", ExistingWorkPolicy.KEEP, request
            )
        }

        private fun sendBot(context: Context, text: String) {
            val prefs = SecurePrefs.get(context)
            val token = prefs.getString("bot_token", "").orEmpty()
            val chat = prefs.getString("chat_id", "").orEmpty()
            if (token.isBlank() || chat.isBlank()) return
            val request = Request.Builder()
                .url("https://api.telegram.org/bot$token/sendMessage")
                .post(FormBody.Builder().add("chat_id", chat).add("text", text).build())
                .build()
            try { client.newCall(request).execute().close() } catch (_: Exception) { }
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val file = inputData.getString(KEY_PATH)?.let(::File)
            ?: return@withContext Result.failure()
        if (!file.exists() || file.length() <= 0L) {
            sendBot(applicationContext, "تعذر إرسال الفيديو: ملف التسجيل غير موجود.")
            return@withContext Result.failure()
        }
        if (file.length() > MAX_BOT_API_BYTES) {
            sendBot(applicationContext, "تم حفظ الفيديو، لكن حجمه ${file.length() / (1024L * 1024L)} ميجابايت ويتجاوز حد Telegram Bot API البالغ 50 ميجابايت. الملف ما زال محفوظاً على الهاتف.")
            return@withContext Result.failure()
        }
        val prefs = SecurePrefs.get(applicationContext)
        val token = prefs.getString("bot_token", "").orEmpty()
        val chat = prefs.getString("chat_id", "").orEmpty()
        if (token.isBlank() || chat.isBlank()) {
            sendBot(applicationContext, "تم حفظ الفيديو محلياً، لكن إعدادات تيليجرام غير مكتملة. الملف محفوظ داخل التطبيق.")
            return@withContext Result.failure()
        }
        try {
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chat)
                .addFormDataPart("caption", "فيديو MANW — تسجيل بعد موافقة صاحب الهاتف")
                .addFormDataPart("video", file.name, file.asRequestBody("video/mp4".toMediaType()))
                .build()
            val request = Request.Builder()
                .url("https://api.telegram.org/bot$token/sendVideo")
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                if (response.isSuccessful && json.optBoolean("ok")) {
                    file.delete()
                    sendBot(applicationContext, "وصل الفيديو إلى تيليجرام بنجاح ✅")
                    Result.success()
                } else {
                    val description = json.optString("description").ifBlank { "HTTP ${response.code}" }
                    if (response.code == 408 || response.code == 425 || response.code == 429 || response.code >= 500) {
                        // Keep retrying transient Telegram/network failures; WorkManager applies capped exponential backoff.
                        Result.retry()
                    } else {
                        sendBot(applicationContext, "تعذر إرسال الفيديو: $description. الملف محفوظ على الهاتف ولم يُحذف.")
                        Result.failure()
                    }
                }
            }
        } catch (e: IOException) {
            // Do not discard a successfully recorded video because the network was temporarily unavailable.
            Result.retry()
        } catch (e: Exception) {
            sendBot(applicationContext, "تعذر رفع الفيديو: ${e.message ?: "خطأ غير معروف"}. الملف محفوظ على الهاتف.")
            Result.failure()
        }
    }
}
