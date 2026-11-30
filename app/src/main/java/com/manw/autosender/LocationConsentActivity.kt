package com.manw.autosender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class LocationConsentActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private var liveRequested = false
    private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasLocationPermission()) {
            if (liveRequested) startLiveLocation() else getOneLocation()
        } else status.text = "لم تمنح إذن الموقع؛ لم تتم مشاركة أي موقع."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(28, 32, 28, 24) }
        status = TextView(this).apply {
            textSize = 18f
            text = "طلب مشاركة موقع الهاتف. اختر إرسال موقع واحد فقط، أو بدء مشاركة مباشرة تظهر طوالها علامة إشعار MANW ويمكن إيقافها من الإشعار في أي وقت."
        }
        val once = Button(this).apply { text = "موافقة وإرسال موقعي مرة واحدة" }
        val live = Button(this).apply { text = "موافقة وبدء الموقع المباشر" }
        val reject = Button(this).apply { text = "رفض" }
        root.addView(status); root.addView(once); root.addView(live); root.addView(reject); setContentView(root)
        once.setOnClickListener {
            liveRequested = false
            if (hasLocationPermission()) getOneLocation() else permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
        live.setOnClickListener {
            liveRequested = true
            if (hasLocationPermission()) startLiveLocation() else permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
        reject.setOnClickListener { finish() }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startLiveLocation() {
        try {
            val intent = Intent(this, LiveLocationService::class.java).setAction(LiveLocationService.ACTION_START)
            ContextCompat.startForegroundService(this, intent)
            status.text = "تم طلب بدء مشاركة الموقع المباشرة. سيظهر إشعار دائم باسم MANW ويمكنك إيقافها منه."
            finish()
        } catch (e: Exception) {
            status.text = "تعذر بدء مشاركة الموقع: ${e.message ?: "خطأ غير معروف"}"
        }
    }

    private fun getOneLocation() {
        status.text = "جاري تحديد موقعك مرة واحدة…"
        try {
            val manager = getSystemService(LOCATION_SERVICE) as LocationManager
            val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val provider = if (fine && manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
            if (Build.VERSION.SDK_INT >= 30) {
                manager.getCurrentLocation(provider, CancellationSignal(), mainExecutor) { location ->
                    if (location != null) sendLocation(location) else {
                        val fallback = try { manager.getLastKnownLocation(provider) } catch (_: SecurityException) { null }
                        if (fallback != null) sendLocation(fallback) else status.text = "لم يتم الحصول على موقع. تحقق من تشغيل خدمات الموقع وحاول مرة أخرى."
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val last = manager.getLastKnownLocation(provider)
                if (last != null) sendLocation(last) else status.text = "لا يوجد موقع محفوظ. شغّل GPS وحاول مرة أخرى."
            }
        } catch (e: SecurityException) { status.text = "إذن الموقع غير متاح." }
        catch (e: Exception) { status.text = "تعذر تحديد الموقع: ${e.message}" }
    }

    private fun sendLocation(location: Location) {
        status.text = "تم تحديد الموقع؛ جاري إرساله…"
        Thread {
            try {
                val prefs = SecurePrefs.get(this)
                val token = prefs.getString("bot_token", "").orEmpty()
                val chat = prefs.getString("chat_id", "").orEmpty()
                var sent = false
                if (token.isNotBlank() && chat.isNotBlank()) {
                    val maps = "https://maps.google.com/?q=${location.latitude},${location.longitude}"
                    val age = ((System.currentTimeMillis() - location.time).coerceAtLeast(0) / 1000)
                    val message = "موقع الهاتف بموافقة صاحبه:\n$maps\nالدقة التقريبية: ${location.accuracy.toInt()} متر\nعمر قراءة الموقع: $age ثانية"
                    val req = Request.Builder().url("https://api.telegram.org/bot$token/sendMessage")
                        .post(FormBody.Builder().add("chat_id", chat).add("text", message).build()).build()
                    client.newCall(req).execute().use { response ->
                        if (!response.isSuccessful) throw IllegalStateException("فشل إرسال الموقع إلى تيليجرام")
                    }
                    sent = true
                }
                val base = prefs.getString("web_base_url", "").orEmpty()
                val deviceToken = prefs.getString("web_device_token", "").orEmpty()
                if (prefs.getBoolean("web_paired", false) && base.isNotBlank() && deviceToken.isNotBlank()) {
                    WebControlClient.publishLocation(base, deviceToken, location.latitude, location.longitude, location.accuracy, location.time)
                    sent = true
                }
                if (!sent) throw IllegalStateException("اربط الهاتف بالموقع أو أكمل إعدادات تيليجرام أولاً")
                runOnUiThread { status.text = "تم إرسال الموقع مرة واحدة وعرضه على لوحة التحكم إذا كان الهاتف مربوطًا." }
            } catch (e: Exception) { runOnUiThread { status.text = "تعذر إرسال الموقع: ${e.message}" } }
        }.start()
    }
}
