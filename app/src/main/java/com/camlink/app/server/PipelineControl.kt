package com.camlink.app.server

/**
 * In-process bridge between the Compose UI and the running StreamService.
 *
 * The UI and the streaming service live in the same Android process, so
 * there is no reason for the app's own controls to round-trip through
 * 127.0.0.1:8080. Talking to the pipeline directly makes bitrate,
 * resolution, recording and snapshot controls apply immediately (and lets
 * the UI know whether they were applied at all).
 *
 * The embedded HTTP API uses the [ControlHandler] interface directly, so
 * remote/dashboard clients are unaffected.
 *
 * [register] is called by StreamService when the pipeline is alive and
 * [unregister] when it stops, so `isRunning` doubles as "the pipeline is
 * currently up".
 */
object PipelineControl {

    @Volatile
    private var handler: ControlHandler? = null

    val isRunning: Boolean get() = handler != null

    fun register(controlHandler: ControlHandler) {
        handler = controlHandler
    }

    fun unregister(controlHandler: ControlHandler) {
        if (handler === controlHandler) handler = null
    }

    fun setBitrateKbps(kbps: Int): Boolean = withHandler { it.setBitrateKbps(kbps) }

    fun setResolution(width: Int, height: Int): Boolean =
        withHandler { it.setResolution(width, height) }

    fun requestKeyFrame(): Boolean = withHandler { it.requestKeyFrame() }

    fun setUdpDestination(ip: String, port: Int): Boolean =
        withHandler { it.setUdpDestination(ip, port) }

    fun setMjpegQuality(quality: Int): Boolean = withHandler { it.setMjpegQuality(quality) }

    fun setMjpegResolution(width: Int, height: Int): Boolean =
        withHandler { it.setMjpegResolution(width, height) }

    fun startRecording(): Boolean = handler?.startRecording() ?: false

    fun stopRecording(): Boolean = handler?.stopRecording() ?: false

    fun takeSnapshot(): Boolean = handler?.takeSnapshot() ?: false

    fun startStream(): Boolean = handler?.startStream() ?: false

    fun stopStream(): Boolean = handler?.stopStream() ?: false

    /** Runs [block] against the live pipeline, returning false when it is not running. */
    private inline fun withHandler(block: (ControlHandler) -> Unit): Boolean {
        val h = handler ?: return false
        block(h)
        return true
    }
}
