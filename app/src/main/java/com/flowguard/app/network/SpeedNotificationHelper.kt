package com.flowguard.app.network

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.core.graphics.drawable.IconCompat
import java.util.Locale

object SpeedNotificationHelper {

    private val paintLock = Any()

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val transparentIcon: IconCompat by lazy {
        val bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        IconCompat.createWithBitmap(bmp)
    }

    fun createTransparentIcon(): IconCompat = transparentIcon

    fun createSpeedStatusBarIcon(totalBytesPerSec: Long): IconCompat {
        val safeRate = totalBytesPerSec.coerceAtLeast(0L)
        val (topText, bottomText) = when {
            safeRate < 1024L -> safeRate.toString() to "B/s"
            safeRate < 1024L * 1024L -> {
                val kb = safeRate / 1024.0
                val str = if (kb >= 100.0) String.format(Locale.US, "%.0f", kb)
                else String.format(Locale.US, "%.1f", kb)
                str to "KB/s"
            }
            else -> {
                val mb = safeRate / (1024.0 * 1024.0)
                val str = if (mb >= 10.0) String.format(Locale.US, "%.0f", mb)
                else String.format(Locale.US, "%.1f", mb)
                str to "MB/s"
            }
        }

        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        synchronized(paintLock) {
            canvas.drawText(topText, 32f, 34f, valuePaint)
            canvas.drawText(bottomText, 32f, 58f, unitPaint)
        }
        return IconCompat.createWithBitmap(bitmap)
    }

    fun formatRate(bytesPerSec: Long): String {
        val safeRate = bytesPerSec.coerceAtLeast(0L)
        return when {
            safeRate < 1024L -> "$safeRate B/s"
            safeRate < 1024L * 1024L -> String.format(Locale.US, "%.1f KB/s", safeRate / 1024.0)
            else -> String.format(Locale.US, "%.2f MB/s", safeRate / (1024.0 * 1024.0))
        }
    }
}
