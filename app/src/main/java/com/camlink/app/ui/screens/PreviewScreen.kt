package com.camlink.app.ui.screens

import android.app.Activity
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.camlink.app.model.EncoderStatus
import com.camlink.app.model.LiveStats
import com.camlink.app.model.PlaceholderKind
import com.camlink.app.preview.PreviewBridge
import com.camlink.app.ui.AppViewModel
import com.camlink.app.ui.components.CamButton
import com.camlink.app.ui.components.CamButtonStyle
import com.camlink.app.ui.components.StatusBadge
import com.camlink.app.ui.components.TooltipIconButton
import com.camlink.app.ui.theme.Accent
import com.camlink.app.ui.theme.AccentDim
import com.camlink.app.ui.theme.Background
import com.camlink.app.ui.theme.Border
import com.camlink.app.ui.theme.Danger
import com.camlink.app.ui.theme.MonoStyle
import com.camlink.app.ui.theme.Rec
import com.camlink.app.ui.theme.RecDim
import com.camlink.app.ui.theme.Surface as SurfaceColor
import com.camlink.app.ui.theme.SurfaceAlt
import com.camlink.app.ui.theme.TextMuted
import com.camlink.app.ui.theme.TextPrimary
import kotlinx.coroutines.delay

/**
 * Screen B — full-bleed monitor for the live pipeline: the GL preview
 * plus a solid-scrim HUD (state badges, transport readouts, phone IP)
 * and the transport control bar.
 *
 * The fullscreen toggle hides all chrome and the system bars and leaves
 * one compact readout line + exit control over the picture.
 */
@Composable
fun PreviewScreen(viewModel: AppViewModel, modifier: Modifier = Modifier) {
    val stats by viewModel.stats.collectAsState()

    var dismissedError by remember { mutableStateOf<String?>(null) }
    var settingsOpen by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    var snapshotNotice by remember { mutableStateOf<SnapshotNotice?>(null) }

    // The SAVED chip is transient: 2s, then gone. No system Toast.
    LaunchedEffect(snapshotNotice) {
        if (snapshotNotice != null) {
            delay(2_000)
            snapshotNotice = null
        }
    }

    // Immersive mode while fullscreen: hide the system bars, reveal them
    // again with an edge swipe (transient bars) and on exit.
    val activity = LocalContext.current as? Activity
    DisposableEffect(fullscreen, activity) {
        val controller = activity?.window?.let { window ->
            WindowInsetsControllerCompat(window, window.decorView)
        }
        if (fullscreen) {
            controller?.hide(WindowInsetsCompat.Type.systemBars())
            controller?.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    Box(modifier.fillMaxSize().background(Background)) {
        PreviewSurface(Modifier.fillMaxSize())

        val error = stats.lastError
        if (fullscreen) {
            FullscreenOverlay(
                stats = stats,
                error = if (error != dismissedError) error else null,
                onDismissError = { dismissedError = error },
                onExit = { fullscreen = false },
            )
        } else {
            Column(Modifier.fillMaxSize()) {
                HudHeader(stats, onFullscreen = { fullscreen = true })
                Spacer(Modifier.weight(1f))

                if (error != null && error != dismissedError) {
                    ErrorStrip(error = error, onDismiss = { dismissedError = error })
                }

                snapshotNotice?.let { notice ->
                    Surface(
                        color = SurfaceColor,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, Border),
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                    ) {
                        Text(
                            text = notice.text,
                            style = MonoStyle.copy(fontSize = 12.sp),
                            color = notice.color,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }

                ControlBar(
                    stats = stats,
                    onStreamToggle = {
                        if (stats.streaming) viewModel.stopStream() else viewModel.startStream()
                    },
                    onRecordToggle = {
                        if (stats.recording) viewModel.stopRecording() else viewModel.startRecording()
                    },
                    onSnapshot = {
                        snapshotNotice = if (viewModel.takeSnapshot()) {
                            SnapshotNotice("SAVED", Accent)
                        } else {
                            SnapshotNotice("SNAPSHOT FAILED", Danger)
                        }
                    },
                    onKeyFrame = viewModel::requestKeyFrame,
                    onEnd = viewModel::endPreview,
                    onReconnect = viewModel::reconnect,
                    onSettings = { settingsOpen = true },
                )
            }
        }

        if (settingsOpen && !fullscreen) {
            SettingsSheet(viewModel = viewModel, onDismiss = { settingsOpen = false })
        }
    }
}

/** One transient, mono, non-system message shown above the control bar. */
private data class SnapshotNotice(val text: String, val color: Color)

/**
 * The camera frames are rendered by [PreviewBridge.gl] into whatever
 * surface is attached here — this view draws nothing itself, so it stays
 * transparent where the GL clear colour shows through.
 */
@Composable
private fun PreviewSurface(modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceView(context).apply {
                setZOrderOnTop(false)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        PreviewBridge.gl.attachPreview(holder.surface)
                    }

                    override fun surfaceChanged(
                        holder: SurfaceHolder,
                        format: Int,
                        width: Int,
                        height: Int,
                    ) = Unit

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        PreviewBridge.gl.detachPreview()
                    }
                })
            }
        },
    )
}

/**
 * Badge cluster shared by the HUD and fullscreen chrome: LIVE/REC and
 * the transport state first, then which card owns the picture (NO DEVICE
 * / NO SIGNAL), then the capture card's HDMI flag as a plain green
 * SIGNAL readout — informational only, never configurable.
 */
@Composable
private fun StateBadges(stats: LiveStats) {
    if (stats.streaming) StatusBadge("LIVE", AccentDim, Accent)
    if (stats.recording) StatusBadge("REC", RecDim, Rec)
    when (stats.placeholder) {
        PlaceholderKind.DEVICE_LOST -> StatusBadge(
            text = "NO DEVICE",
            container = SurfaceColor,
            content = TextMuted,
            border = BorderStroke(1.dp, Border),
        )
        PlaceholderKind.NO_SIGNAL -> StatusBadge("NO SIGNAL", RecDim, Rec)
        null -> {
            if (!stats.streaming && !stats.recording) {
                if (stats.encoderStatus == EncoderStatus.STARTING) {
                    StatusBadge(
                        text = "STARTING",
                        container = SurfaceColor,
                        content = TextMuted,
                        border = BorderStroke(1.dp, Border),
                    )
                } else {
                    StatusBadge(
                        text = "PREVIEW",
                        container = SurfaceAlt,
                        content = TextPrimary,
                        border = BorderStroke(1.dp, Border),
                    )
                }
            }
        }
    }
    when (stats.hdmiSignal) {
        true -> if (stats.placeholder == null) {
            StatusBadge("SIGNAL", AccentDim, Accent)
        }
        false -> if (stats.placeholder != PlaceholderKind.NO_SIGNAL) {
            // Toggle off means no card — the badge still tells the truth.
            StatusBadge("NO SIGNAL", RecDim, Rec)
        }
        null -> Unit
    }
}

/** Top HUD: state badges left; format/fps/IP readouts + fullscreen right. */
@Composable
private fun HudHeader(stats: LiveStats, onFullscreen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StateBadges(stats)
            FullscreenButton(onClick = onFullscreen, exit = false)
        }

        Surface(color = Color(0xCC000000), shape = RoundedCornerShape(6.dp)) {
            Column(
                Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.End,
            ) {
                ReadoutLine("${stats.resolution.ifBlank { "0x0" }} \u00B7 ${fps(stats.measuredFps)} fps")
                ReadoutLine(
                    "${stats.format.ifBlank { "\u2014" }} \u00B7 ${stats.transfer.ifBlank { "\u2014" }}" +
                        " \u00B7 ${bitrate(stats.bitrateKbps)}",
                    muted = true,
                )
                ReadoutLine(
                    "IP ${stats.phoneIpAddress.ifBlank { "\u2014" }}" +
                        " \u00B7 udp :${stats.udpDestinationPort}",
                    muted = true,
                )
                val batteryLine = buildString {
                    if (stats.batteryPercent >= 0) {
                        append("${stats.batteryPercent}% \u00B7 ")
                    }
                    append("rtsp :${stats.rtspPort}")
                    if (stats.rtspUp) append(" \u00B7 ${stats.rtspClients} clt")
                }
                ReadoutLine(batteryLine, muted = true)
            }
        }
    }
}

/**
 * Fullscreen chrome: badges + one compact readout line at the top, the
 * exit control at the right, and the error strip (when present) at the
 * bottom — nothing else over the picture.
 */
@Composable
private fun FullscreenOverlay(
    stats: LiveStats,
    error: String?,
    onDismissError: () -> Unit,
    onExit: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.Top,
        ) {
            StateBadges(stats)
            Surface(color = Color(0xCC000000), shape = RoundedCornerShape(6.dp)) {
                Text(
                    text = "${stats.resolution.ifBlank { "0x0" }} \u00B7 " +
                        "${fps(stats.measuredFps)} fps \u00B7 ${bitrate(stats.bitrateKbps)} \u00B7 " +
                        stats.phoneIpAddress.ifBlank { "\u2014" },
                    style = MonoStyle.copy(fontSize = 12.sp),
                    color = TextPrimary,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            FullscreenButton(onClick = onExit, exit = true)
        }

        Spacer(Modifier.weight(1f))

        if (error != null) {
            ErrorStrip(error = error, onDismiss = onDismissError)
        }
    }
}

/** Mono readout row inside the HUD panel. */
@Composable
private fun ReadoutLine(text: String, muted: Boolean = false) {
    Text(
        text = text,
        style = MonoStyle.copy(fontSize = 12.sp),
        color = if (muted) TextMuted else TextPrimary,
        maxLines = 1,
    )
}

/**
 * Icon-only fullscreen toggle drawn as corner brackets (the material
 * core icon set has no fullscreen glyph): outward brackets when entering
 * fullscreen, inward brackets when leaving it. Tooltipped per the
 * icon-button rule.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FullscreenButton(onClick: () -> Unit, exit: Boolean) {
    val label = if (exit) "Exit fullscreen" else "Fullscreen"
    val tooltipState = rememberTooltipState()
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } },
        state = tooltipState,
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xCC000000))
                .clickable(onClick = onClick)
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            BracketIcon(exit = exit, tint = TextPrimary, modifier = Modifier.size(20.dp))
        }
    }
}

/** Locale-independent one-decimal fps: 29.96 -> "29.9". */
private fun fps(measured: Double): String = ((measured * 10).toLong() / 10.0).toString()

/** kbps as an instrument readout: 5000 -> "5.0 Mbps"; 0 -> "\u2014". */
private fun bitrate(kbps: Int): String =
    if (kbps <= 0) "\u2014" else "%.1f Mbps".format(kbps / 1000.0)

/** Dismissible pipeline error: RecDim strip, Danger mono text. */
@Composable
private fun ErrorStrip(error: String, onDismiss: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .background(RecDim)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = error,
            style = MonoStyle.copy(fontSize = 12.sp),
            color = Danger,
            maxLines = 3,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        TooltipIconButton(
            label = "Dismiss error",
            icon = Icons.Filled.Close,
            onClick = onDismiss,
            tint = Danger,
        )
    }
}

/** Solid-scrim transport bar; scrolls horizontally when tight. */
@Composable
private fun ControlBar(
    stats: LiveStats,
    onStreamToggle: () -> Unit,
    onRecordToggle: () -> Unit,
    onSnapshot: () -> Unit,
    onKeyFrame: () -> Unit,
    onEnd: () -> Unit,
    onReconnect: () -> Unit,
    onSettings: () -> Unit,
) {
    val starting = stats.encoderStatus == EncoderStatus.STARTING

    Row(
        Modifier.fillMaxWidth()
            .background(Color(0xCC000000))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // No-device screen: reconnect without ending the view. Resumes
        // when permission survived the replug, else opens the grant
        // dialog — either way the pipeline never left this screen.
        if (stats.placeholder == PlaceholderKind.DEVICE_LOST) {
            CamButton(
                text = "Reconnect",
                onClick = onReconnect,
                style = CamButtonStyle.Primary,
                enabled = !starting,
            )
        }

        if (stats.streaming) {
            CamButton(
                text = "Stop stream",
                onClick = onStreamToggle,
                style = CamButtonStyle.Danger,
                enabled = !starting,
            )
        } else {
            CamButton(
                text = "Start stream",
                onClick = onStreamToggle,
                style = CamButtonStyle.Primary,
                enabled = !starting,
            )
        }

        if (stats.recording) {
            CamButton(
                text = "Stop",
                onClick = onRecordToggle,
                style = CamButtonStyle.Recording,
                leading = { Box(Modifier.size(8.dp).background(Color.White, CircleShape)) },
            )
        } else {
            CamButton(
                text = "Rec",
                onClick = onRecordToggle,
                style = CamButtonStyle.Neutral,
                enabled = stats.streaming,
                leading = { Box(Modifier.size(8.dp).background(Rec, CircleShape)) },
            )
        }

        CamButton("Snap", onClick = onSnapshot, style = CamButtonStyle.Neutral)
        CamButton("Keyframe", onClick = onKeyFrame, style = CamButtonStyle.Neutral)
        CamButton("End", onClick = onEnd, style = CamButtonStyle.Danger)

        TooltipIconButton(
            label = "Settings",
            icon = Icons.Filled.Settings,
            onClick = onSettings,
            tint = TextPrimary,
        )
    }
}

/** Corner-bracket fullscreen glyph; [exit] flips the brackets inward. */
@Composable
private fun BracketIcon(exit: Boolean, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val stroke = 1.5.dp.toPx()
        val len = size.minDimension * 0.34f
        val inset = if (exit) size.minDimension * 0.24f else 0f
        val w = size.width
        val h = size.height

        fun bracket(x: Float, y: Float, dx: Int, dy: Int) {
            // Arm along x.
            drawLine(
                color = tint,
                start = Offset(x, y),
                end = Offset(x + dx * len, y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            // Arm along y.
            drawLine(
                color = tint,
                start = Offset(x, y),
                end = Offset(x, y + dy * len),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }

        // Exit brackets sit inset and open toward the edges.
        if (exit) {
            bracket(inset, inset, +1, +1)
            bracket(w - inset, inset, -1, +1)
            bracket(inset, h - inset, +1, -1)
            bracket(w - inset, h - inset, -1, -1)
        } else {
            bracket(0f, 0f, +1, +1)
            bracket(w, 0f, -1, +1)
            bracket(0f, h, +1, -1)
            bracket(w, h, -1, -1)
        }
    }
}
