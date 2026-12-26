package com.camlink.app.record

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the encoded H.264 access units to an MP4 file.
 *
 * The encoder drains into this class on its own thread, so all methods are
 * synchronized on the instance. Samples arrive as Annex-B access units
 * straight from MediaCodec (same bytes the UDP/RTSP outputs send) —
 * MediaMuxer parses the start codes itself.
 *
 * Files land in `Movies/CamLink/` (MediaStore on API 29+, direct path on
 * API 26–28 where WRITE_EXTERNAL_STORAGE is declared).
 */
class Mp4Recorder(private val context: Context) {

    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var started = false
    private var outputUri: android.net.Uri? = null
    private var outputFile: File? = null
    private var startPtsUs = 0L
    private var framesWritten = 0L

    val isRecording: Boolean
        get() = synchronized(this) { started }

    /** File name of the current/last recording, for status display. */
    var currentFileName: String = ""
        private set

    /**
     * Prepares a new file. Called once when the encoder reports its
     * output format (which carries the SPS/PPS codec config).
     *
     * @return true when the file is ready to receive samples.
     */
    @Synchronized
    fun prepare(format: MediaFormat): Boolean {
        if (started) return false
        return try {
            val name = "CamLink_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            currentFileName = name

            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/CamLink"
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                ) ?: return false
                val stream = context.contentResolver.openOutputStream(uri)
                    ?: return false
                stream.close()
                outputUri = uri
                muxer = MediaMuxer(
                    context.contentResolver.openFileDescriptor(uri, "w")!!.fileDescriptor,
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                )
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "CamLink"
                )
                dir.mkdirs()
                val file = File(dir, name)
                outputFile = file
                @Suppress("DEPRECATION")
                muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            trackIndex = muxer!!.addTrack(format)
            muxer!!.start()
            started = true
            framesWritten = 0
            Log.i(TAG, "Recording to $currentFileName")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start recording: ${e.message}")
            releaseInternal(success = false)
            false
        }
    }

    /** Writes one encoded access unit. [ptsUs] is the encoder's timestamps. */
    @Synchronized
    fun writeAccessUnit(annexB: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        if (!started) return
        val m = muxer ?: return
        try {
            if (framesWritten == 0L) startPtsUs = ptsUs
            val buffer = ByteBuffer.wrap(annexB)
            val info = MediaCodec.BufferInfo().apply {
                offset = 0
                size = annexB.size
                presentationTimeUs = ptsUs - startPtsUs
                flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            }
            m.writeSampleData(trackIndex, buffer, info)
            framesWritten++
        } catch (e: Exception) {
            Log.w(TAG, "writeSampleData failed, stopping recording: ${e.message}")
            releaseInternal(success = framesWritten > 0)
        }
    }

    /**
     * Finalizes the file.
     *
     * @return the saved file name when the recording produced samples,
     *   or null when nothing was written (the empty file is discarded).
     */
    @Synchronized
    fun stop(): String? {
        if (!started) return null
        val hadFrames = framesWritten > 0
        val name = currentFileName
        releaseInternal(success = hadFrames)
        return if (hadFrames) name else null
    }

    private fun releaseInternal(success: Boolean) {
        val m = muxer
        muxer = null
        started = false
        trackIndex = -1
        try {
            m?.stop()
        } catch (_: Exception) {
        }
        try {
            m?.release()
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= 29) {
            outputUri?.let { uri ->
                try {
                    if (success) {
                        val values = ContentValues().apply {
                            put(MediaStore.Video.Media.IS_PENDING, 0)
                        }
                        context.contentResolver.update(uri, values, null, null)
                    } else {
                        context.contentResolver.delete(uri, null, null)
                    }
                } catch (_: Exception) {
                }
            }
            outputUri = null
        } else {
            outputFile?.let { file ->
                if (!success || file.length() == 0L) file.delete()
            }
            outputFile = null
        }
        framesWritten = 0
    }

    companion object {
        private const val TAG = "Mp4Recorder"
    }
}
