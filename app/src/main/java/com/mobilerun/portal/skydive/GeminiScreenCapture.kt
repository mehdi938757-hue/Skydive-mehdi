package com.mobilerun.portal.skydive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Grabs fresh screenshots from a MediaProjection for the Gemini agent. Only used while a Skydive
 * session runs; the projection is stopped when the session ends.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class GeminiScreenCapture(
    context: Context,
    projectionData: Intent,
    private val onStopped: () -> Unit,
) {
    private val app = context.applicationContext
    private val wm = app.getSystemService(WindowManager::class.java)!!
    private val main = Handler(Looper.getMainLooper())
    private val projection: MediaProjection? = runCatching {
        app.getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, projectionData)
    }.getOrNull()
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!closed) onStopped()
        }
    }
    @Volatile private var closed = false
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var width = 0
    private var height = 0

    init {
        val p = projection
        if (p == null) {
            closed = true
        } else {
            runCatching { p.registerCallback(callback, main) }
            runCatching { ensureDisplay() }
        }
    }

    private fun ensureDisplay() {
        val p = projection ?: return
        if (closed) return
        val bounds = wm.maximumWindowMetrics.bounds
        val w = bounds.width().coerceAtLeast(1)
        val h = bounds.height().coerceAtLeast(1)
        if (display != null && w == width && h == height) return
        releaseDisplay()
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        val d = p.createVirtualDisplay(
            "GeminiSkydive",
            w, h,
            app.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface,
            null,
            main,
        )
        if (d == null) {
            runCatching { r.close() }
            return
        }
        reader = r
        display = d
        width = w
        height = h
    }

    private fun releaseDisplay() {
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
    }

    /** Blocking: waits briefly for a frame, crops it to the screen and returns a small JPEG. */
    fun captureJpeg(maxDim: Int = 1024, quality: Int = 62): ByteArray? {
        if (closed) return null
        runCatching { ensureDisplay() }
        val r = reader ?: return null
        val image = awaitImage(r) ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val w = image.width
            val h = image.height
            if (w <= 0 || h <= 0 || pixelStride <= 0) return null
            val rowPadding = rowStride - pixelStride * w
            val paddedWidth = w + rowPadding / pixelStride
            val raw = Bitmap.createBitmap(paddedWidth, h, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            raw.copyPixelsFromBuffer(buffer)
            val cropped = if (paddedWidth != w) Bitmap.createBitmap(raw, 0, 0, w, h) else raw
            if (cropped !== raw) raw.recycle()
            val maxSide = maxOf(cropped.width, cropped.height)
            val scale = if (maxSide > maxDim) maxDim.toFloat() / maxSide else 1f
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    cropped,
                    (cropped.width * scale).roundToInt().coerceAtLeast(1),
                    (cropped.height * scale).roundToInt().coerceAtLeast(1),
                    true,
                )
            } else cropped
            try {
                val out = ByteArrayOutputStream()
                val ok = scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                return if (ok) out.toByteArray() else null
            } finally {
                if (scaled !== cropped) scaled.recycle()
                cropped.recycle()
            }
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { image.close() }
        }
    }

    private fun awaitImage(r: ImageReader): Image? {
        val deadline = SystemClock.uptimeMillis() + 900
        while (!closed) {
            val image = runCatching { r.acquireLatestImage() }.getOrNull()
            if (image != null) return image
            if (SystemClock.uptimeMillis() >= deadline) return null
            try {
                Thread.sleep(30)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    fun close() {
        if (closed && projection == null) return
        closed = true
        releaseDisplay()
        runCatching { projection?.unregisterCallback(callback) }
        runCatching { projection?.stop() }
    }
}
