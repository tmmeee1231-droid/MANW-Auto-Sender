package com.manw.autosender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * A notification tap is the user's action to start a new camera foreground-service session.
 * The Android CAMERA runtime permission is requested only if it has not already been granted.
 */
class VideoConsentActivity : AppCompatActivity() {
    companion object { const val EXTRA_DURATION = "requested_video_duration" }
    private var duration = 30
    private lateinit var message: TextView
    private var launchAttempted = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startVideoService()
        else {
            message.text = "إذن الكاميرا غير ممنوح؛ لم يبدأ التسجيل."
            message.postDelayed({ finish() }, 1800L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        duration = intent.getIntExtra(EXTRA_DURATION, 30).coerceIn(5, 300)
        message = TextView(this).apply {
            textSize = 17f
            setPadding(32, 36, 32, 36)
            text = "MANW — تجهيز تسجيل فيديو صامت لمدة تصل إلى $duration ثانية…"
        }
        setContentView(message)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startVideoService()
        } else {
            message.text = "يلزم منح إذن الكاميرا أولاً. سيظهر طلب أندرويد فقط إذا لم يكن الإذن ممنوحًا بالفعل."
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startVideoService() {
        if (launchAttempted) return
        launchAttempted = true
        try {
            val serviceIntent = Intent(this, VideoRecordingService::class.java)
                .setAction(VideoRecordingService.ACTION_START)
                .putExtra(VideoRecordingService.EXTRA_DURATION, duration)
            ContextCompat.startForegroundService(this, serviceIntent)
            finish()
        } catch (e: Exception) {
            message.text = "تعذر بدء التسجيل: ${e.message ?: "خطأ غير معروف"}"
            launchAttempted = false
        }
    }
}
