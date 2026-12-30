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
import com.camlink.app.model.PlaceholderKind
import com.camlink.app.model.StreamState
import com.camlink.app.model.StreamSettings
import com.camlink.app.preview.MjpegBroadcaster
import com.camlink.app.preview.PlaceholderCard
import com.camlink.app.preview.PreviewBridge
import com.camlink.app.preview.StateCardImages
import com.camlink.app.record.Mp4Recorder
import com.camlink.app.record.SnapshotSaver
import com.camlink.app.server.ControlHandler
import com.camlink.app.server.HttpServer
import com.camlink.app.server.PipelineControl
import com.camlink.app.stream.MpegTsMuxer
import com.camlink.app.stream.UdpStreamer
import com.camlink.app.stream.rtsp.RtspServer
import com.camlink.app.stream.rtsp.RtspStreamInfo
import com.camlink.app.uvc.HdmiSignalReader
import com.camlink.app.uvc.KotlinUvcBackend
import com.camlink.app.uvc.UvcNegotiated
import com.camlink.app.uvc.UvcSource
import com.camlink.app.uvc.UvcSourceStats
import com.camlink.app.uvc.UsbDeviceWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    private var activeDeviceId: Int = -1

    /** MS2109 D7 HDMI-signal flag reader (null while no device is open). */
    private var signalReader: HdmiSignalReader? = null

    /** Schedules the reader after UVC settles; cancelled on teardown/loss. */
    private var signalJob: Job? = null

    /** Renders the customizable state card at 10 fps while a placeholder owns the picture. */
    private var placeholderFeeder: Job? = null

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

        // SERVICES switches apply live: every settings emission diffs the
        // three outputs and starts/stops them on the pipeline thread.
        // While the pipeline is down the flags just persist; the next
        // startServers() honors them.
        serviceScope.launch {
            appSettings.settingsFlow.collect { applyServiceToggles(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val deviceId = intent.getIntExtra(EXTRA_DEVICE_ID, -1)
                startAsForeground()
                // USB attach + permission grant can both fire START for
                // the same device; a second openPipeline would race the
                // HTTP/RTSP binds and tear the first one down. A pipeline
                // sitting on the no-device screen accepts START as a
                // resume (the device came back) instead.
                val resumable = pipelineUp.get() &&
                    StreamState.stats.value.placeholder == PlaceholderKind.DEVICE_LOST
                if (deviceId != -1 && (!pipelineUp.get() || resumable) &&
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
            val resume = pipelineUp.get() &&
                StreamState.stats.value.placeholder == PlaceholderKind.DEVICE_LOST
            try {
                if (resume) openUvc(deviceId) else openPipeline(deviceId)
            } catch (t: Throwable) {
                Log.e(TAG, if (resume) "Resume failed" else "Pipeline start failed", t)
                if (resume && pipelineUp.get() && !tornDown.get()) {
                    // Cable flapped again mid-resume: stay on the
                    // no-device screen instead of killing the stream.
                    StreamState.update {
                        it.copy(
                            lastError = t.message ?: "resume failed",
                            previewing = false,
                            deviceConnected = false,
                            placeholder = PlaceholderKind.DEVICE_LOST,
                        )
                    }
                    startPlaceholderFeeder()
                    updateNotification()
                } else {
                    StreamState.update { it.copy(lastError = t.message ?: "start failed") }
                    stopPipelineAndSelf()
                }
            } finally {
                opening.set(false)
            }
        }
    }

    private fun openPipeline(deviceId: Int) {
        tornDown.set(false)
        if (httpServer == null) {
            startServers()
        }
        openUvc(deviceId)
    }

    /**
     * Watcher + dashboard + RTSP + recorder: brought up once per service
     * life. On the no-device screen these all stay bound — that is the
     * whole point of keep-alive.
     */
    private fun startServers() {
        val watcher = UsbDeviceWatcher(this).also { it.register() }
        // The service owns detach handling now: unplugging must land on
        // the customizable no-device screen, not tear the stream down.
        watcher.onDeviceDetached = { id -> onDeviceLost(id) }
        // Card plugged back in (fresh deviceId after re-enumeration):
        // resume straight into live video — no End-and-reconnect needed.
        watcher.onDeviceAttached = { id -> onDeviceReattached(id) }
        usbWatcher = watcher

        val settings = runBlockingSettings()

        // HTTP dashboard first: its control surface should exist before
        // anything can go wrong with the camera — unless the user turned
        // it off in Settings.
        if (settings.dashboardEnabled) {
            startDashboard(settings)
        } else {
            Log.i(TAG, "Web dashboard disabled in Settings — skipping :${AppSettings.DEFAULT_HTTP_PORT}")
        }
        if (settings.rtspEnabled) {
            startRtspServer(settings)
        } else {
            Log.i(TAG, "RTSP disabled in Settings — skipping port ${settings.rtspPort}")
        }

        recorder = Mp4Recorder(this)

        StreamState.update {
            it.copy(
                httpPort = AppSettings.DEFAULT_HTTP_PORT,
                httpServerUp = httpServer != null,
                rtspPort = settings.rtspPort,
                rtspUp = rtspServer != null,
                phoneIpAddress = localIpAddress(),
                lastError = null
            )
        }

        registerBatteryReceiver()
    }

    /** Brings up the dashboard HTTP server with its MJPEG broadcaster. */
    private fun startDashboard(settings: StreamSettings) {
        if (httpServer != null) return
        val server = HttpServer(settingsHttpPort(), appSettings, this)
        server.start()
        httpServer = server
        mjpeg = MjpegBroadcaster(server).also {
            it.setQuality(settings.mjpegQuality)
            it.setResolution(settings.mjpegResolution.width, settings.mjpegResolution.height)
        }
        Log.i(TAG, "HTTP dashboard listening on :${AppSettings.DEFAULT_HTTP_PORT}")
    }

    private fun stopDashboard() {
        mjpeg?.release()
        mjpeg = null
        val server = httpServer
        httpServer = null
        runCatching { server?.stop() }
            .onFailure { Log.w(TAG, "Dashboard stop failed: ${it.message}") }
        StreamState.update { it.copy(httpServerUp = false) }
        Log.i(TAG, "Web dashboard stopped")
    }

    private fun startRtspServer(settings: StreamSettings) {
        if (rtspServer != null) return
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
    }

    private fun stopRtspServer() {
        val rtsp = rtspServer
        rtspServer = null
        runCatching { rtsp?.stop() }
            .onFailure { Log.w(TAG, "RTSP stop failed: ${it.message}") }
        StreamState.update { it.copy(rtspUp = false, rtspClients = 0) }
        Log.i(TAG, "RTSP server stopped")
    }

    /**
     * Applies the SERVICES switches from Settings immediately: each
     * output starts/stops the moment its toggle flips (mainExecutor
     * serializes this against pipeline work). No-op while the pipeline
     * is down — the next startServers() reads the flags anyway.
     */
    private fun applyServiceToggles(s: StreamSettings) {
        if (!pipelineUp.get() || tornDown.get()) return
        mainExecutor.execute {
            if (tornDown.get() || !pipelineUp.get()) return@execute

            if (s.dashboardEnabled && httpServer == null) {
                startDashboard(s)
                StreamState.update { it.copy(httpServerUp = true) }
            } else if (!s.dashboardEnabled && httpServer != null) {
                stopDashboard()
            }

            if (s.rtspEnabled && rtspServer == null) {
                startRtspServer(s)
                StreamState.update { it.copy(rtspUp = true) }
            } else if (!s.rtspEnabled && rtspServer != null) {
                stopRtspServer()
            }

            applyUdpToggle(s)
        }
    }

    /**
     * The UDP toggle is the only one that touches a running stream: off
     * drops the TS muxer + sender while the encoder keeps feeding
     * RTSP/recording; on rebuilds both and re-seeds the muxer with the
     * parameter sets the encoder already handed out.
     */
    private fun applyUdpToggle(s: StreamSettings) {
        if (!streamUp.get()) return
        if (!s.udpEnabled) {
            if (muxer == null && udpStreamer == null) return
            muxer?.reset()
            muxer = null
            udpStreamer?.stop()
            udpStreamer = null
            StreamState.update { it.copy(udpPacketsSent = 0, udpSendErrors = 0) }
            Log.i(TAG, "UDP output off — encoder keeps feeding RTSP/recording")
        } else if (udpStreamer == null) {
            val mux = MpegTsMuxer { packet -> udpStreamer?.offer(packet) }
            val sps = lastSps
            val pps = lastPps
            if (sps != null && pps != null) mux.setParameterSets(sps, pps)
            muxer = mux
            udpStreamer = UdpStreamer().also {
                it.start(s.destinationIp, s.destinationPort)
            }
            Log.i(TAG, "UDP output on → udp://${s.destinationIp}:${s.destinationPort}")
        } else {
            // Already running: keep the sender pointed at the settings.
            udpStreamer?.updateDestination(s.destinationIp, s.destinationPort)
        }
    }

    /**
     * Opens the UVC session and attaches it to the pipeline. Used both
     * for the initial start and to resume from the no-device screen when
     * the card comes back (possibly under a new deviceId — re-enumeration
     * hands out fresh ids).
     */
    private fun openUvc(deviceId: Int) {
        val watcher = usbWatcher
            ?: throw IllegalStateException("USB watcher not registered")
        Log.i(TAG, "openUvc: resolving device id=$deviceId")
        val device: UsbDevice = watcher.findDevice(deviceId)
            ?: throw IllegalStateException(
                "USB device disappeared (attached=${watcher.devices.value.map { it.deviceId }})"
            )
        if (!watcher.hasPermission(device)) {
            throw IllegalStateException("USB permission not granted")
        }

        // Defensive: a previous session must be gone before a new one.
        backend?.let {
            Log.w(TAG, "openUvc: previous backend still attached — stopping it")
            it.stop()
        }
        backend = null

        activeDeviceId = deviceId
        activeDeviceName = device.productName?.takeIf { it.isNotBlank() }
            ?: String.format("VID_%04X&PID_%04X", device.vendorId, device.productId)

        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val newBackend = KotlinUvcBackend(usbManager, device)

        val settings = runBlockingSettings()

        Log.i(TAG, "Starting UVC session (preferred ${settings.resolution.width}x" +
            "${settings.resolution.height})…")
        val negotiatedResult = newBackend.start(
            preferredSize = settings.resolution.width to settings.resolution.height,
            onFrame = ::onCameraFrame,
            onStats = ::onUvcStats,
            onError = { t ->
                Log.e(TAG, "UVC error", t)
                // After a detach the read error is expected — the
                // no-device screen owns the state, not a red strip.
                if (backend != null && StreamState.stats.value.placeholder == null) {
                    StreamState.update { s -> s.copy(lastError = t.message ?: "UVC error") }
                }
            }
        )
        backend = newBackend
        negotiated = negotiatedResult

        // Leaving the no-device screen: the state card yields to live frames.
        placeholderFeeder?.cancel()
        placeholderFeeder = null

        pipelineUp.set(true)
        PreviewBridge.gl.onError = { t ->
            StreamState.update { it.copy(lastError = t.message ?: "GL error") }
        }

        StreamState.update {
            it.copy(
                deviceName = activeDeviceName,
                deviceId = deviceId.toString(),
                previewing = true,
                deviceConnected = true,
                placeholder = null,
                hdmiSignal = null,
                format = negotiatedResult.format,
                transfer = negotiatedResult.transfer,
                resolution = "${negotiatedResult.width}x${negotiatedResult.height}",
                targetFps = negotiatedResult.fps.toInt().coerceIn(1, 120),
                bitrateKbps = settings.bitrateKbps,
                udpDestinationIp = settings.destinationIp,
                udpDestinationPort = settings.destinationPort,
                phoneIpAddress = localIpAddress(),
                lastError = null,
            )
        }
        startSignalReaderLater(device, deviceId)
        updateNotification()
        Log.i(
            TAG,
            "Preview up: $activeDeviceName ${negotiatedResult.width}x${negotiatedResult.height}" +
                " ${negotiatedResult.format}/${negotiatedResult.transfer}"
        )
    }

    // ------------------------------------------------------------------
    // Device loss / HDMI signal / state cards
    // ------------------------------------------------------------------

    /** Detach broadcast for the device this pipeline owns. */
    private fun onDeviceLost(deviceId: Int) {
        if (deviceId != activeDeviceId) return
        mainExecutor.execute { deviceLostInternal() }
    }

    /**
     * The card came back while the no-device screen is up — possibly
     * under a fresh deviceId, because re-enumeration hands out new ids.
     * With surviving permission this resumes straight into live video;
     * without it the RECONNECT button on the no-device screen prompts
     * for the grant (permission dialog works from any screen).
     */
    private fun onDeviceReattached(deviceId: Int) {
        if (!pipelineUp.get() || tornDown.get()) return
        if (StreamState.stats.value.placeholder != PlaceholderKind.DEVICE_LOST) return
        val watcher = usbWatcher ?: return
        val device = watcher.findDevice(deviceId) ?: return
        if (!watcher.hasPermission(device)) {
            Log.i(TAG, "device re-attached without permission — waiting for RECONNECT")
            return
        }
        if (!opening.compareAndSet(false, true)) return
        Log.i(TAG, "device re-attached with permission — auto-resuming (id=$deviceId)")
        startPipeline(deviceId)
    }

    /**
     * The unplugged path: keep every server and (if running) the encoder
     * alive and put the customizable no-device card on the picture instead
     * of exiting — unless the user turned keep-alive off in Settings.
     */
    private fun deviceLostInternal() {
        if (!pipelineUp.get() || tornDown.get()) return
        if (StreamState.stats.value.placeholder == PlaceholderKind.DEVICE_LOST) return

        if (!runBlockingSettings().keepAliveOnDisconnect) {
            Log.i(TAG, "Device detached — keep-alive off, tearing down")
            stopPipelineAndSelf()
            return
        }
        Log.i(TAG, "Device detached — no-device screen up, stream stays alive")

        signalJob?.cancel()
        signalJob = null
        signalReader?.stop()
        signalReader = null
        backend?.stop()
        backend = null

        StreamState.update {
            it.copy(
                previewing = false,
                deviceConnected = false,
                placeholder = PlaceholderKind.DEVICE_LOST,
                hdmiSignal = null,
                measuredFps = 0.0,
                lastError = null, // the missing cable IS the state now
            )
        }
        startPlaceholderFeeder()
        updateNotification()
    }

    private fun startSignalReaderLater(device: UsbDevice, deviceId: Int) {
        signalJob?.cancel()
        // Give UVC time to negotiate and deliver its first frames: on a
        // freshly powered card the vendor-command probe used to collide
        // with session setup and the first connect came up black.
        signalJob = serviceScope.launch {
            delay(SIGNAL_READER_DELAY_MS)
            if (!pipelineUp.get() || tornDown.get()) return@launch
            if (StreamState.stats.value.placeholder != null) return@launch
            if (StreamState.stats.value.deviceId != deviceId.toString()) return@launch
            startSignalReader(device)
        }
    }

    private fun startSignalReader(device: UsbDevice) {
        signalReader?.stop()
        val reader = HdmiSignalReader(this)
        reader.onSignal = { present, baseline -> onHdmiSignal(present, baseline) }
        reader.onUnavailable = { reason ->
            Log.i(TAG, "HDMI signal unavailable: $reason")
            StreamState.update { it.copy(hdmiSignal = null) }
        }
        reader.start(device)
        signalReader = reader
    }

    /**
     * Debounced flag transition (or baseline): record the signal state
     * always — the HUD/dashboard badge is informational — and swap the
     * picture for the customizable no-signal card when it drops, if the
     * user enabled that in Settings.
     */
    private fun onHdmiSignal(present: Boolean, baseline: Boolean) {
        mainExecutor.execute {
            if (!pipelineUp.get() || tornDown.get()) return@execute
            if (StreamState.stats.value.placeholder == PlaceholderKind.DEVICE_LOST) return@execute
            Log.i(TAG, "HDMI signal=$present baseline=$baseline")
            StreamState.update { it.copy(hdmiSignal = present) }
            val want = if (present) null else PlaceholderKind.NO_SIGNAL
            if (StreamState.stats.value.placeholder == want) return@execute
            if (present) {
                StreamState.update { it.copy(placeholder = null) }
                Log.i(TAG, "HDMI signal present — live picture resumes")
            } else if (runBlockingSettings().noSignalPlaceholder) {
                StreamState.update { it.copy(placeholder = PlaceholderKind.NO_SIGNAL) }
                startPlaceholderFeeder()
                Log.i(TAG, "HDMI signal absent — no-signal card up")
            }
        }
    }

    /**
     * Keeps the state card on every surface: re-renders the slate when
     * its message/color/size changes and pushes it at 10 fps through the
     * normal frame path, so preview, MJPEG and the encoder (OBS) all show
     * the same card and the transport never starves.
     */
    private fun startPlaceholderFeeder() {
        if (placeholderFeeder?.isActive == true) return
        placeholderFeeder = serviceScope.launch {
            var cached: Bitmap? = null
            var cacheKey: String? = null
            var banner: Bitmap? = null
            var bannerKey: String? = null
            while (isActive) {
                val kind = StreamState.stats.value.placeholder ?: break
                val s = runCatching { appSettings.current() }.getOrNull() ?: break
                // Settings flipped off while the card was up: yield now.
                if (kind == PlaceholderKind.NO_SIGNAL && !s.noSignalPlaceholder) {
                    StreamState.update { it.copy(placeholder = null) }
                    break
                }
                if (kind == PlaceholderKind.DEVICE_LOST && !s.keepAliveOnDisconnect) {
                    stopPipelineAndSelf()
                    break
                }
                val message = when (kind) {
                    PlaceholderKind.DEVICE_LOST -> s.noDeviceMessage
                    PlaceholderKind.NO_SIGNAL -> s.noSignalMessage
                }
                val color = when (kind) {
                    PlaceholderKind.DEVICE_LOST -> s.noDeviceColor
                    PlaceholderKind.NO_SIGNAL -> s.noSignalColor
                }
                // Banner image (if any) is keyed on its file timestamp:
                // a re-picked image invalidates the cached decode.
                val bannerFile = StateCardImages.fileFor(this@StreamService, kind)
                val bKey = "${kind}|${bannerFile.lastModified()}"
                if (bKey != bannerKey) {
                    banner = if (bannerFile.exists()) {
                        StateCardImages.load(this@StreamService, kind, s.resolution.width)
                    } else {
                        null
                    }
                    bannerKey = bKey
                }
                val key = "$kind|$message|$color|${s.resolution.width}x${s.resolution.height}|$bKey"
                val bitmap = if (key == cacheKey && cached?.isRecycled == false) {
                    cached!!
                } else {
                    PlaceholderCard.render(
                        message, color, s.resolution.width, s.resolution.height, banner,
                    ).also { cached = it; cacheKey = key }
                }
                submitFrame(bitmap)
                delay(FEED_INTERVAL_MS)
            }
        }
    }

    private fun onCameraFrame(frame: Bitmap) {
        // While a state card owns the picture, live frames are dropped:
        // the feeder renders the card through submitFrame instead, so the
        // slate never flickers against video.
        if (StreamState.stats.value.placeholder != null) return
        submitFrame(frame)
    }

    /** One frame onto every surface: preview, encoder input and MJPEG. */
    private fun submitFrame(frame: Bitmap) {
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

        signalJob?.cancel()
        signalJob = null
        signalReader?.stop()
        signalReader = null
        placeholderFeeder?.cancel()
        placeholderFeeder = null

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
                measuredFps = 0.0,
                placeholder = null,
                hdmiSignal = null,
                deviceConnected = false,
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
            // UDP output is optional: with it off the encoder still
            // feeds RTSP and MP4 recording — only the TS muxer and
            // sender are skipped (applyUdpToggle can add them live).
            if (settings.udpEnabled) {
                val mux = MpegTsMuxer { packet -> udpStreamer?.offer(packet) }
                muxer = mux

                val udp = UdpStreamer().also {
                    it.start(settings.destinationIp, settings.destinationPort)
                }
                udpStreamer = udp
            } else {
                muxer = null
                udpStreamer = null
                Log.i(TAG, "UDP output disabled in Settings — RTSP/recording only")
            }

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
            Log.i(
                TAG,
                if (settings.udpEnabled) {
                    "Stream started → udp://${settings.destinationIp}:${settings.destinationPort}"
                } else {
                    "Stream started (UDP off — RTSP/recording only)"
                }
            )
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
            when (s.placeholder) {
                PlaceholderKind.DEVICE_LOST -> append("No device · stream up")
                PlaceholderKind.NO_SIGNAL -> append("No HDMI signal")
                null -> {
                    append(s.deviceName.ifEmpty { "USB video" })
                    if (!s.streaming && !s.recording) append(" · preview")
                }
            }
            if (s.streaming) append(" · STREAMING")
            if (s.recording) append(" · REC")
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

        /** Cadence of the state-card feed: keeps preview/encoder/MJPEG alive. */
        private const val FEED_INTERVAL_MS = 100L

        /** Let UVC negotiate its first frames before probing vendor commands. */
        private const val SIGNAL_READER_DELAY_MS = 2_500L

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
