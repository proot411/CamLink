package com.camlink.app.uvc

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import dev.branowl.uvc.UvcCameraSession
import dev.branowl.uvc.UvcPixelFormat
import dev.branowl.uvc.UvcSessionStats
import dev.branowl.uvc.UvcTransferType
import java.io.IOException

/**
 * [UvcSource] backed by the vendored kotlin-uvc-camera library, which
 * handles both transfer paths: isochronous webcams via the Rust
 * usbdevfs transport (`android-usb-iso`) and bulk capture cards via
 * Android's built-in `bulkTransfer`.
 *
 * Frames arrive already decoded as ARGB_8888 [android.graphics.Bitmap]s
 * on the library's decoder thread — the GL pipeline takes it from there.
 */
class KotlinUvcBackend(
    private val usbManager: UsbManager,
    private val device: UsbDevice
) : UvcSource {

    private var session: UvcCameraSession? = null

    override val deviceInfo: UvcDeviceInfo = UvcDeviceInfo(
        deviceId = device.deviceId,
        name = device.productName?.takeIf { it.isNotBlank() }
            ?: String.format("VID_%04X&PID_%04X", device.vendorId, device.productId),
        vendorId = device.vendorId,
        productId = device.productId,
        hasPermission = usbManager.hasPermission(device)
    )

    @Throws(IOException::class)
    override fun start(
        preferredSize: Pair<Int, Int>?,
        onFrame: (android.graphics.Bitmap) -> Unit,
        onStats: ((UvcSourceStats) -> Unit)?,
        onError: (Throwable) -> Unit
    ): UvcNegotiated {
        // The preferred resolution first, then the library's sensible
        // defaults so a device that can't do the requested size still
        // comes up (possibly smaller) instead of failing outright.
        val resolutions = buildList {
            preferredSize?.let { add(it) }
            addAll(UvcCameraSession.DEFAULT_PREFERRED_RESOLUTIONS)
        }

        val statsHandler: ((UvcSessionStats) -> Unit)? = onStats?.let { report ->
            { s: UvcSessionStats ->
                report(
                    UvcSourceStats(
                        assembledFrames = s.assembledFrames,
                        decodedFrames = s.decodedFrames,
                        droppedFrames = s.droppedIncompleteFrames + s.droppedErrFrames,
                        lastDecodeMs = s.lastDecodeMs
                    )
                )
            }
        }

        val newSession = UvcCameraSession(
            usbManager = usbManager,
            device = device,
            preferredResolutions = resolutions,
            // MJPEG first: at 1080p, uncompressed YUYV exceeds USB 2.0
            // bandwidth, so MJPEG is the only viable high-res mode.
            preferredFormats = listOf(UvcPixelFormat.MJPEG, UvcPixelFormat.YUYV),
            onFrame = onFrame,
            onStats = statsHandler,
            onError = onError
        )

        val negotiated = try {
            newSession.start()
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.message ?: "Failed to start UVC session", e)
        }

        session = newSession
        return UvcNegotiated(
            width = negotiated.frame.width,
            height = negotiated.frame.height,
            fps = negotiated.frame.defaultFps,
            format = negotiated.frame.format.name,
            transfer = if (negotiated.altSetting.transferType == UvcTransferType.ISOCHRONOUS) {
                "isoc"
            } else {
                "bulk"
            }
        )
    }

    override fun stop() {
        val s = session
        session = null
        try {
            s?.close()
        } catch (_: Exception) {
            // close() already swallows its own teardown failures; anything
            // here means the session was already dead.
        }
    }
}
