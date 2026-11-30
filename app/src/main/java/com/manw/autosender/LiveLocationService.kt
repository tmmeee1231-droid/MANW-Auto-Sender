package com.manw.autosender

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * User-started, visible location sharing. It can only start from LocationConsentActivity,
 * keeps an ongoing notification, and has an explicit stop action.
 */
class LiveLocationService : Service(), LocationListener {
    companion object {
        const val ACTION_START = "com.manw.autosender.LIVE_LOCATION_START"
        const val ACTION_STOP = "com.manw.autosender.LIVE_LOCATION_STOP"
        private const val CHANNEL_ID = "manw_live_location"
        private const val NOTIFICATION_ID = 3198
    }

    private var manager: LocationManager? = null
    @Volatile private var lastSentAt = 0L
    private val uploadInProgress = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "مشاركة موقع MANW المباشرة", NotificationManager.IMPORTANCE_LOW)
            channel.description = "إشعار ظاهر طوال مشاركة الموقع المباشرة"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return START_NOT_STICKY
        }
        val stopIntent = Intent(this, LiveLocationService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, NOTIFICATION_ID, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("MANW — مشاركة الموقع مباشرة")
            .setContentText("موقع الهاتف يُحدّث على لوحة MANW بموافقتك. اضغط إيقاف لإنهاء المشاركة.")
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف المشاركة", stopPending)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else startForeground(NOTIFICATION_ID, notification)

        try {
            manager = getSystemService(LOCATION_SERVICE) as LocationManager
            val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val provider = if (fine && manager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                LocationManager.GPS_PROVIDER
            } else LocationManager.NETWORK_PROVIDER
            manager?.requestLocationUpdates(provider, 5000L, 10f, this, Looper.getMainLooper())
            @Suppress("DEPRECATION")
            val last = manager?.getLastKnownLocation(provider)
            if (last != null) onLocationChanged(last)
        } catch (_: SecurityException) {
            stopSelf()
        } catch (_: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onLocationChanged(location: Location) {
        val now = System.currentTimeMillis()
        if (now - lastSentAt < 4500L) return
        lastSentAt = now
        if (!uploadInProgress.compareAndSet(false, true)) return
        Thread {
            try {
                val prefs = SecurePrefs.get(applicationContext)
                if (!prefs.getBoolean("web_paired", false)) return@Thread
                val base = prefs.getString("web_base_url", "").orEmpty()
                val token = prefs.getString("web_device_token", "").orEmpty()
                if (base.isNotBlank() && token.isNotBlank()) {
                    WebControlClient.publishLocation(base, token, location.latitude, location.longitude, location.accuracy, location.time)
                }
            } catch (_: Exception) { }
            finally { uploadInProgress.set(false) }
        }.start()
    }

    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
    @Deprecated("Deprecated in Android API")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}

    override fun onDestroy() {
        try { manager?.removeUpdates(this) } catch (_: Exception) { }
        manager = null
        stopForeground(true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
