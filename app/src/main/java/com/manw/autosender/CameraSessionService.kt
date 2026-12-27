package com.manw.autosender

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import android.hardware.camera2.CaptureRequest
import androidx.camera.core.CameraInfo
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageCapture.OutputFileOptions
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.Buffer
import okio.ForwardingSink
import okio.buffer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Visible, user-approved camera session. Started only from CameraActivity while it is visible.
 * The persistent notification makes camera use explicit; Android may still stop the service.
 */
class CameraSessionService : Service(), LifecycleOwner {
    private val serviceLifecycle = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = serviceLifecycle
    companion object {
        const val ACTION_START = "com.manw.autosender.CAMERA_SESSION_START"
        const val ACTION_AUDIO_START = "com.manw.autosender.CAMERA_AUDIO_START"
        const val EXTRA_FRONT_CAMERA = "front_camera"
        const val EXTRA_AUTO_CAPTURE = "auto_capture"
        private const val CHANNEL_ID = "manw_camera_session"
        private const val NOTIFICATION_ID = 3111
    }

    @Volatile private var imageCapture: ImageCapture? = null
    @Volatile private var useFrontCamera = false
    @Volatile private var autoCaptureAfterStart = false
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var audioThread: Thread? = null
    @Volatile private var audioActive = false
    @Volatile private var cameraControl: CameraControl? = null
    @Volatile private var cameraInfo: CameraInfo? = null
    @Volatile private var lastExposureAdjustAt = 0L
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val progressExecutor = Executors.newSingleThreadExecutor()
    private val analyzing = AtomicBoolean(false)
    @Volatile private var lastAutoFocusAt = 0L
    @Volatile private var lastManualFocusAt = 0L
    @Volatile private var lastTextAnalysisAt = 0L
    @Volatile private var sending = false
    @Volatile private var streamSocket: WebSocket? = null
    private val streamConnecting = AtomicBoolean(false)
    @Volatile private var lastStreamFrameAt = 0L
    @Volatile private var lastStreamConnectAttemptAt = 0L
    @Volatile private var lastStreamFailureNoticeAt = 0L
    private var receiverRegistered = false

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ImageMonitorService.ACTION_REMOTE_CAPTURE -> captureAndSend()
                ImageMonitorService.ACTION_REMOTE_ZOOM -> cameraControl?.setLinearZoom(intent.getFloatExtra("zoom", 0.0f).coerceIn(0f, 1f))
                ImageMonitorService.ACTION_REMOTE_FOCUS -> focusCenter()
                ImageMonitorService.ACTION_REMOTE_FOCUS_POINT -> focusAt(intent.getFloatExtra("focus_x", 0.5f), intent.getFloatExtra("focus_y", 0.5f))
                ImageMonitorService.ACTION_REMOTE_AUDIO_STOP -> stopAudioCapture()
                ImageMonitorService.ACTION_REMOTE_STOP -> {
                    stopCamera("تم إيقاف جلسة الكاميرا بأمر من البوت.")
                    stopSelf()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        createChannel()
        val notification = buildNotification("الكاميرا تعمل بعد موافقتك. أرسل /capture للتصوير أو /stopcamera للإيقاف.")
        if (Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        val filter = IntentFilter().apply {
            addAction(ImageMonitorService.ACTION_REMOTE_CAPTURE)
            addAction(ImageMonitorService.ACTION_REMOTE_STOP)
            addAction(ImageMonitorService.ACTION_REMOTE_ZOOM)
            addAction(ImageMonitorService.ACTION_REMOTE_FOCUS)
            addAction(ImageMonitorService.ACTION_REMOTE_FOCUS_POINT)
            addAction(ImageMonitorService.ACTION_REMOTE_AUDIO_STOP)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(commandReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(commandReceiver, filter)
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serviceLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        if (intent?.action == ACTION_AUDIO_START) {
            startAudioCapture()
            return START_STICKY
        }
        val requestedFacing = intent?.getBooleanExtra(EXTRA_FRONT_CAMERA, useFrontCamera) ?: useFrontCamera
        val requestedAutoCapture = intent?.getBooleanExtra(EXTRA_AUTO_CAPTURE, false) ?: false
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            sendStatus("لم تبدأ جلسة الكاميرا: إذن الكاميرا غير ممنوح.")
            stopSelf()
            return START_NOT_STICKY
        }
        applyCameraRequest(requestedFacing, requestedAutoCapture)
        return Service.START_STICKY
    }

    /**
     * Switches the active, already user-approved camera session between lenses.
     * It never starts a new camera session from an inactive/background state.
     */
    private fun applyCameraRequest(front: Boolean, autoCapture: Boolean) {
        if (imageCapture == null) {
            useFrontCamera = front
            autoCaptureAfterStart = autoCapture
            startCamera()
            return
        }
        if (front != useFrontCamera) {
            autoCaptureAfterStart = autoCapture
            streamSocket?.close(1000, "camera facing changed")
            streamSocket = null
            try { ProcessCameraProvider.getInstance(this).get().unbindAll() } catch (_: Exception) { }
            imageCapture = null
            cameraControl = null
            cameraInfo = null
            useFrontCamera = front
            startCamera()
            return
        }
        if (autoCapture) {
            android.os.Handler(android.os.Looper.getMainLooper()).post { captureAndSend() }
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val smartCamera = SecurePrefs.get(this).getBoolean("smart_camera_enabled", false)
                val captureBuilder = ImageCapture.Builder()
                // Ask Camera2 for its best supported still-image edge/noise processing.
                // Unsupported request values are safely ignored by the camera HAL.
                try {
                    Camera2Interop.Extender(captureBuilder)
                        .setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                        .setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                        .setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
                } catch (_: Exception) { }
                if (smartCamera) {
                    // Smart mode prioritizes still-image quality; the original JPEG is uploaded unchanged.
                    captureBuilder
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .setJpegQuality(100)
                } else {
                    // Keep the existing standard capture configuration unchanged.
                    captureBuilder
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .setJpegQuality(88)
                }
                val capture = captureBuilder
                    .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { proxy -> analyzeForTextAndFocus(proxy) }
                provider.unbindAll()
                val selector = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                val camera = provider.bindToLifecycle(this, selector, capture, analysis)
                cameraControl = camera.cameraControl
                cameraInfo = camera.cameraInfo
                imageCapture = capture
                connectLiveStream()
                SecurePrefs.get(this).edit().putBoolean("camera_active", true).apply()
                updateNotification("جلسة ${if (useFrontCamera) "الكاميرا الأمامية" else "الكاميرا الخلفية"} نشطة بموافقتك. أرسل /capture لالتقاط صورة.")
                sendStatus("تم تشغيل جلسة الكاميرا بموافقتك. أرسل /capture للتصوير أو /stopcamera للإيقاف.")
                if (autoCaptureAfterStart) {
                    autoCaptureAfterStart = false
                    android.os.Handler(android.os.Looper.getMainLooper()).post { captureAndSend() }
                }
            } catch (e: Exception) {
                sendStatus("تعذر تشغيل الكاميرا: " + (e.message ?: "خطأ غير معروف"))
                stopSelf()
            }
        }, ContextCompat.getMainExecutor(this))
    }


    private fun connectLiveStream() {
        val prefs = SecurePrefs.get(this)
        val now = System.currentTimeMillis()
        if (!prefs.getBoolean("web_paired", false) || streamSocket != null) return
        if (now - lastStreamConnectAttemptAt < 10_000L || !streamConnecting.compareAndSet(false, true)) return
        lastStreamConnectAttemptAt = now
        val base = prefs.getString("web_base_url", "").orEmpty()
        val token = prefs.getString("web_device_token", "").orEmpty()
        if (base.isBlank() || token.isBlank()) { streamConnecting.set(false); return }
        try {
            val wsBase = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
            val request = Request.Builder().url("$wsBase/ws/device?device=${java.net.URLEncoder.encode(token, "UTF-8")}").build()
            streamSocket = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
                .newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        streamConnecting.set(false)
                        lastStreamFailureNoticeAt = 0L
                        webSocket.send(JSONObject().put("type", "status").put("cameraActive", true).toString())
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            val message = JSONObject(text)
                            if (message.optString("type") == "remote_command") {
                                when (val command = message.optString("command")) {
                                    "capture" -> captureAndSend()
                                    "camera_front_start" -> applyCameraRequest(true, false)
                                    "camera_start" -> applyCameraRequest(false, false)
                                    "capture_front" -> applyCameraRequest(true, true)
                                    "capture_back" -> applyCameraRequest(false, true)
                                    "camera_stop" -> {
                                        stopCamera("تم إيقاف جلسة الكاميرا من لوحة MANW.")
                                        stopSelf()
                                    }
                                    "focus_center" -> focusCenter()
                                    "audio_stop" -> stopAudioCapture()
                                    else -> if (command.startsWith("focus_point:")) {
                                        val parts = command.split(":")
                                        if (parts.size == 3) {
                                            val x = parts[1].toFloatOrNull()
                                            val y = parts[2].toFloatOrNull()
                                            if (x != null && y != null) focusAt(x, y)
                                        }
                                    } else if (command.startsWith("zoom:")) {
                                        command.substringAfter(":").toFloatOrNull()?.let {
                                            cameraControl?.setLinearZoom(it.coerceIn(0f, 1f))
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) { }
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                        if (streamSocket === webSocket) streamSocket = null
                        streamConnecting.set(false)
                        val failedAt = System.currentTimeMillis()
                        if (failedAt - lastStreamFailureNoticeAt >= 10 * 60_000L) {
                            lastStreamFailureNoticeAt = failedAt
                            sendStatus("انقطع اتصال البث بالموقع. سيحاول التطبيق إعادة الاتصال تلقائيًا؛ لن تتكرر رسالة التنبيه باستمرار.")
                        }
                    }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (streamSocket === webSocket) streamSocket = null
                        streamConnecting.set(false)
                    }
                })
        } catch (_: Exception) { streamConnecting.set(false) }
    }

    private fun publishLiveFrame(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (now - lastStreamFrameAt < 120L) return
        lastStreamFrameAt = now
        var bitmap: Bitmap? = null
        try {
            if (streamSocket == null) connectLiveStream()
            val socket = streamSocket ?: return
            val queuedBytes = socket.queueSize()
            // Keep latency low: drop stale frames instead of allowing the stream to lag behind.
            if (queuedBytes > 320L * 1024L) return
            bitmap = proxy.toBitmap()
            // Adaptive quality: use a sharper 720p/960px frame on good links,
            // and step down quickly when the WebSocket queue grows.
            val maxWidth = when {
                queuedBytes > 180L * 1024L -> 480
                queuedBytes > 80L * 1024L -> 720
                else -> 960
            }
            val quality = when {
                queuedBytes > 180L * 1024L -> 45
                queuedBytes > 80L * 1024L -> 58
                else -> 68
            }
            val scaled = if (bitmap.width > maxWidth) {
                val height = (bitmap.height * (maxWidth.toFloat() / bitmap.width)).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, maxWidth, height, true)
            } else bitmap
            val output = java.io.ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, output)
            if (scaled !== bitmap) scaled.recycle()
            val payload = JSONObject().put("type", "frame")
                .put("jpeg", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)).toString()
            socket.send(payload)
        } catch (_: Exception) {
            streamSocket?.close(1011, "frame encode failed")
            streamSocket = null
        } finally {
            bitmap?.recycle()
        }
    }

    /**
     * Detect text in camera frames and meter autofocus/exposure on its center,
     * equivalent to automatically tapping the text on the camera preview.
     */
    private fun analyzeForTextAndFocus(proxy: ImageProxy) {
        publishLiveFrame(proxy)
        adjustExposureFromPreview(proxy)
        val mediaImage = proxy.image
        if (mediaImage == null || !analyzing.compareAndSet(false, true)) {
            proxy.close()
            return
        }
        val analysisNow = System.currentTimeMillis()
        if (analysisNow - lastTextAnalysisAt < 1000L) {
            analyzing.set(false)
            proxy.close()
            return
        }
        lastTextAnalysisAt = analysisNow
        val input = try {
            InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
        } catch (_: Exception) {
            analyzing.set(false)
            proxy.close()
            return
        }
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        recognizer.process(input)
            .addOnSuccessListener { result ->
                val rect = result.textBlocks
                    .maxByOrNull { block ->
                        val box = block.boundingBox
                        if (box == null) 0L else box.width().toLong() * box.height().toLong()
                    }?.boundingBox
                if (rect != null && rect.width() > 0 && rect.height() > 0) {
                    val focusNow = System.currentTimeMillis()
                    if (focusNow - lastManualFocusAt < 5000L || focusNow - lastAutoFocusAt < 3000L) return@addOnSuccessListener
                    val rotation = proxy.imageInfo.rotationDegrees
                    val w = if (rotation == 90 || rotation == 270) proxy.height.toFloat() else proxy.width.toFloat()
                    val h = if (rotation == 90 || rotation == 270) proxy.width.toFloat() else proxy.height.toFloat()
                    try {
                        val point = SurfaceOrientedMeteringPointFactory(w, h)
                            .createPoint(rect.exactCenterX().coerceIn(0f, w), rect.exactCenterY().coerceIn(0f, h))
                        val action = FocusMeteringAction.Builder(
                            point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                        cameraControl?.startFocusAndMetering(action)
                        lastAutoFocusAt = System.currentTimeMillis()
                    } catch (_: Exception) { }
                }
            }
            .addOnCompleteListener {
                recognizer.close()
                analyzing.set(false)
                proxy.close()
            }
    }

    /**
     * Sample preview brightness and gently lower exposure when highlights are blown out.
     * This can preserve bright-scene detail, but cannot remove a physical lens reflection.
     */
    private fun adjustExposureFromPreview(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (now - lastExposureAdjustAt < 1500L) return
        val plane = proxy.planes.firstOrNull() ?: return
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val width = proxy.width
        val height = proxy.height
        if (width <= 0 || height <= 0 || pixelStride <= 0) return
        val stepX = (width / 32).coerceAtLeast(1)
        val stepY = (height / 24).coerceAtLeast(1)
        var sum = 0L
        var count = 0
        var highlightCount = 0
        try {
            for (y in 0 until height step stepY) {
                for (x in 0 until width step stepX) {
                    val index = y * rowStride + x * pixelStride
                    if (index < buffer.limit()) {
                        val luma = buffer.get(index).toInt() and 0xFF
                        sum += luma
                        if (luma >= 235) highlightCount++
                        count++
                    }
                }
            }
        } catch (_: Exception) { return }
        if (count == 0) return
        val averageLuma = sum / count
        val highlightRatio = highlightCount.toFloat() / count.toFloat()
        val state = cameraInfo?.exposureState ?: return
        val range = state.exposureCompensationRange
        if (range.lower > range.upper) return
        val current = state.exposureCompensationIndex
        val target = when {
            highlightRatio >= 0.08f || averageLuma >= 190L -> (current - 1).coerceAtLeast(range.lower)
            averageLuma <= 55L -> (current + 1).coerceAtMost(range.upper)
            else -> current
        }
        if (target != current) {
            lastExposureAdjustAt = now
            try { cameraControl?.setExposureCompensationIndex(target) } catch (_: Exception) { }
        }
    }

    private fun focusAt(normalizedX: Float, normalizedY: Float) {
        try {
            val x = normalizedX.coerceIn(0f, 1f)
            val y = normalizedY.coerceIn(0f, 1f)
            val factory = SurfaceOrientedMeteringPointFactory(1f, 1f)
            val point = factory.createPoint(x, y)
            val action = FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
            ).setAutoCancelDuration(5, TimeUnit.SECONDS).build()
            cameraControl?.startFocusAndMetering(action)
            lastManualFocusAt = System.currentTimeMillis()
        } catch (_: Exception) { }
    }

    private fun focusCenter() {
        try {
            val factory = SurfaceOrientedMeteringPointFactory(1f, 1f)
            val point = factory.createPoint(0.5f, 0.5f)
            val action = FocusMeteringAction.Builder(point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(3, TimeUnit.SECONDS).build()
            cameraControl?.startFocusAndMetering(action)
        } catch (_: Exception) { }
    }

    private fun captureAndSend() {
        val capture = imageCapture
        if (capture == null) {
            sendStatus("جلسة الكاميرا غير نشطة. افتح إشعار /camera ووافق على بدء الكاميرا.")
            return
        }
        if (sending) {
            sendStatus("هناك صورة قيد الالتقاط بالفعل.")
            return
        }
        sending = true
        updateNotification("جاري التقاط الصورة ورفعها فورًا إلى الموقع…")
        val original = File(cacheDir, "MANW_REMOTE_" + System.currentTimeMillis() + ".jpg")
        focusCenter()
        capture.takePicture(OutputFileOptions.Builder(original).build(),
            ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    Thread {
                        val prefs = SecurePrefs.get(this@CameraSessionService)
                        val siteEnabled = prefs.getBoolean("web_paired", false)
                        val base = prefs.getString("web_base_url", "").orEmpty()
                        val deviceToken = prefs.getString("web_device_token", "").orEmpty()
                        val siteId = AtomicReference("")
                        val siteResult = AtomicBoolean(!siteEnabled)
                        val siteUploads = CountDownLatch(if (siteEnabled) 1 else 0)

                        // Upload the camera's first JPEG directly. No enhancement/compression step
                        // is allowed to delay the first appearance of the captured image on the site.
                        if (siteEnabled) {
                            Thread {
                                try {
                                    val id = WebControlClient.upload(base, deviceToken, original, "MANW_" + original.name)
                                    siteId.set(id)
                                    siteResult.set(id.isNotBlank())
                                } catch (_: Exception) {
                                    siteResult.set(false)
                                } finally {
                                    siteUploads.countDown()
                                }
                            }.apply { name = "MANW-Instant-Site-Upload"; isDaemon = true; start() }
                        }

                        // Start Telegram upload with the captured original immediately.
                        // Image enhancement and OCR run independently and never block sending.
                        val botResult = AtomicReference(Pair(false, "تعذر إرسال الصورة"))
                        val botUploads = CountDownLatch(1)
                        Thread {
                            try { botResult.set(uploadPhoto(original, "الصورة الأصلية — إرسال فوري بعد الالتقاط")) }
                            finally { botUploads.countDown() }
                        }.apply { name = "MANW-Telegram-Instant-Upload"; isDaemon = true; start() }

                        val enhanced = File(cacheDir, "MANW_CLEAR_" + System.currentTimeMillis() + ".jpg")
                        val enhancedReady = try {
                            ImageClarity.createReadableCopy(original, enhanced)
                            true
                        } catch (_: Exception) { false }

                        val recognized = try { extractReadableText(if (enhancedReady) enhanced else original) } catch (_: Exception) { "" }
                        if (recognized.isNotBlank()) {
                            sendRecognizedText(recognized)
                            try {
                                siteUploads.await(90, TimeUnit.SECONDS)
                                val id = siteId.get()
                                if (siteEnabled && id.isNotBlank()) {
                                    WebControlClient.updateMediaText(base, deviceToken, id, recognized)
                                }
                            } catch (_: Exception) { }
                        }
                        try {
                            botUploads.await(120, TimeUnit.SECONDS)
                            siteUploads.await(120, TimeUnit.SECONDS)
                        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }

                        val botOk = botResult.get().first
                        val siteOk = siteResult.get()
                        if (botOk && siteOk) {
                            original.delete()
                            enhanced.delete()
                            sendStatus((if (siteEnabled) "الصورة ظهرت على الموقع فور اكتمال رفعها، وتم إرسال النسخة المحسّنة إلى البوت." else "تم تحسين الصورة وإرسالها إلى البوت؛ الهاتف غير مقترن بالموقع.") +
                                if (recognized.isNotBlank()) " وتم استخراج نص السؤال والاختيارات." else "")
                        } else {
                            val failures = buildList {
                                if (!botOk) add("تعذر إرسالها إلى البوت")
                                if (!siteOk) add("تعذر رفعها إلى الموقع")
                            }.joinToString(" و ")
                            val botReason = botResult.get().second.takeIf { !botOk }?.let { " سبب فشل البوت: $it." }.orEmpty()
                            val pendingDir = File(filesDir, "manw_pending_photos").apply { mkdirs() }
                            val pendingFile = File(pendingDir, original.name)
                            try {
                                original.copyTo(pendingFile, overwrite = true)
                                PendingPhotoSyncWorker.enqueue(
                                    this@CameraSessionService, pendingFile,
                                    telegramDone = botOk, websiteDone = siteOk
                                )
                                original.delete()
                                sendStatus("تم التقاط الصورة. " + failures + "." + botReason +
                                    " تم حفظ نسخة دائمة داخل التطبيق وستُعاد محاولة إرسالها تلقائيًا عند عودة الإنترنت.")
                            } catch (queueError: Exception) {
                                sendStatus("تم التقاط الصورة. " + failures + "." + botReason +
                                    " تعذر تجهيز إعادة الإرسال التلقائي؛ النسخة المحلية ما زالت محفوظة داخل ملفات التطبيق.")
                            }
                        }
                        sending = false
                        updateNotification(if (audioActive) "الكاميرا والميكروفون نشطان بموافقتك." else "جلسة الكاميرا نشطة. أرسل /capture للتصوير أو /stopcamera للإيقاف.")
                    }.apply { name = "MANW-Capture-Processing"; isDaemon = true; start() }
                }
                override fun onError(exception: ImageCaptureException) {
                    sending = false
                    sendStatus("تعذر التقاط الصورة: " + (exception.message ?: "خطأ"))
                    updateNotification("جلسة الكاميرا نشطة. أرسل /capture لإعادة المحاولة.")
                }
            })
    }


    private fun startAudioCapture() {
        if (audioActive) return
        if (imageCapture == null || !SecurePrefs.get(this).getBoolean("camera_active", false) || streamSocket == null) {
            sendStatus("لا يمكن تشغيل الصوت: ابدأ جلسة الكاميرا واربط الموقع أولاً.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            sendStatus("لم يبدأ الميكروفون؛ إذن أندرويد غير ممنوح.")
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID,
                    buildNotification("الميكروفون والكاميرا يعملان بعد موافقتك. أوقف الصوت من لوحة MANW أو الهاتف."),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            }
            val sampleRate = 16000
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) throw IllegalStateException("إعدادات تسجيل الصوت غير مدعومة")
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, sampleRate / 5)
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw IllegalStateException("تعذر تهيئة الميكروفون")
            }
            audioRecord = recorder
            recorder.startRecording()
            audioActive = true
            streamSocket?.send(JSONObject().put("type", "audio_status").put("active", true).toString())
            updateNotification("الميكروفون والكاميرا يعملان بموافقتك. أوقف الصوت من لوحة MANW.")
            audioThread = Thread {
                val buffer = ByteArray(3200) // 100 ms of mono 16 kHz PCM16
                while (audioActive && !Thread.currentThread().isInterrupted) {
                    val count = try { recorder.read(buffer, 0, buffer.size) } catch (_: Exception) { -1 }
                    if (count > 0) {
                        val socket = streamSocket
                        if (socket != null && socket.queueSize() < 256L * 1024L) {
                            val encoded = Base64.encodeToString(buffer.copyOf(count), Base64.NO_WRAP)
                            socket.send(JSONObject().put("type", "audio_frame").put("pcm", encoded).toString())
                        }
                    } else if (count < 0) break
                }
                if (audioActive) stopAudioCapture()
            }.apply { name = "MANW-Audio-Stream"; isDaemon = true; start() }
            sendStatus("بدأ بث الصوت المباشر بعد موافقتك. أوقفه من الموقع أو أرسل /audio_stop.")
        } catch (e: Exception) {
            stopAudioCapture()
            sendStatus("تعذر تشغيل بث الصوت: " + (e.message ?: "خطأ"))
        }
    }

    private fun stopAudioCapture() {
        audioActive = false
        val recorder = audioRecord
        audioRecord = null
        try { recorder?.stop() } catch (_: Exception) { }
        try { recorder?.release() } catch (_: Exception) { }
        audioThread?.interrupt()
        audioThread = null
        streamSocket?.send(JSONObject().put("type", "audio_status").put("active", false).toString())
        if (Build.VERSION.SDK_INT >= 29 && imageCapture != null) {
            try {
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, buildNotification("جلسة الكاميرا نشطة بموافقتك. أرسل /capture للتصوير."),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
            } catch (_: Exception) { }
        }
    }

    private fun uploadPhoto(file: File, caption: String): Pair<Boolean, String> {
        val prefs = SecurePrefs.get(this)
        val token = prefs.getString("bot_token", "") ?: ""
        val chatId = prefs.getString("chat_id", "") ?: ""
        if (token.isBlank() || chatId.isBlank()) return Pair(false, "بيانات البوت غير مكتملة")
        if (!file.exists() || file.length() <= 0L) return Pair(false, "ملف الصورة غير موجود أو فارغ")
        val uploadFile = WeakNetworkImage.compress(file, cacheDir)
        val savedBytes = file.length()
        val uploadBytes = uploadFile.length()
        val progressMessageId = sendUploadProgressMessage(token, chatId)
        if (uploadBytes < savedBytes) {
            val savedPercent = ((savedBytes - uploadBytes) * 100L / savedBytes.coerceAtLeast(1L)).toInt()
            editUploadProgress(token, chatId, progressMessageId, 0, "تم تجهيز نسخة موفرة للبيانات؛ تقليل الحجم بنسبة $savedPercent%. جاري الرفع.")
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(150, TimeUnit.SECONDS)
            .build()
        val photoResult = try {
            val photoBody = uploadFile.asRequestBody("image/jpeg".toMediaType())
            val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("photo", uploadFile.name, photoBody)
                .addFormDataPart("caption", caption).build()
            var lastReportedPercent = -1
            var lastReportedAt = 0L
            val progressBody = object : RequestBody() {
                override fun contentType() = multipart.contentType()
                override fun contentLength() = multipart.contentLength()
                override fun writeTo(sink: BufferedSink) {
                    val total = contentLength()
                    var uploaded = 0L
                    val countingSink = object : ForwardingSink(sink) {
                        override fun write(source: Buffer, byteCount: Long) {
                            super.write(source, byteCount)
                            uploaded += byteCount
                            if (total > 0L && progressMessageId > 0L) {
                                val percent = ((uploaded * 100L) / total).toInt().coerceIn(0, 99)
                                val now = System.currentTimeMillis()
                                if (percent >= lastReportedPercent + 5 || now - lastReportedAt >= 1200L) {
                                    lastReportedPercent = percent
                                    lastReportedAt = now
                                    progressExecutor.execute { editUploadProgress(token, chatId, progressMessageId, percent) }
                                }
                            }
                        }
                    }
                    val buffered = countingSink.buffer()
                    multipart.writeTo(buffered)
                    buffered.flush()
                }
            }
            val request = Request.Builder()
                .url("https://api.telegram.org/bot" + token + "/sendPhoto")
                .post(progressBody).build()
            client.newCall(request).execute().use { response ->
                val json = JSONObject(response.body?.string().orEmpty())
                val ok = response.isSuccessful && json.optBoolean("ok")
                if (ok) {
                    if (progressMessageId > 0L) editUploadProgress(token, chatId, progressMessageId, 100, "تم رفع الصورة 100% ووصلت إلى تيليجرام بنجاح ✅")
                    Pair(true, json.optJSONObject("result")?.optLong("message_id", -1L)?.toString() ?: "ok")
                } else {
                    val reason = json.optString("description", "HTTP " + response.code)
                    if (progressMessageId > 0L) editUploadProgress(token, chatId, progressMessageId, lastReportedPercent.coerceAtLeast(0), "تعذر إرسالها كصورة: $reason — جاري تجربة إرسالها كملف.")
                    Pair(false, reason)
                }
            }
        } catch (e: Exception) {
            Pair(false, e.message ?: "خطأ اتصال أثناء رفع الصورة")
        }
        if (photoResult.first) { if (uploadFile !== file) uploadFile.delete(); return photoResult }

        // Telegram may reject a photo because of its photo-size/dimension rules.
        // Retry as a document so the captured image can still reach the user's chat.
        val documentResult = try {
            val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("document", uploadFile.name, uploadFile.asRequestBody("image/jpeg".toMediaType()))
                .addFormDataPart("caption", caption)
                .build()
            val request = Request.Builder()
                .url("https://api.telegram.org/bot" + token + "/sendDocument")
                .post(multipart)
                .build()
            client.newCall(request).execute().use { response ->
                val json = JSONObject(response.body?.string().orEmpty())
                if (response.isSuccessful && json.optBoolean("ok")) {
                    if (progressMessageId > 0L) editUploadProgress(token, chatId, progressMessageId, 100, "تم إرسال الصورة كملف إلى تيليجرام بنجاح ✅")
                    Pair(true, "تم الإرسال كملف بعد رفض تيليجرام إرسالها كصورة")
                } else {
                    Pair(false, json.optString("description", "HTTP " + response.code))
                }
            }
        } catch (e: Exception) {
            Pair(false, e.message ?: "خطأ اتصال أثناء إعادة المحاولة كملف")
        }
        if (uploadFile !== file) uploadFile.delete()
        return if (documentResult.first) documentResult
        else Pair(false, "sendPhoto: ${photoResult.second}; sendDocument: ${documentResult.second}")
    }

    private fun sendUploadProgressMessage(token: String, chatId: String): Long {
        return try {
            val body = FormBody.Builder().add("chat_id", chatId)
                .add("text", "📸 تم التقاط الصورة. جاري تجهيزها ورفعها إلى تيليجرام: 0%").build()
            val request = Request.Builder().url("https://api.telegram.org/bot" + token + "/sendMessage").post(body).build()
            OkHttpClient().newCall(request).execute().use { response ->
                val json = JSONObject(response.body?.string().orEmpty())
                if (response.isSuccessful && json.optBoolean("ok")) json.optJSONObject("result")?.optLong("message_id", -1L) ?: -1L else -1L
            }
        } catch (_: Exception) { -1L }
    }

    private fun editUploadProgress(token: String, chatId: String, messageId: Long, percent: Int, customText: String? = null) {
        try {
            val text = customText ?: "⬆️ جاري رفع الصورة إلى تيليجرام: $percent%"
            val body = FormBody.Builder().add("chat_id", chatId)
                .add("message_id", messageId.toString()).add("text", text).build()
            val request = Request.Builder().url("https://api.telegram.org/bot" + token + "/editMessageText").post(body).build()
            OkHttpClient().newCall(request).execute().close()
        } catch (_: Exception) { }
    }

    private fun extractReadableText(file: File): String {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val image = InputImage.fromFilePath(this, Uri.fromFile(file))
            Tasks.await(recognizer.process(image)).text.trim().take(3500)
        } finally { recognizer.close() }
    }

    private fun sendRecognizedText(text: String) {
        val prefs = SecurePrefs.get(this)
        val token = prefs.getString("bot_token", "") ?: ""
        val chatId = prefs.getString("chat_id", "") ?: ""
        if (token.isBlank() || chatId.isBlank()) return
        try {
            val body = FormBody.Builder().add("chat_id", chatId)
                .add("text", "النص المستخرج آلياً من الصورة (قد يحتاج مراجعة):\n" + text.take(3500)).build()
            val request = Request.Builder().url("https://api.telegram.org/bot" + token + "/sendMessage").post(body).build()
            OkHttpClient().newCall(request).execute().close()
        } catch (_: Exception) { }
    }

    private fun sendStatus(message: String) {
        val prefs = SecurePrefs.get(this)
        val token = prefs.getString("bot_token", "") ?: ""
        val chatId = prefs.getString("chat_id", "") ?: ""
        if (token.isBlank() || chatId.isBlank()) return
        Thread {
            try {
                val body = FormBody.Builder().add("chat_id", chatId).add("text", message).build()
                val request = Request.Builder().url("https://api.telegram.org/bot" + token + "/sendMessage").post(body).build()
                OkHttpClient().newCall(request).execute().close()
            } catch (_: Exception) { }
        }.start()
    }

    private fun stopCamera(message: String) {
        stopAudioCapture()
        streamSocket?.close(1000, "camera stopped")
        streamSocket = null
        ProcessCameraProvider.getInstance(this).get().unbindAll()
        imageCapture = null
        SecurePrefs.get(this).edit().putBoolean("camera_active", false).apply()
        sendStatus(message)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "جلسة الكاميرا", NotificationManager.IMPORTANCE_LOW)
            channel.description = "إشعار دائم ومرئي أثناء تشغيل الكاميرا بموافقة المستخدم"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("MANW — الكاميرا نشطة")
            .setContentText(message)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun updateNotification(message: String) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification(message))
    }

    override fun onDestroy() {
        stopAudioCapture()
        streamSocket?.close(1000, "service stopped")
        streamSocket = null
        try { ProcessCameraProvider.getInstance(this).get().unbindAll() } catch (_: Exception) { }
        imageCapture = null
        cameraControl = null
        cameraInfo = null
        SecurePrefs.get(this).edit().putBoolean("camera_active", false).apply()
        analysisExecutor.shutdown()
        progressExecutor.shutdown()
        if (receiverRegistered) {
            try { unregisterReceiver(commandReceiver) } catch (_: Exception) { }
            receiverRegistered = false
        }
        serviceLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        serviceLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
