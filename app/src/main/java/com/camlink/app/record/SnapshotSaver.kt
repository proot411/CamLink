package com.camlink.app.record

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves still JPEGs of the current preview frame into `Pictures/CamLink/`
 * (MediaStore on API 29+, DCIM on API 26–28).
 *
 * Runs on the caller's thread and compresses synchronously — the source
 * bitmap may be recycled by the camera decoder immediately afterwards, so
 * the pixels must be consumed inside this call.
 */
object SnapshotSaver {

    /** Result of one save attempt. */
    data class Result(val ok: Boolean, val fileName: String?, val error: String?)

    fun save(context: Context, frame: Bitmap, quality: Int = 92): Result {
        val name = "CamLink_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"

        return try {
            if (frame.isRecycled) {
                return Result(false, null, "frame was recycled")
            }
            val bytes = ByteArrayOutputStream()
            if (!frame.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 100), bytes)) {
                return Result(false, null, "JPEG compression failed")
            }
            val data = bytes.toByteArray()
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/CamLink"
                    )
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                ) ?: return Result(false, null, "MediaStore insert failed")
                context.contentResolver.openOutputStream(uri)?.use { it.write(data) }
                    ?: return Result(false, null, "Could not open output stream")
                Result(true, name, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    "CamLink"
                )
                dir.mkdirs()
                val file = File(dir, name)
                file.writeBytes(data)
                Result(true, name, null)
            }
        } catch (e: Exception) {
            Result(false, null, e.message ?: "Snapshot failed")
        }
    }
}
