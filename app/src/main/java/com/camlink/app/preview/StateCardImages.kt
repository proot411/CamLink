package com.camlink.app.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Log
import com.camlink.app.model.PlaceholderKind
import java.io.File

/**
 * Image banners for the state cards. A picked image is copied into
 * app storage at pick time (downscaled to fit the encoder canvas and
 * re-encoded as WEBP), so the gallery URI's transient permission is
 * never needed again — the card survives reboots and provider changes.
 *
 * Existence of the file IS the setting: no file → the card falls back
 * to the customizable text, which is why there is no extra DataStore key.
 */
object StateCardImages {

    private const val TAG = "StateCardImages"
    private const val DIR = "state_cards"
    private const val MAX_WIDTH = 1920
    private const val MAX_HEIGHT = 1080
    private const val WEBP_QUALITY = 90

    fun fileFor(context: Context, kind: PlaceholderKind): File {
        val name = when (kind) {
            PlaceholderKind.DEVICE_LOST -> "device_lost.webp"
            PlaceholderKind.NO_SIGNAL -> "no_signal.webp"
        }
        return File(File(context.applicationContext.filesDir, DIR), name)
    }

    fun exists(context: Context, kind: PlaceholderKind): Boolean =
        fileFor(context, kind).exists()

    /**
     * Imports a picked image: decode (EXIF-aware on API 28+), exact-scale
     * to fit 1920×1080, write WEBP atomically (tmp + rename). Returns
     * `null` on success or a user-facing error message.
     *
     * Runs disk/CPU work — call from an IO dispatcher.
     */
    fun import(context: Context, kind: PlaceholderKind, uri: Uri): String? {
        val app = context.applicationContext
        return try {
            val mime = app.contentResolver.getType(uri) ?: "unknown"
            val decoded = decode(app, uri)
            if (decoded == null) {
                Log.e(TAG, "decode failed for $uri ($mime)")
                return "Could not decode the picked image ($mime)"
            }

            val fitted = if (decoded.width > MAX_WIDTH || decoded.height > MAX_HEIGHT) {
                val scale = minOf(
                    MAX_WIDTH.toFloat() / decoded.width,
                    MAX_HEIGHT.toFloat() / decoded.height,
                )
                val scaled = Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }

            val target = fileFor(app, kind)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            val ok = tmp.outputStream().use { out ->
                fitted.compress(webpFormat(), WEBP_QUALITY, out)
            }
            val size = "${fitted.width}x${fitted.height}"
            fitted.recycle()
            if (!ok || !tmp.renameTo(target)) {
                tmp.delete()
                return "Could not save the image"
            }
            Log.i(TAG, "imported ${kind.name} banner $size ($mime)")
            null
        } catch (e: Exception) {
            Log.e(TAG, "import failed", e)
            e.message ?: "Image import failed"
        }
    }

    /**
     * One decode pass. ImageDecoder (API 28+) first: it applies EXIF
     * rotation and decodes HEIF, both of which BitmapFactory skips —
     * then the classic bounds+sample path as fallback.
     */
    private fun decode(app: Context, uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            val direct = runCatching {
                val source = ImageDecoder.createSource(app.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val scale = minOf(
                        1.0,
                        MAX_WIDTH.toDouble() / info.size.width,
                        MAX_HEIGHT.toDouble() / info.size.height,
                    )
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1),
                    )
                }
            }.getOrElse {
                Log.w(TAG, "ImageDecoder path failed (${it.message}); BitmapFactory fallback")
                null
            }
            if (direct != null) return direct
        }
        return decodeWithBitmapFactory(app, uri)
    }

    private fun decodeWithBitmapFactory(app: Context, uri: Uri): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // Bounds-only pass: decodeStream returns null HERE BY DESIGN —
        // only the out* fields are filled. (Treating that null as failure
        // is what made every pick report "could not read".)
        app.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            var sample = 1
            while (bounds.outWidth / sample > MAX_WIDTH ||
                bounds.outHeight / sample > MAX_HEIGHT
            ) {
                sample *= 2
            }
            app.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(
                    it,
                    null,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "BitmapFactory decode failed", e)
        null
    }

    /**
     * Sampled decode for rendering; `null` when there is no image or it
     * cannot be read (the caller then falls back to text).
     */
    fun load(context: Context, kind: PlaceholderKind, maxWidth: Int): Bitmap? {
        val file = fileFor(context, kind)
        if (!file.exists()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            file.inputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxWidth.coerceAtLeast(1)) sample *= 2
            file.inputStream().use {
                BitmapFactory.decodeStream(
                    it,
                    null,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Removes the banner; the card falls back to text. */
    fun clear(context: Context, kind: PlaceholderKind): Boolean =
        runCatching { fileFor(context.applicationContext, kind).delete() }.getOrDefault(false)

    private fun webpFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY
        else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
}
