package com.camlink.app.preview

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface

/**
 * Renders the customizable state slates ("No capture device connected",
 * "No HDMI signal", or whatever the user types) as full-canvas bitmaps
 * that flow through the exact same path as camera frames — preview
 * surface, encoder input (so OBS sees the card too) and the dashboard's
 * MJPEG view.
 *
 * Each card prefers its uploaded image banner (drawn contained and
 * centered on the slate) and falls back to the mono text message when no
 * image is set — image-or-text is one setting, not two.
 *
 * Visual language matches the app: near-black `#0E1117` slate, mono text
 * in the user-chosen palette color, hairline border in the same color at
 * low alpha. Sized to the encoder canvas so it letterboxes into the
 * preview exactly like video does (never distorted).
 */
object PlaceholderCard {

    private const val BACKGROUND = 0xFF0E1117.toInt()
    private const val MAX_LINES = 6

    /**
     * Builds one slate. Cheap enough to re-render when the message,
     * color or banner changes; callers should cache on that key.
     *
     * @param image optional uploaded banner; when present it replaces
     * the text entirely (text is the no-image fallback).
     */
    fun render(
        message: String,
        colorArgb: Int,
        width: Int,
        height: Int,
        image: Bitmap? = null,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(BACKGROUND)

        if (image != null && !image.isRecycled) {
            // Contained: fit inside the canvas, centered, never stretched.
            val scale = minOf(
                width.toFloat() / image.width,
                height.toFloat() / image.height,
            )
            val dw = image.width * scale
            val dh = image.height * scale
            val left = (width - dw) / 2f
            val top = (height - dh) / 2f
            val dst = RectF(left, top, left + dw, top + dh)
            canvas.drawBitmap(image, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
            // Hairline frame in the card color, same as the text slate.
            val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (width * 0.002f).coerceAtLeast(1f)
                color = (colorArgb and 0x00FFFFFF) or (0x40 shl 24)
            }
            canvas.drawRect(dst, frame)
            return bitmap
        }

        val text = message.ifBlank { "\u2014" }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colorArgb
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.CENTER
            textSize = (width * 0.045f).coerceAtLeast(20f)
        }

        val maxWidth = width * 0.84f
        val lines = wrap(text, paint, maxWidth).take(MAX_LINES)
        val lineHeight = paint.textSize * 1.35f
        val totalHeight = lineHeight * lines.size
        val fm = paint.fontMetrics
        // Center the block: first baseline = center - half block + ascent gap.
        var baseline = height / 2f - totalHeight / 2f - fm.ascent
        for (line in lines) {
            canvas.drawText(line, width / 2f, baseline, paint)
            baseline += lineHeight
        }

        // Hairline frame in the message color, alpha-cut — no glow, no gradient.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = (width * 0.002f).coerceAtLeast(1f)
        paint.color = (colorArgb and 0x00FFFFFF) or (0x40 shl 24)
        val inset = width * 0.018f
        canvas.drawRect(inset, inset, width - inset, height - inset, paint)
        return bitmap
    }

    /** Greedy word wrap; over-long single words split by character. */
    private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
        if (paint.measureText(text) <= maxWidth) return listOf(text)
        val lines = mutableListOf<String>()
        var line = ""
        for (word in text.split(Regex("\\s+"))) {
            val candidate = if (line.isEmpty()) word else "$line $word"
            if (paint.measureText(candidate) <= maxWidth) {
                line = candidate
                continue
            }
            if (line.isNotEmpty()) {
                lines += line
                line = ""
            }
            // Word alone wider than the slate: hard-split it.
            var chunk = ""
            for (ch in word) {
                if (paint.measureText(chunk + ch) > maxWidth && chunk.isNotEmpty()) {
                    lines += chunk
                    chunk = ch.toString()
                } else {
                    chunk += ch
                }
            }
            line = chunk
        }
        if (line.isNotEmpty()) lines += line
        return lines
    }

    /** ARGB int → "#RRGGBB" for logs/debug. */
    fun toHex(colorArgb: Int): String = String.format("#%06X", colorArgb and 0xFFFFFF)
}
