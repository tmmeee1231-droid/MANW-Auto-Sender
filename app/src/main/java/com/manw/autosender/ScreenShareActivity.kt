package com.manw.autosender

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class ScreenShareActivity : AppCompatActivity() {
    companion object { const val EXTRA_SCREENSHOT_ONLY = "screenshot_only" }
    private val request = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            CrashDiagnostics.recordStage(this, "وصلت موافقة أندرويد إلى ScreenShareActivity")
            val start = Intent(this, ScreenShareService::class.java)
                .setAction(ScreenShareService.ACTION_START)
                .putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(ScreenShareService.EXTRA_RESULT_DATA, result.data)
                .putExtra(ScreenShareService.EXTRA_SCREENSHOT_ONLY, intent.getBooleanExtra(EXTRA_SCREENSHOT_ONLY, false))
            try {
                CrashDiagnostics.recordStage(this, "قبل تشغيل ScreenShareService")
                ContextCompat.startForegroundService(this, start)
                CrashDiagnostics.recordStage(this, "تم إرسال طلب تشغيل ScreenShareService")
                status.text = "تم استلام موافقة أندرويد. جارٍ تشغيل مشاركة الشاشة..."
                finish()
            } catch (e: Exception) {
                CrashDiagnostics.recordStage(this, "استثناء عند تشغيل الخدمة: ${e.javaClass.simpleName}: ${e.message}")
                status.text = "تعذر تشغيل مشاركة الشاشة: ${e.javaClass.simpleName}: ${e.message ?: "خطأ غير معروف"}"
            }
        } else {
            CrashDiagnostics.recordStage(this, "لم تتم الموافقة على مشاركة الشاشة")
            status.text = "تم رفض مشاركة الشاشة. لم يتم بث أي محتوى."
        }
    }
    private lateinit var status: TextView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashDiagnostics.recordStage(this, "تم فتح شاشة طلب مشاركة الشاشة")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 32, 28, 24)
            setBackgroundColor(0xFF10111A.toInt())
        }
        status = TextView(this).apply {
            text = if (intent.getBooleanExtra(EXTRA_SCREENSHOT_ONLY, false)) "طلب التقاط صورة واحدة لكل ما يظهر على شاشة الهاتف. ستحتاج إلى الموافقة في نافذة أندرويد، ثم تُرسل الصورة ويتوقف الالتقاط تلقائيًا." else "طلب الموقع عرض شاشة الهاتف وواتساب. سيظهر إشعار دائم أثناء المشاركة، ويمكنك إيقافها في أي وقت."
            textSize = 17f
            setTextColor(-1)
            setPadding(8, 18, 8, 24)
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = if (intent.getBooleanExtra(EXTRA_SCREENSHOT_ONLY, false)) "موافقة والتقاط صورة الشاشة" else "موافقة ومشاركة الشاشة"
            setOnClickListener {
                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                request.launch(manager.createScreenCaptureIntent())
            }
        })
        root.addView(Button(this).apply {
            text = "رفض الطلب"
            setOnClickListener { finish() }
        })
        setContentView(root)
    }
}
