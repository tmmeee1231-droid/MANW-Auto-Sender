package com.manw.autosender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Consent screen only. The camera itself belongs to CameraSessionService so closing this
 * activity does not end an already approved camera session.
 */
class CameraActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_REMOTE_REQUEST = "remote_camera_request"
        const val EXTRA_FRONT_CAMERA = "front_camera"
        const val EXTRA_AUTO_CAPTURE = "auto_capture"
        const val EXTRA_AUDIO_REQUEST = "audio_request"
    }
    private var useFrontCamera = false
    private var autoCapture = false
    private var audioRequest = false
    private lateinit var statusLabel: TextView
    private lateinit var startButton: Button

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startApprovedSession()
        else statusLabel.text = "لم تمنح إذن الكاميرا؛ لم يبدأ التصوير."
    }

    private val audioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startApprovedAudio()
        else statusLabel.text = "لم تمنح إذن الميكروفون؛ لم يبدأ نقل الصوت."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        useFrontCamera = intent.getBooleanExtra(EXTRA_FRONT_CAMERA, false)
        autoCapture = intent.getBooleanExtra(EXTRA_AUTO_CAPTURE, false)
        audioRequest = intent.getBooleanExtra(EXTRA_AUDIO_REQUEST, false)
        buildUi()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
            setBackgroundColor(0xFF10111A.toInt())
        }
        statusLabel = TextView(this).apply {
            text = when {
                audioRequest -> "وصلك طلب نقل الصوت من ميكروفون الهاتف إلى لوحة MANW. لن يبدأ الميكروفون إلا بعد موافقتك ومنح إذن أندرويد. يجب أن تكون جلسة الكاميرا النشطة تعمل بالفعل."
                useFrontCamera -> "وصلك طلب بث مباشر بالكاميرا الأمامية. لن يبدأ البث إلا بعد موافقتك."
                else -> "وصلك طلب تشغيل الكاميرا الخلفية. لن تبدأ الكاميرا إلا بعد موافقتك."
            }
            textSize = 17f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(8, 18, 8, 24)
        }
        startButton = Button(this).apply {
            text = when {
                audioRequest -> "موافقة وطلب إذن الميكروفون"
                useFrontCamera -> "موافقة وبدء البث بالكاميرا الأمامية"
                else -> "موافقة وبدء جلسة الكاميرا الخلفية"
            }
        }
        val cancelButton = Button(this).apply { text = if (audioRequest) "رفض تشغيل الميكروفون" else "رفض طلب الكاميرا" }
        root.addView(statusLabel)
        root.addView(startButton)
        root.addView(cancelButton)
        setContentView(root)

        startButton.setOnClickListener {
            if (audioRequest) {
                val cameraActive = SecurePrefs.get(this).getBoolean("camera_active", false)
                if (!cameraActive) {
                    statusLabel.text = "جلسة الكاميرا غير نشطة. ابدأ الكاميرا ووافق عليها أولاً، ثم اطلب الصوت."
                } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    startApprovedAudio()
                } else audioPermission.launch(Manifest.permission.RECORD_AUDIO)
            } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                startApprovedSession()
            } else cameraPermission.launch(Manifest.permission.CAMERA)
        }
        cancelButton.setOnClickListener {
            Toast.makeText(this, "تم رفض طلب الكاميرا.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun startApprovedSession() {
        try {
            val intent = Intent(this, CameraSessionService::class.java).setAction(CameraSessionService.ACTION_START).putExtra(CameraSessionService.EXTRA_FRONT_CAMERA, useFrontCamera).putExtra(CameraSessionService.EXTRA_AUTO_CAPTURE, autoCapture)
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, if (useFrontCamera) "بدأ البث الأمامي بموافقتك. سيظل إشعار الكاميرا ظاهرًا." else "بدأت جلسة الكاميرا. سيظل إشعار الكاميرا ظاهرًا.", Toast.LENGTH_LONG).show()
            finish()
        } catch (e: Exception) {
            statusLabel.text = "تعذر بدء جلسة الكاميرا: " + (e.message ?: "خطأ غير معروف")
        }

    }

    private fun startApprovedAudio() {
        try {
            val intent = Intent(this, CameraSessionService::class.java).setAction(CameraSessionService.ACTION_AUDIO_START)
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "تم منح إذن الميكروفون. بدأ طلب بث الصوت وسيظل إشعار MANW ظاهرًا.", Toast.LENGTH_LONG).show()
            finish()
        } catch (e: Exception) {
            statusLabel.text = "تعذر بدء بث الصوت: " + (e.message ?: "خطأ غير معروف")
        }
    }
}
