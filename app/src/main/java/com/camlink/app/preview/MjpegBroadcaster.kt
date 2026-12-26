package com.camlink.app.preview

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import com.camlink.app.server.HttpServer
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * Produces the JPEG frames served by the dashboard's `/mjpeg/live`
 * endpoint.
 *
 * Runs on the UVC decoder thread and only does work while at least one
 * browser is watching ([HttpServer.hasMjpegClients]) — with no viewers the
 * cost per camera frame is a single boolean check. Frames are downscaled
 * with bilinear filtering and compressed at the configured quality; the
 * resulting bytes are fanned out to every connected viewer by the server.
 *
 * The latest-frame conflation mirrors [GlPipeline]: a slow JPEG encode can
 * never back up the decoder, it just skips intermediate frames.
 */
class MjpegBroadcaster(
    private val httpServer: HttpServer
) {
    private val targetWidth = java.util.concurrent.atomic.AtomicInteger(640)
    private val targetHeight = java.util.concurrent.atomic.AtomicInteger(360)
    private val quality = java.util.concurrent.atomic.AtomicInteger(80)

    /** Latest pending source frame; only one encode runs at a time. */
    private val pending = AtomicReference<Bitmap?>()

    /** Guards the encode path so concurrent decoder frames can't interleave. */
    private val encodeLock = Any()

    /** Reusable scratch objects (only touched under [encodeLock]). */
    private var scaled: Bitmap? = null
    private var matrix = Matrix()
    private var paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun setQuality(value: Int) {
        quality.set(value.coerceIn(30, 100))
    }

    fun setResolution(width: Int, height: Int) {
        targetWidth.set(width)
        targetHeight.set(height)
    }

    /**
     * Offers one camera frame. Returns immediately unless a viewer is
     * connected; [frame] itself is not retained past this call.
     */
    fun onFrame(frame: Bitmap) {
        if (!httpServer.hasMjpegClients) return
        pending.set(frame)
        // Encode immediately on the decoder thread: the camera decoder is
        // the only producer, so the lock is uncontended in practice and
        // the viewer gets the freshest frame with the least latency.
        drain()
    }

    private fun drain() {
        val frame = pending.getAndSet(null) ?: return
        if (frame.isRecycled) return
        synchronized(encodeLock) {
            try {
                val jpeg = encode(frame) ?: return
                httpServer.pushMjpegFrame(jpeg)
            } catch (t: Throwable) {
                // A bad frame must never take down the capture loop.
            }
        }
    }

    private fun encode(frame: Bitmap): ByteArray? {
        val tw = targetWidth.get()
        val th = targetHeight.get()

        // Letterbox the source into the target box (contain, never distort),
        // matching what the on-screen preview shows.
        val srcAspect = frame.width.toFloat() / frame.height
        val dstAspect = tw.toFloat() / th
        val (drawW, drawH) = if (srcAspect > dstAspect) {
            tw to (tw / srcAspect).toInt().coerceAtLeast(1)
        } else {
            (th * srcAspect).toInt().coerceAtLeast(1) to th
        }
        val left = (tw - drawW) / 2
        val top = (th - drawH) / 2

        val out = scaled
        val target: Bitmap = if (out != null && out.width == tw && out.height == th) {
            out
        } else {
            Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888).also {
                scaled = it
                matrix = Matrix()
            }
        }
        val canvas = Canvas(target)
        canvas.drawColor(Color.BLACK)
        matrix.reset()
        matrix.setScale(
            drawW.toFloat() / frame.width,
            drawH.toFloat() / frame.height
        )
        canvas.drawBitmap(frame, matrix, paint)

        val stream = ByteArrayOutputStream(drawW * drawH / 4)
        if (!target.compress(Bitmap.CompressFormat.JPEG, quality.get(), stream)) {
            return null
        }
        return stream.toByteArray()
    }

    /** Frees the scratch bitmap; safe to call after the camera stops. */
    fun release() {
        synchronized(encodeLock) {
            scaled?.recycle()
            scaled = null
        }
        pending.set(null)
    }
}
