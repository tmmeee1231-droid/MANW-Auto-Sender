package com.manw.autosender

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream

/**
 * Creates a small JPEG copy for slow/mobile connections.
 * The original is never modified; text remains readable by retaining up to 1600px.
 */
object WeakNetworkImage {
    fun compress(source: File, cacheDir: File): File {
        if (!source.exists() || source.length() <= 0L) return source
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return source

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeFile(source.absolutePath, options) ?: return source
        val target = File(cacheDir, "MANW_LOW_DATA_${System.currentTimeMillis()}.jpg")
        try {
            FileOutputStream(target).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 58, out)
            }
            if (target.length() > 450L * 1024L) {
                FileOutputStream(target, false).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 46, out)
                }
            }
            return if (target.exists() && target.length() in 1..(2L * 1024L * 1024L)) target else source
        } catch (_: Exception) {
            target.delete()
            return source
        } finally {
            bitmap.recycle()
        }
    }
}
