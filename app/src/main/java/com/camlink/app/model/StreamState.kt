package com.camlink.app.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class EncoderStatus { IDLE, STARTING, RUNNING, ERROR, STOPPED }

/**
 * Snapshot of everything the pipeline is doing. [StreamState] is the
 * single source of truth: the StreamService writes, the Compose UI and
 * the embedded HTTP dashboard (GET /api/status) both read.
 */
data class LiveStats(
    /** True while the H.264 encoder is running (the stream is out). */
    val streaming: Boolean = false,
    /** True while a UVC device is open and delivering preview frames. */
    val previewing: Boolean = false,
    val encoderStatus: EncoderStatus = EncoderStatus.IDLE,
    val deviceName: String = "",
    val deviceId: String = "",
    /** Negotiated UVC pixel format: MJPEG or YUYV. */
    val format: String = "",
    /** UVC transfer type: "isoc" (webcams) or "bulk" (capture cards). */
    val transfer: String = "",
    val resolution: String = "",
    val targetFps: Int = 30,
    val measuredFps: Double = 0.0,
    val bitrateKbps: Int = 0,
    val batteryPercent: Int = -1,
    val udpDestinationIp: String = "",
    val udpDestinationPort: Int = 0,
    val udpPacketsSent: Long = 0,
    val udpSendErrors: Long = 0,
    val rtspUp: Boolean = false,
    val rtspPort: Int = 0,
    val rtspClients: Int = 0,
    val httpPort: Int = 8080,
    val httpServerUp: Boolean = false,
    val mjpegQuality: Int = 80,
    /** Dashboard MJPEG preview size, "640x360". */
    val mjpegResolution: String = "640x360",
    val recording: Boolean = false,
    val recordSeconds: Long = 0,
    val totalEncodedFrames: Long = 0,
    val droppedFrames: Long = 0,
    val lastError: String? = null,
    val phoneIpAddress: String = ""
)

object StreamState {
    private val _stats = MutableStateFlow(LiveStats())
    val stats: StateFlow<LiveStats> = _stats

    fun update(block: (LiveStats) -> LiveStats) {
        _stats.update(block)
    }

    fun reset() {
        _stats.value = LiveStats()
    }
}
