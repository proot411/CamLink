package com.camlink.app.uvc

import android.graphics.Bitmap

/**
 * A connected USB video device: a webcam or an HDMI capture card that
 * exposes the USB Video Class (or a Macrosilicon-equivalent interface).
 */
data class UvcDeviceInfo(
    /** Stable id for the current connection ([android.hardware.usb.UsbDevice.deviceId]). */
    val deviceId: Int,
    /** Product name when the device reports one, else a VID:PID fallback. */
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean
)

/** Result of UVC probe/commit negotiation with the device. */
data class UvcNegotiated(
    val width: Int,
    val height: Int,
    /** Frame rate the device advertises as default for this frame descriptor. */
    val fps: Float,
    /** "MJPEG" or "YUYV". */
    val format: String,
    /** "isoc" (isochronous, typical webcams) or "bulk" (typical capture cards). */
    val transfer: String
)

/**
 * Capture backend abstraction. The project spikes two implementations on
 * real hardware (kotlin-uvc-camera now; saki4510t UVCCamera as fallback)
 * and keeps exactly one — this interface is what makes that swap cheap.
 */
interface UvcSource {

    val deviceInfo: UvcDeviceInfo

    /**
     * Opens the device, negotiates a mode and starts delivering decoded
     * frames. @throws IOException when the device refuses every mode.
     */
    @Throws(java.io.IOException::class)
    fun start(
        preferredSize: Pair<Int, Int>?,
        onFrame: (Bitmap) -> Unit,
        onStats: ((UvcSourceStats) -> Unit)? = null,
        onError: (Throwable) -> Unit
    ): UvcNegotiated

    /** Stops streaming and releases the USB interface. Idempotent. */
    fun stop()
}

/** Backend-neutral per-second capture statistics (mapped from the library's own stats). */
data class UvcSourceStats(
    val assembledFrames: Long,
    val decodedFrames: Long,
    val droppedFrames: Long,
    val lastDecodeMs: Float
)
