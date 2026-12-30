package com.camlink.app.model

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "camlink_settings")

/**
 * Encoder resolution presets. The chosen size is the *encoder canvas*:
 * the UVC source frame is letterboxed into it by the GL pipeline (never
 * distorted), so picking the size that matches the source wastes no bits.
 */
enum class ResolutionPreset(val width: Int, val height: Int, val label: String) {
    R_1920x1080(1920, 1080, "1920x1080 (Full HD)"),
    R_1280x720(1280, 720, "1280x720"),
    R_960x540(960, 540, "960x540"),
    R_640x480(640, 480, "640x480");

    companion object {
        fun fromLabelOrDefault(name: String?): ResolutionPreset =
            entries.firstOrNull { it.name == name } ?: R_1920x1080
    }
}

/** Size target for the MJPEG preview stream served to the web dashboard. */
enum class MjpegResolutionPreset(val width: Int, val height: Int, val label: String) {
    R_320x180(320, 180, "320x180"),
    R_480x270(480, 270, "480x270"),
    R_640x360(640, 360, "640x360"),
    R_960x540(960, 540, "960x540"),
    R_1280x720(1280, 720, "1280x720");

    companion object {
        fun fromNameOrDefault(name: String?): MjpegResolutionPreset =
            entries.firstOrNull { it.name == name } ?: R_640x360
    }
}

data class StreamSettings(
    val destinationIp: String,
    val destinationPort: Int,
    val bitrateKbps: Int,
    val resolution: ResolutionPreset,
    val keyFrameIntervalSeconds: Int,
    val mjpegQuality: Int,
    val mjpegResolution: MjpegResolutionPreset,
    val rtspPort: Int,
    /** Text on the customizable card shown when the USB device unplugs. */
    val noDeviceMessage: String,
    /** ARGB text color of the no-device card. */
    val noDeviceColor: Int,
    /** Text on the customizable card shown when HDMI signal is absent. */
    val noSignalMessage: String,
    /** ARGB text color of the no-signal card. */
    val noSignalColor: Int,
    /** Unplug → show the no-device card and keep the stream alive. */
    val keepAliveOnDisconnect: Boolean,
    /** HDMI signal lost → show the no-signal card over the picture. */
    val noSignalPlaceholder: Boolean,
    /** Web dashboard (MJPEG + JSON API) on :8080. */
    val dashboardEnabled: Boolean,
    /** RTSP server on [rtspPort]. */
    val rtspEnabled: Boolean,
    /** UDP/MPEG-TS output to [destinationIp]:[destinationPort] while streaming. */
    val udpEnabled: Boolean,
)

/**
 * Jetpack DataStore persistence for the user-configurable settings:
 * UDP destination, bitrate, encoder resolution, keyframe interval,
 * MJPEG preview quality/size and the RTSP server port.
 */
class AppSettings(private val context: Context) {

    private object Keys {
        val DEST_IP = stringPreferencesKey("dest_ip")
        val DEST_PORT = intPreferencesKey("dest_port")
        val BITRATE_KBPS = intPreferencesKey("bitrate_kbps")
        val RESOLUTION = stringPreferencesKey("resolution")
        val KEYFRAME_INTERVAL = intPreferencesKey("keyframe_interval")
        val MJPEG_QUALITY = intPreferencesKey("mjpeg_quality")
        val MJPEG_RESOLUTION = stringPreferencesKey("mjpeg_resolution")
        val RTSP_PORT = intPreferencesKey("rtsp_port")
        val NO_DEVICE_MESSAGE = stringPreferencesKey("no_device_message")
        val NO_DEVICE_COLOR = intPreferencesKey("no_device_color")
        val NO_SIGNAL_MESSAGE = stringPreferencesKey("no_signal_message")
        val NO_SIGNAL_COLOR = intPreferencesKey("no_signal_color")
        val KEEP_ALIVE = booleanPreferencesKey("keep_alive_on_disconnect")
        val NO_SIGNAL_PLACEHOLDER = booleanPreferencesKey("no_signal_placeholder")
        val DASHBOARD_ENABLED = booleanPreferencesKey("dashboard_enabled")
        val RTSP_ENABLED = booleanPreferencesKey("rtsp_enabled")
        val UDP_ENABLED = booleanPreferencesKey("udp_enabled")
    }

    companion object {
        // 5001 by default: 5000 is a magnet for conflicts (OBS sources,
        // stale sockets, other receivers) — and CamIP-style receivers
        // take the port as a parameter anyway.
        const val DEFAULT_UDP_PORT = 5001
        const val DEFAULT_HTTP_PORT = 8080
        const val DEFAULT_RTSP_PORT = 8554
        const val DEFAULT_BITRATE_KBPS = 5000
        const val MIN_BITRATE_KBPS = 1500
        // 1080p needs the headroom; 8 Mbps is a bit tight for Full HD @30.
        const val MAX_BITRATE_KBPS = 12000
        const val DEFAULT_KEYFRAME_INTERVAL_SECONDS = 1
        const val DEFAULT_MJPEG_QUALITY = 80
        const val MIN_MJPEG_QUALITY = 30
        const val MAX_MJPEG_QUALITY = 100
        const val MIN_RTSP_PORT = 1024
        const val MAX_RTSP_PORT = 65535

        // State-card defaults. Colors are ARGB ints; red for no-signal
        // matches the dashboard's error/REC language, neutral white for
        // the no-device slate.
        const val DEFAULT_NO_DEVICE_MESSAGE = "No capture device connected"
        const val DEFAULT_NO_DEVICE_COLOR = 0xFFE6EDF3.toInt()
        const val DEFAULT_NO_SIGNAL_MESSAGE = "No HDMI signal"
        const val DEFAULT_NO_SIGNAL_COLOR = 0xFFFF3B30.toInt()
        const val DEFAULT_KEEP_ALIVE = true
        const val DEFAULT_NO_SIGNAL_PLACEHOLDER = true

        /** Text-color presets offered in Settings; identity palette only. */
        val PLACEHOLDER_COLOR_PRESETS = linkedMapOf(
            "White" to 0xFFE6EDF3.toInt(),
            "Signal green" to 0xFF00E5A0.toInt(),
            "REC red" to 0xFFFF3B30.toInt(),
            "Muted" to 0xFF8B949E.toInt(),
        )
    }

    val settingsFlow: Flow<StreamSettings> = context.dataStore.data.map { prefs ->
        StreamSettings(
            destinationIp = prefs[Keys.DEST_IP] ?: "192.168.1.50",
            destinationPort = prefs[Keys.DEST_PORT] ?: DEFAULT_UDP_PORT,
            bitrateKbps = prefs[Keys.BITRATE_KBPS] ?: DEFAULT_BITRATE_KBPS,
            resolution = ResolutionPreset.fromLabelOrDefault(prefs[Keys.RESOLUTION]),
            keyFrameIntervalSeconds = prefs[Keys.KEYFRAME_INTERVAL] ?: DEFAULT_KEYFRAME_INTERVAL_SECONDS,
            mjpegQuality = prefs[Keys.MJPEG_QUALITY] ?: DEFAULT_MJPEG_QUALITY,
            mjpegResolution = MjpegResolutionPreset.fromNameOrDefault(prefs[Keys.MJPEG_RESOLUTION]),
            rtspPort = prefs[Keys.RTSP_PORT] ?: DEFAULT_RTSP_PORT,
            noDeviceMessage = prefs[Keys.NO_DEVICE_MESSAGE] ?: DEFAULT_NO_DEVICE_MESSAGE,
            noDeviceColor = prefs[Keys.NO_DEVICE_COLOR] ?: DEFAULT_NO_DEVICE_COLOR,
            noSignalMessage = prefs[Keys.NO_SIGNAL_MESSAGE] ?: DEFAULT_NO_SIGNAL_MESSAGE,
            noSignalColor = prefs[Keys.NO_SIGNAL_COLOR] ?: DEFAULT_NO_SIGNAL_COLOR,
            keepAliveOnDisconnect = prefs[Keys.KEEP_ALIVE] ?: DEFAULT_KEEP_ALIVE,
            noSignalPlaceholder = prefs[Keys.NO_SIGNAL_PLACEHOLDER] ?: DEFAULT_NO_SIGNAL_PLACEHOLDER,
            // Every output ships enabled — the toggles are opt-out.
            dashboardEnabled = prefs[Keys.DASHBOARD_ENABLED] ?: true,
            rtspEnabled = prefs[Keys.RTSP_ENABLED] ?: true,
            udpEnabled = prefs[Keys.UDP_ENABLED] ?: true,
        )
    }

    suspend fun current(): StreamSettings = settingsFlow.first()

    suspend fun update(
        destinationIp: String? = null,
        destinationPort: Int? = null,
        bitrateKbps: Int? = null,
        resolution: ResolutionPreset? = null,
        keyFrameIntervalSeconds: Int? = null,
        mjpegQuality: Int? = null,
        mjpegResolution: MjpegResolutionPreset? = null,
        rtspPort: Int? = null,
        noDeviceMessage: String? = null,
        noDeviceColor: Int? = null,
        noSignalMessage: String? = null,
        noSignalColor: Int? = null,
        keepAliveOnDisconnect: Boolean? = null,
        noSignalPlaceholder: Boolean? = null,
        dashboardEnabled: Boolean? = null,
        rtspEnabled: Boolean? = null,
        udpEnabled: Boolean? = null,
    ) {
        context.dataStore.edit { prefs ->
            destinationIp?.let { prefs[Keys.DEST_IP] = it }
            destinationPort?.let { prefs[Keys.DEST_PORT] = it }
            bitrateKbps?.let { prefs[Keys.BITRATE_KBPS] = it.coerceIn(MIN_BITRATE_KBPS, MAX_BITRATE_KBPS) }
            resolution?.let { prefs[Keys.RESOLUTION] = it.name }
            keyFrameIntervalSeconds?.let { prefs[Keys.KEYFRAME_INTERVAL] = it.coerceIn(1, 5) }
            mjpegQuality?.let { prefs[Keys.MJPEG_QUALITY] = it.coerceIn(MIN_MJPEG_QUALITY, MAX_MJPEG_QUALITY) }
            mjpegResolution?.let { prefs[Keys.MJPEG_RESOLUTION] = it.name }
            rtspPort?.let { prefs[Keys.RTSP_PORT] = it.coerceIn(MIN_RTSP_PORT, MAX_RTSP_PORT) }
            noDeviceMessage?.let { prefs[Keys.NO_DEVICE_MESSAGE] = it.take(120) }
            noDeviceColor?.let { prefs[Keys.NO_DEVICE_COLOR] = it }
            noSignalMessage?.let { prefs[Keys.NO_SIGNAL_MESSAGE] = it.take(120) }
            noSignalColor?.let { prefs[Keys.NO_SIGNAL_COLOR] = it }
            keepAliveOnDisconnect?.let { prefs[Keys.KEEP_ALIVE] = it }
            noSignalPlaceholder?.let { prefs[Keys.NO_SIGNAL_PLACEHOLDER] = it }
            dashboardEnabled?.let { prefs[Keys.DASHBOARD_ENABLED] = it }
            rtspEnabled?.let { prefs[Keys.RTSP_ENABLED] = it }
            udpEnabled?.let { prefs[Keys.UDP_ENABLED] = it }
        }
    }
}

/** Simple IPv4 dotted-quad validator used by both the UI and the HTTP API. */
fun isValidIPv4(candidate: String): Boolean {
    val parts = candidate.trim().split(".")
    if (parts.size != 4) return false
    return parts.all { part ->
        val n = part.toIntOrNull()
        n != null && n in 0..255 && part == n.toString()
    }
}

fun isValidPort(candidate: Int): Boolean = candidate in 1..65535
