package com.camlink.app.service

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.MediaFormat
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.camlink.app.MainApplication
import com.camlink.app.R
import com.camlink.app.encoder.H264Encoder
import com.camlink.app.model.AppSettings
import com.camlink.app.model.EncoderStatus
import com.camlink.app.model.StreamState
import com.camlink.app.preview.MjpegBroadcaster
import com.camlink.app.preview.PreviewBridge
import com.camlink.app.record.Mp4Recorder
import com.camlink.app.record.SnapshotSaver
import com.camlink.app.server.ControlHandler
import com.camlink.app.server.HttpServer
import com.camlink.app.server.PipelineControl
import com.camlink.app.stream.MpegTsMuxer
import com.camlink.app.stream.UdpStreamer
import com.camlink.app.stream.rtsp.RtspServer
import com.camlink.app.stream.rtsp.RtspStreamInfo
import com.camlink.app.uvc.KotlinUvcBackend
import com.camlink.app.uvc.UvcNegotiated
import com.camlink.app.uvc.UvcSource
import com.camlink.app.uvc.UvcSourceStats
import com.camlink.app.uvc.UsbDeviceWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service owning the whole video pipeline:
 *
 * ```
 * UVC device → decoder bitmaps → GlPipeline ─┬→ preview surface (UI)
 *                                            ├→ encoder input surface → H264Encoder
 *                                                    ├→ MpegTsMuxer → UdpStreamer (udp:5000)
 *                                                    ├→ RtspServer   (rtsp:8554/live)
 *                                                    ├→ Mp4Recorder  (on demand)
 *                                                    └→ HttpServer MJPEG (dashboard)
 * ```
 *
 * Commands arrive from two directions: the in-process Compose UI through
 * [PipelineControl] and remote clients through the embedded [HttpServer] —
 * both land on [ControlHandler], implemented by this service.
 */
class StreamService : android.app.Service(), ControlHandler {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CamLink-pipeline").apply { isDaemon = true }
    }

    private lateinit var appSettings: AppSettings
    private var usbWatcher: UsbDeviceWatcher? = null

    private var backend: UvcSource? = null
    private var negotiated: UvcNegotiated? = null
    private var httpServer: HttpServer? = null
    private var rtspServer: RtspServer? = null
    private var mjpeg: MjpegBroadcaster? = null
    private var recorder: Mp4Recorder? = null

    private var encoder: H264Encoder? = null
    private var muxer: MpegTsMuxer? = null
    private var udpStreamer: UdpStreamer? = null
    private var encoderFormat: MediaFormat? = null

    private val pipelineUp = AtomicBoolean(false)
    private val streamUp = AtomicBoolean(false)
    private val tornDown = AtomicBoolean(false)
    /** Set while [openPipeline] runs — blocks duplicate START intents. */
    private val opening = AtomicBoolean(false)

    private var activeDeviceName: String = ""

    // FPS accounting (decoder thread → status once per second).
    private val frameCounter = AtomicLong(0)
    private val encodedCounter = AtomicLong(0)
    private val lastFpsAt = AtomicLong(0)
    private var lastMeasuredFps: Double = 0.0

    private var batteryReceiver: BroadcastReceiver? = null

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        appSettings = AppSettings(this)
        PipelineControl.register(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val deviceId = intent.getIntExtra(EXTRA_DEVICE_ID, -1)
                startAsForeground()
                // USB attach + permission grant can both fire START for
                // the same device; a second openPipeline would race the
                // HTTP/RTSP binds and tear the first one down.
                if (deviceId != -1 && !pipelineUp.get() &&
                    opening.compareAndSet(false, true)
                ) {
                    startPipeline(deviceId)
                } else {
                    Log.i(TAG, "START ignored (device=$deviceId, up=${pipelineUp.get()}, opening=${opening.get()})")
                }
            }
            ACTION_STOP -> stopPipelineAndSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopPipeline()
        // Queue a no-op behind any pending teardown and wait for it —
        // shutdownNow() must not kill teardown before it runs.
        try {
            mainExecutor.submit { }.get(3, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
        serviceScope.cancel()
        mainExecutor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Pipeline startup / teardown
    // ------------------------------------------------------------------

    private fun startAsForeground() {
        val notification = buildNotification("CamLink starting…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startPipeline(deviceId: Int) {
        mainExecutor.execute {
            try {
                openPipeline(deviceId)
            } catch (t: Throwable) {
                Log.e(TAG, "Pipeline start failed", t)
                StreamState.update { it.copy(lastError = t.message ?: "start failed") }
                stopPipelineAndSelf()
            } finally {
                opening.set(false)
            }
        }
    }

    private fun openPipeline(deviceId: Int) {
        tornDown.set(false)
        Log.i(TAG, "openPipeline: resolving device id=$deviceId")
        val watcher = UsbDeviceWatcher(this).also { it.register() }
        usbWatcher = watcher
        val device: UsbDevice? = watcher.findDevice(deviceId)
        if (device == null) {
            Log.w(TAG, "openPipeline: device id=$deviceId not in UsbManager.deviceList " +
                "(attached=${watcher.devices.value.map { it.deviceId }})")
            StreamState.update { it.copy(lastError = "USB device disappeared") }
            stopPipelineAndSelf()
            return
        }
        if (!watcher.hasPermission(device)) {
            Log.w(TAG, "openPipeline: no USB permission for ${device.deviceName}")
            StreamState.update { it.copy(lastError = "USB permission not granted") }
            stopPipelineAndSelf()
            return
        }

        activeDeviceName = device.productName?.takeIf { it.isNotBlank() }
            ?: String.format("VID_%04X&PID_%04X", device.vendorId, device.productId)

        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val newBackend = KotlinUvcBackend(usbManager, device)

        val settings = runBlockingSettings()

        // HTTP dashboard first: its control surface should exist before
        // anything can go wrong with the camera.
        val server = HttpServer(settingsHttpPort(), appSettings, this)
        server.start()
        httpServer = server
        Log.i(TAG, "HTTP dashboard listening on :${AppSettings.DEFAULT_HTTP_PORT}")

        val broadcaster = MjpegBroadcaster(server).also {
            it.setQuality(settings.mjpegQuality)
            it.setResolution(settings.mjpegResolution.width, settings.mjpegResolution.height)
        }
        mjpeg = broadcaster

        val rtsp = RtspServer(port = settings.rtspPort, streamInfo = {
            val n = negotiated
            RtspStreamInfo(
                width = n?.width ?: 0,
                height = n?.height ?: 0,
                frameRate = n?.fps?.toInt() ?: 30,
                // The encoder hands out Annex-B (start codes included);
                // SDP wants the bare NAL bytes.
                sps = lastSps?.let { stripStartCode(it) },
                pps = lastPps?.let { stripStartCode(it) },
            )
        })
        rtsp.onError = { msg -> Log.w(TAG, "RTSP: $msg") }
        rtsp.start()
        rtspServer = rtsp
        Log.i(TAG, "RTSP server listening on :${settings.rtspPort}")

        recorder = Mp4Recorder(this)

        StreamState.update {
            it.copy(
                deviceName = activeDeviceName,
                deviceId = deviceId.toString(),
                httpPort = AppSettings.DEFAULT_HTTP_PORT,
                httpServerUp = true,
                rtspPort = settings.rtspPort,
                rtspUp = true,
                lastError = null
            )
        }

        registerBatteryReceiver()

        Log.i(TAG, "Starting UVC session (preferred ${settings.resolution.width}x" +
            "${settings.resolution.height})…")
        val negotiatedResult = newBackend.start(
            preferredSize = settings.resolution.width to settings.resolution.height,
            onFrame = ::onCameraFrame,
            onStats = ::onUvcStats,
            onError = { t ->
                Log.e(TAG, "UVC error", t)
                StreamState.update { s -> s.copy(lastError = t.message ?: "UVC error") }
            }
        )
        backend = newBackend
        negotiated = negotiatedResult

        pipelineUp.set(true)
        PreviewBridge.gl.onError = { t ->
            StreamState.update { it.copy(lastError = t.message ?: "GL error") }
        }

        StreamState.update {
            it.copy(
                previewing = true,
                format = negotiatedResult.format,
                transfer = negotiatedResult.transfer,
                resolution = "${negotiatedResult.width}x${negotiatedResult.height}",
                targetFps = negotiatedResult.fps.toInt().coerceIn(1, 120),
                bitrateKbps = settings.bitrateKbps,
                udpDestinationIp = settings.destinationIp,
                udpDestinationPort = settings.destinationPort,
                phoneIpAddress = localIpAddress()
            )
        }
        updateNotification()
        Log.i(
            TAG,
            "Preview up: $activeDeviceName ${negotiatedResult.width}x${negotiatedResult.height}" +
                " ${negotiatedResult.format}/${negotiatedResult.transfer}"
        )
    }

    private fun onCameraFrame(frame: Bitmap) {
        PreviewBridge.latestFrame = frame
        PreviewBridge.gl.submitFrame(frame)
        mjpeg?.onFrame(frame)

        frameCounter.incrementAndGet()
        val now = System.nanoTime()
        val last = lastFpsAt.get()
        if (now - last >= 1_000_000_000L && lastFpsAt.compareAndSet(last, now)) {
            val count = frameCounter.getAndSet(0)
            lastMeasuredFps = count / ((now - last) / 1_000_000_000.0)
            val udp = udpStreamer
            StreamState.update {
                it.copy(
                    measuredFps = lastMeasuredFps,
                    // Surface the sender's real counters once a second so
                    // the dashboard's UDP row means something.
                    udpPacketsSent = udp?.packetsSent ?: it.udpPacketsSent,
                    udpSendErrors = udp?.sendErrors ?: it.udpSendErrors,
                )
            }
        }
    }

    private fun onUvcStats(stats: UvcSourceStats) {
        StreamState.update {
            it.copy(droppedFrames = stats.droppedFrames)
        }
    }

    private fun stopPipeline() {
        if (!pipelineUp.getAndSet(false) && httpServer == null) return
        mainExecutor.execute { teardown() }
    }

    private fun teardown() {
        if (!tornDown.compareAndSet(false, true)) return
        stopStreamInternal()

        backend?.stop()
        backend = null

        runCatching { rtspServer?.stop() }
        rtspServer = null
        runCatching { httpServer?.stop() }
        httpServer = null
        mjpeg?.release()
        mjpeg = null
        recorder = null

        usbWatcher?.unregister()
        usbWatcher = null
        unregisterBatteryReceiver()

        StreamState.update {
            it.copy(
                previewing = false,
                streaming = false,
                encoderStatus = EncoderStatus.IDLE,
                rtspUp = false,
                rtspClients = 0,
                httpServerUp = false,
                measuredFps = 0.0
            )
        }
        PipelineControl.unregister(this)
        stopSelf()
    }

    private fun stopPipelineAndSelf() {
        pipelineUp.set(false)
        if (tornDown.get() && httpServer == null) {
            stopSelf()
            return
        }
        mainExecutor.execute { teardown() }
    }

    // ------------------------------------------------------------------
    // Encoder / stream stage
    // ------------------------------------------------------------------

    override fun startStream(): Boolean {
        if (streamUp.get()) return true
        if (!pipelineUp.get()) return false
        // Async on the pipeline thread: MediaCodec setup takes ~100ms and
        // callers include the UI thread. Success is reported through
        // StreamState (encoderStatus RUNNING / ERROR).
        mainExecutor.execute { startStreamInternal() }
        return true
    }

    private fun startStreamInternal(): Boolean {
        if (streamUp.get()) return true
        val n = negotiated ?: return false
        val settings = runBlockingSettings()

        StreamState.update {
            it.copy(encoderStatus = EncoderStatus.STARTING, streaming = false, lastError = null)
        }

        return try {
            val mux = MpegTsMuxer { packet -> udpStreamer?.offer(packet) }
            muxer = mux

            val udp = UdpStreamer().also {
                it.start(settings.destinationIp, settings.destinationPort)
            }
            udpStreamer = udp

            val enc = H264Encoder(
                width = settings.resolution.width,
                height = settings.resolution.height,
                bitrateBps = settings.bitrateKbps * 1000,
                frameRate = n.fps.toInt().coerceIn(15, 60),
                keyFrameIntervalSeconds = settings.keyFrameIntervalSeconds,
                listener = encoderListener
            )
            encoder = enc

            // The encoder hands back its input surface; GL draws every
            // frame into it from now on (the preview keeps its own).
            val inputSurface = enc.start()
            PreviewBridge.gl.setEncoderSurface(inputSurface)

            streamUp.set(true)
            StreamState.update {
                it.copy(
                    encoderStatus = EncoderStatus.RUNNING,
                    streaming = true,
                    bitrateKbps = settings.bitrateKbps,
                    totalEncodedFrames = 0,
                    udpPacketsSent = 0,
                    udpSendErrors = 0,
                )
            }
            encodedCounter.set(0)
            updateNotification()
            Log.i(TAG, "Stream started → udp://${settings.destinationIp}:${settings.destinationPort}")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Stream start failed", t)
            StreamState.update {
                it.copy(
                    encoderStatus = EncoderStatus.ERROR,
                    streaming = false,
                    lastError = t.message ?: "encoder failed"
                )
            }
            stopStreamInternal()
            false
        }
    }

    override fun stopStream(): Boolean {
        if (!streamUp.get()) return true
        mainExecutor.execute { stopStreamInternal() }
        return true
    }

    private fun stopStreamInternal() {
        if (!streamUp.getAndSet(false) && encoder == null) return

        val wasRecording = recorder?.isRecording == true
        if (wasRecording) stopRecording()

        PreviewBridge.gl.setEncoderSurface(null)
        encoder?.stop()
        encoder = null
        encoderFormat = null
        lastSps = null
        lastPps = null

        udpStreamer?.stop()
        udpStreamer = null
        muxer?.reset()
        muxer = null

        StreamState.update {
            it.copy(
                encoderStatus = EncoderStatus.STOPPED,
                streaming = false,
                measuredFps = if (it.previewing) it.measuredFps else 0.0
            )
        }
        updateNotification()
    }

    private val encoderListener = object : H264Encoder.Listener {
        override fun onCodecConfig(sps: ByteArray, pps: ByteArray) {
            lastSps = sps
            lastPps = pps
            muxer?.setParameterSets(sps, pps)
        }

        override fun onOutputFormatChanged(format: MediaFormat) {
            encoderFormat = format
            // Recording can be requested before the encoder reports its
            // format (it only fires once, at encoder start) — finish the
            // preparation here when that happened.
            if (recorder?.isRecording == false && recordArmed.get()) {
                recordArmed.set(false)
                if (recorder?.prepare(format) == true) {
                    recordStartedAt = System.currentTimeMillis()
                    StreamState.update { it.copy(recording = true, recordSeconds = 0) }
                }
            }
        }

        override fun onAccessUnit(annexB: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean) {
            muxer?.writeAccessUnit(annexB, presentationTimeUs, isKeyFrame)
            rtspServer?.onAccessUnit(annexB, presentationTimeUs, isKeyFrame)
            if (recorder?.isRecording == true) {
                recorder?.writeAccessUnit(annexB, presentationTimeUs, isKeyFrame)
                val secs = (System.currentTimeMillis() - recordStartedAt) / 1000
                StreamState.update { it.copy(recordSeconds = secs) }
            }
            val count = encodedCounter.incrementAndGet()
            if (count % 30 == 0L) {
                StreamState.update { it.copy(totalEncodedFrames = count) }
            }
        }

        override fun onEncoderError(message: String, error: Throwable?) {
            Log.e(TAG, "Encoder error: $message", error)
            StreamState.update {
                it.copy(encoderStatus = EncoderStatus.ERROR, lastError = message, streaming = false)
            }
        }
    }

    // ------------------------------------------------------------------
    // ControlHandler — UI + HTTP dashboard entry points
    // ------------------------------------------------------------------

    override fun setBitrateKbps(kbps: Int) {
        encoder?.let {
            it.setBitrate(kbps * 1000)
            StreamState.update { s -> s.copy(bitrateKbps = kbps) }
        }
    }

    override fun setResolution(width: Int, height: Int) {
        val preset = com.camlink.app.model.ResolutionPreset.entries
            .firstOrNull { it.width == width && it.height == height } ?: return
        serviceScope.launch { appSettings.update(resolution = preset) }
        if (!streamUp.get()) return
        // Rebuild the encoder stage at the new canvas size; the preview
        // (UVC session + GL) keeps running through the swap.
        mainExecutor.execute {
            stopStreamInternal()
            startStreamInternal()
        }
    }

    override fun requestKeyFrame() {
        encoder?.requestKeyFrame()
    }

    override fun setUdpDestination(ip: String, port: Int) {
        udpStreamer?.updateDestination(ip, port)
        StreamState.update { it.copy(udpDestinationIp = ip, udpDestinationPort = port) }
    }

    override fun setMjpegQuality(quality: Int) {
        mjpeg?.setQuality(quality)
        StreamState.update { it.copy(mjpegQuality = quality) }
    }

    override fun setMjpegResolution(width: Int, height: Int) {
        mjpeg?.setResolution(width, height)
        StreamState.update { it.copy(mjpegResolution = "${width}x$height") }
    }

    private val recordArmed = AtomicBoolean(false)
    private var recordStartedAt = 0L

    override fun startRecording(): Boolean {
        if (!streamUp.get()) return false
        val rec = recorder ?: return false
        if (rec.isRecording) return false
        val format = encoderFormat ?: run {
            // Encoder hasn't reported its format yet — arm and let
            // onOutputFormatChanged finish the job.
            recordArmed.set(true)
            return true
        }
        if (!rec.prepare(format)) return false
        recordStartedAt = System.currentTimeMillis()
        StreamState.update { it.copy(recording = true, recordSeconds = 0) }
        updateNotification()
        return true
    }

    override fun stopRecording(): Boolean {
        val rec = recorder ?: return false
        recordArmed.set(false)
        if (!rec.isRecording) return false
        val name = rec.stop()
        StreamState.update {
            it.copy(recording = false, recordSeconds = 0, lastError = it.lastError)
        }
        Log.i(TAG, "Recording saved: $name")
        updateNotification()
        return true
    }

    override fun takeSnapshot(): Boolean {
        val frame = PreviewBridge.latestFrame ?: return false
        if (frame.isRecycled) return false
        mainExecutor.execute {
            // The decoder may recycle/reuse the bitmap while this task
            // waited in the queue — never touch a dead frame.
            if (frame.isRecycled) return@execute
            val result = runCatching { SnapshotSaver.save(this, frame) }
                .getOrElse { SnapshotSaver.Result(false, null, it.message ?: "snapshot failed") }
            StreamState.update {
                it.copy(
                    lastError = if (result.ok) it.lastError
                    else result.error ?: "snapshot failed"
                )
            }
            Log.i(TAG, if (result.ok) "Snapshot saved: ${result.fileName}" else "Snapshot failed")
        }
        return true
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    @Volatile
    private var lastSps: ByteArray? = null

    @Volatile
    private var lastPps: ByteArray? = null

    /** Drops a leading 00 00 00 01 / 00 00 01 start code from a NAL unit. */
    private fun stripStartCode(nal: ByteArray): ByteArray = when {
        nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
            nal[2] == 0.toByte() && nal[3] == 1.toByte() -> nal.copyOfRange(4, nal.size)
        nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
            nal[2] == 1.toByte() -> nal.copyOfRange(3, nal.size)
        else -> nal
    }

    private fun runBlockingSettings(): com.camlink.app.model.StreamSettings =
        kotlinx.coroutines.runBlocking { appSettings.current() }

    private fun settingsHttpPort(): Int = AppSettings.DEFAULT_HTTP_PORT

    private fun localIpAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val addresses = interfaces.nextElement().inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        return address.hostAddress ?: ""
                    }
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
                StreamState.update { it.copy(batteryPercent = percent) }
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            // System broadcasts reach NOT_EXPORTED receivers fine, and the
            // flag satisfies targetSdk 34+'s receiver-export requirement.
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        batteryReceiver = receiver
    }

    private fun unregisterBatteryReceiver() {
        batteryReceiver?.let {
            runCatching { unregisterReceiver(it) }
        }
        batteryReceiver = null
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, MainApplication.CHANNEL_STREAMING)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle("CamLink")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification() {
        if (!pipelineUp.get()) return
        val s = StreamState.stats.value
        val text = buildString {
            append(s.deviceName.ifEmpty { "USB video" })
            if (s.streaming) append(" · STREAMING")
            if (s.recording) append(" · REC")
            if (!s.streaming && !s.recording) append(" · preview")
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(text)) }
    }

    companion object {
        private const val TAG = "StreamService"
        private const val ACTION_START = "com.camlink.app.action.START"
        private const val ACTION_STOP = "com.camlink.app.action.STOP"
        private const val EXTRA_DEVICE_ID = "device_id"
        private const val NOTIFICATION_ID = 42

        /** Starts the foreground pipeline for the given USB device. */
        fun start(context: Context, deviceId: Int) {
            val intent = Intent(context, StreamService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_DEVICE_ID, deviceId)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Stops the pipeline and the service. */
        fun stop(context: Context) {
            val intent = Intent(context, StreamService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
