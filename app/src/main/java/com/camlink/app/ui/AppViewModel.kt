package com.camlink.app.ui

import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camlink.app.model.AppSettings
import com.camlink.app.model.LiveStats
import com.camlink.app.model.PlaceholderKind
import com.camlink.app.model.ResolutionPreset
import com.camlink.app.model.StreamSettings
import com.camlink.app.model.StreamState
import com.camlink.app.preview.StateCardImages
import com.camlink.app.server.PipelineControl
import com.camlink.app.service.StreamService
import com.camlink.app.uvc.UvcDeviceInfo
import com.camlink.app.uvc.UsbDeviceWatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Single owner of everything both screens talk to: USB discovery, the
 * persisted [StreamSettings] and the pipeline commands.
 *
 * The pipeline itself lives in [StreamService]; this class only forwards
 * [PipelineControl] commands (which never block) and persists the
 * matching setting in DataStore on [viewModelScope].
 */
class AppViewModel(private val app: Application) : ViewModel() {

    /** Discovers attached UVC devices and runs the USB permission dance. */
    val watcher: UsbDeviceWatcher = UsbDeviceWatcher(app)

    /** DataStore-backed user settings. */
    val appSettings: AppSettings = AppSettings(app)

    /** Live pipeline telemetry written by [StreamService]. */
    val stats: StateFlow<LiveStats> = StreamState.stats

    /** Attached UVC devices, kept current by [watcher]. */
    val devices: StateFlow<List<UvcDeviceInfo>> = watcher.devices

    private val _settings = MutableStateFlow<StreamSettings?>(null)

    /** Persisted settings; `null` until DataStore answers the first read. */
    val settings: StateFlow<StreamSettings?> = _settings

    init {
        watcher.register()

        // A granted permission dialog is the trigger to open the device:
        // the device only appears in [devices] once it is usable. Every
        // other outcome becomes a visible error instead of silence.
        watcher.onPermissionResult = { deviceId, granted ->
            val stillAttached = watcher.devices.value.any { it.deviceId == deviceId }
            when {
                granted && stillAttached -> StreamService.start(app, deviceId)
                !granted -> StreamState.update {
                    it.copy(
                        lastError = "USB permission not granted — keep the cable still " +
                            "and tap Grant access to retry"
                    )
                }
                else -> StreamState.update {
                    it.copy(lastError = "USB device disconnected before permission was granted")
                }
            }
        }

        // Device detach is handled inside StreamService: the pipeline
        // swaps to the customizable no-device screen (keep-alive) or
        // tears down per Settings. This watcher only refreshes the list.

        viewModelScope.launch {
            appSettings.settingsFlow.collect { _settings.value = it }
        }

        // Recovery path: a grant that completes AFTER a mid-dialog cable
        // drop (or whose callback is otherwise missed) shows up here as a
        // device flipping to hasPermission. Only false→true transitions
        // start the pipeline, so an explicit "End" is never overridden;
        // double starts are ignored by StreamService's opening/up guards.
        viewModelScope.launch {
            var knownPermits: Map<Int, Boolean>? = null
            watcher.devices.collect { list ->
                val current = list.associate { it.deviceId to it.hasPermission }
                val previous = knownPermits
                knownPermits = current
                if (previous == null) return@collect // first snapshot: record only
                val newlyGranted = current.filter { it.value && previous[it.key] != true }
                if (newlyGranted.isNotEmpty() && !StreamState.stats.value.previewing) {
                    // Android 13+ refuses to open a UVC device without
                    // CAMERA — don't start into a guaranteed failure.
                    if (android.os.Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(
                            app, android.Manifest.permission.CAMERA
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        reportCameraPermissionNeeded()
                        return@collect
                    }
                    val deviceId = newlyGranted.keys.first()
                    android.util.Log.i(
                        "AppViewModel",
                        "permission appeared for device=$deviceId with no preview — auto-starting"
                    )
                    StreamService.start(app, deviceId)
                }
            }
        }
    }

    override fun onCleared() {
        watcher.onPermissionResult = null
        watcher.onDeviceDetached = null
        watcher.unregister()
        super.onCleared()
    }

    // ------------------------------------------------------------------
    // Device list actions
    // ------------------------------------------------------------------

    /** Opens [deviceId] and starts the preview pipeline. */
    fun connect(deviceId: Int) {
        clearError()
        StreamService.start(app, deviceId)
    }

    /**
     * RECONNECT on the no-device screen: resumes into live video when
     * permission survived the replug, otherwise opens the USB grant
     * dialog (its result callback starts the pipeline).
     */
    fun reconnect() {
        clearError()
        watcher.refresh()
        val info = watcher.devices.value.firstOrNull()
        val device = info?.let { watcher.findDevice(it.deviceId) }
        if (info == null || device == null) {
            StreamState.update {
                it.copy(lastError = "No capture device attached — check the cable")
            }
            return
        }
        if (info.hasPermission) {
            StreamService.start(app, info.deviceId)
        } else {
            watcher.requestPermission(device)
        }
    }

    /** Shows the system USB permission dialog for [deviceId]. */
    fun grantAccess(deviceId: Int) {
        clearError()
        val device = watcher.findDevice(deviceId)
        if (device != null) {
            watcher.requestPermission(device)
            return
        }
        // The row may reference a stale id after a replug: rescan once
        // and retry rather than silently doing nothing.
        watcher.refresh()
        val retry = watcher.findDevice(deviceId)
        if (retry != null) {
            watcher.requestPermission(retry)
        } else {
            StreamState.update {
                it.copy(lastError = "Device not found — unplug and replug it, then Rescan")
            }
        }
    }

    /** Rescans `UsbManager.deviceList` immediately. */
    fun refreshDevices() {
        clearError()
        watcher.refresh()
    }

    /** Drops a stale pipeline error the user has seen or acted on. */
    private fun clearError() {
        StreamState.update { it.copy(lastError = null) }
    }

    /**
     * Shown when the USB flow is blocked because CAMERA (required for
     * USB video devices on Android 13+) has not been granted.
     */
    fun reportCameraPermissionNeeded() {
        StreamState.update {
            it.copy(
                lastError = "Camera permission is required for USB video — " +
                    "allow it in Settings → Apps → CamLink → Permissions"
            )
        }
    }

    // ------------------------------------------------------------------
    // Preview / monitor actions
    // ------------------------------------------------------------------

    /** Tears the pipeline down and returns to the device list. */
    fun endPreview() {
        StreamService.stop(app)
    }

    /** Starts the H.264 encoder (async; the result arrives in [stats]). */
    fun startStream() {
        PipelineControl.startStream()
    }

    /** Stops the H.264 encoder, leaving the preview running. */
    fun stopStream() {
        PipelineControl.stopStream()
    }

    /** Starts MP4 recording; only valid while streaming. */
    fun startRecording() {
        PipelineControl.startRecording()
    }

    /** Stops MP4 recording and flushes the file. */
    fun stopRecording() {
        PipelineControl.stopRecording()
    }

    /** Asks the encoder for an immediate IDR frame. */
    fun requestKeyFrame() {
        PipelineControl.requestKeyFrame()
    }

    /** Saves the current preview frame; false when no frame is available. */
    fun takeSnapshot(): Boolean = PipelineControl.takeSnapshot()

    // ------------------------------------------------------------------
    // Settings actions — applied to the live pipeline, then persisted
    // ------------------------------------------------------------------

    /** Re-canvas the encoder and remember the choice. */
    fun setResolution(preset: ResolutionPreset) {
        PipelineControl.setResolution(preset.width, preset.height)
        viewModelScope.launch { appSettings.update(resolution = preset) }
    }

    /** Re-encode at [kbps] and remember the choice. */
    fun setBitrateKbps(kbps: Int) {
        PipelineControl.setBitrateKbps(kbps)
        viewModelScope.launch { appSettings.update(bitrateKbps = kbps) }
    }

    /** Re-point the UDP output and remember the destination. */
    fun setUdpDestination(ip: String, port: Int) {
        PipelineControl.setUdpDestination(ip, port)
        viewModelScope.launch {
            appSettings.update(destinationIp = ip, destinationPort = port)
        }
    }

    /** Change the dashboard JPEG quality and remember it. */
    fun setMjpegQuality(quality: Int) {
        PipelineControl.setMjpegQuality(quality)
        viewModelScope.launch { appSettings.update(mjpegQuality = quality) }
    }

    // ------------------------------------------------------------------
    // SERVICE TOGGLES — persisted only; StreamService collects the
    // settings flow and starts/stops each output the moment it flips.
    // ------------------------------------------------------------------

    fun setDashboardEnabled(enabled: Boolean) {
        viewModelScope.launch { appSettings.update(dashboardEnabled = enabled) }
    }

    fun setRtspEnabled(enabled: Boolean) {
        viewModelScope.launch { appSettings.update(rtspEnabled = enabled) }
    }

    fun setUdpEnabled(enabled: Boolean) {
        viewModelScope.launch { appSettings.update(udpEnabled = enabled) }
    }

    // ------------------------------------------------------------------
    // State-card customization — persisted only; the state-card feeder
    // re-reads settings every tick, so changes show up within ~100 ms.
    // ------------------------------------------------------------------

    fun setNoDeviceMessage(message: String) {
        viewModelScope.launch { appSettings.update(noDeviceMessage = message) }
    }

    fun setNoDeviceColor(color: Int) {
        viewModelScope.launch { appSettings.update(noDeviceColor = color) }
    }

    fun setNoSignalMessage(message: String) {
        viewModelScope.launch { appSettings.update(noSignalMessage = message) }
    }

    fun setNoSignalColor(color: Int) {
        viewModelScope.launch { appSettings.update(noSignalColor = color) }
    }

    fun setKeepAliveOnDisconnect(enabled: Boolean) {
        viewModelScope.launch { appSettings.update(keepAliveOnDisconnect = enabled) }
    }

    fun setNoSignalPlaceholder(enabled: Boolean) {
        viewModelScope.launch { appSettings.update(noSignalPlaceholder = enabled) }
    }

    // ------------------------------------------------------------------
    // State-card banner images. The card shows the image when set and
    // falls back to the customizable text when cleared — one slot each.
    // ------------------------------------------------------------------

    /** Bumped after import/clear so open sheets refresh their state. */
    private val _bannerTick = MutableStateFlow(0)
    val bannerTick: StateFlow<Int> = _bannerTick

    /** Last import failure, surfaced once in the sheet. */
    private val _bannerError = MutableStateFlow<String?>(null)
    val bannerError: StateFlow<String?> = _bannerError

    fun hasBanner(kind: PlaceholderKind): Boolean = StateCardImages.exists(app, kind)

    /** Copies the picked image into app storage (IO on a background dispatcher). */
    fun importBanner(kind: PlaceholderKind, uri: Uri, onDone: (String?) -> Unit) {
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                StateCardImages.import(app, kind, uri)
            }
            _bannerError.value = error
            if (error == null) _bannerTick.value++
            onDone(error)
        }
    }

    fun clearBanner(kind: PlaceholderKind) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { StateCardImages.clear(app, kind) }
            _bannerTick.value++
        }
    }
}
