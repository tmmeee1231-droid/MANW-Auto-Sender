package com.manw.autosender

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.pow

/**
 * On-device adaptive enhancement for MANW remote captures.
 * This is a lightweight post-processing pipeline; it does not claim to reproduce
 * the device manufacturer's proprietary camera ISP.
 */
object ImageClarity {
    fun createReadableCopy(source: File, target: File) {
        // Estimate scene brightness from a tiny preview before decoding the full image.
        val previewOptions = BitmapFactory.Options().apply { inSampleSize = 16 }
        val preview = BitmapFactory.decodeFile(source.absolutePath, previewOptions)
            ?: throw IllegalArgumentException("تعذر قراءة الصورة")
        val averageLuma = estimateAverageLuma(preview)
        preview.recycle()

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalArgumentException("بيانات الصورة غير صالحة")
        }

        // Retain more detail than the previous 2048px cap while controlling memory use.
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 3072) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample.coerceAtLeast(1)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(source.absolutePath, options)
            ?: throw IllegalArgumentException("تعذر فك ترميز الصورة")

        val exif = ExifInterface(source.absolutePath)
        val orientation = exif.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    postRotate(90f)
                    postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    postRotate(270f)
                    postScale(-1f, 1f)
                }
            }
        }
        val oriented = Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height, matrix, true
        )
        if (oriented !== decoded) decoded.recycle()

        // Lift shadows gently in dark scenes and protect highlights in bright scenes.
        val exposure = when {
            averageLuma < 48f -> 1.30f
            averageLuma < 78f -> 1.18f
            averageLuma > 205f -> 0.88f
            averageLuma > 175f -> 0.94f
            else -> 1.04f
        }
        val saturation = 1.07f
        val contrast = 1.06f
        val gamma = when {
            averageLuma < 65f -> 0.88f
            averageLuma > 190f -> 1.04f
            else -> 0.96f
        }

        val row = IntArray(oriented.width)
        for (y in 0 until oriented.height) {
            oriented.getPixels(row, 0, oriented.width, 0, y, oriented.width, 1)
            for (x in row.indices) {
                val pixel = row[x]
                val a = pixel ushr 24 and 0xFF
                var r = pixel ushr 16 and 0xFF
                var g = pixel ushr 8 and 0xFF
                var b = pixel and 0xFF

                val luma = (0.213f * r + 0.715f * g + 0.072f * b)
                // A small luminance-dependent lift avoids crushing dark details.
                val shadowLift = if (luma < 90f) (90f - luma) / 90f * 7f else 0f
                r = toneChannel(r, exposure, contrast, gamma, shadowLift)
                g = toneChannel(g, exposure, contrast, gamma, shadowLift)
                b = toneChannel(b, exposure, contrast, gamma, shadowLift)

                val newLuma = 0.213f * r + 0.715f * g + 0.072f * b
                r = (newLuma + (r - newLuma) * saturation).toInt().coerceIn(0, 255)
                g = (newLuma + (g - newLuma) * saturation).toInt().coerceIn(0, 255)
                b = (newLuma + (b - newLuma) * saturation).toInt().coerceIn(0, 255)
                row[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
            oriented.setPixels(row, 0, oriented.width, 0, y, oriented.width, 1)
        }

        FileOutputStream(target).use { stream ->
            if (!oriented.compress(Bitmap.CompressFormat.JPEG, 94, stream)) {
                throw IllegalStateException("تعذر حفظ النسخة المحسّنة")
            }
        }
        oriented.recycle()
    }

    private fun estimateAverageLuma(bitmap: Bitmap): Float {
        val stepX = (bitmap.width / 64).coerceAtLeast(1)
        val stepY = (bitmap.height / 64).coerceAtLeast(1)
        val pixels = IntArray(((bitmap.width + stepX - 1) / stepX) * ((bitmap.height + stepY - 1) / stepY))
        val count = bitmap.width.coerceAtLeast(1)
        var total = 0L
        var samples = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val p = bitmap.getPixel(x, y)
                total += (0.213f * (p ushr 16 and 0xFF) +
                    0.715f * (p ushr 8 and 0xFF) +
                    0.072f * (p and 0xFF)).toLong()
                samples++
                x += stepX
            }
            y += stepY
        }
        return if (samples == 0) 128f else total.toFloat() / samples
    }

    private fun toneChannel(
        value: Int,
        exposure: Float,
        contrast: Float,
        gamma: Float,
        shadowLift: Float
    ): Int {
        var v = value * exposure + shadowLift
        v = (v - 128f) * contrast + 128f
        val normalized = (v / 255f).coerceIn(0f, 1f)
        // Soft highlight roll-off retains more detail near white than hard clipping.
        val rolled = if (normalized > 0.78f) {
            0.78f + (normalized - 0.78f) * 0.55f
        } else normalized
        return (rolled.toDouble().pow(gamma.toDouble()) * 255.0)
            .toInt().coerceIn(0, 255)
    }
}
