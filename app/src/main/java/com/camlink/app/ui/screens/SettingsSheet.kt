package com.camlink.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camlink.app.model.AppSettings
import com.camlink.app.model.ResolutionPreset
import com.camlink.app.model.StreamSettings
import com.camlink.app.model.isValidIPv4
import com.camlink.app.model.isValidPort
import com.camlink.app.ui.AppViewModel
import com.camlink.app.ui.components.CamButton
import com.camlink.app.ui.components.CamButtonStyle
import com.camlink.app.ui.components.Hairline
import com.camlink.app.ui.components.SectionHeader
import com.camlink.app.ui.components.TooltipIconButton
import com.camlink.app.ui.theme.Accent
import com.camlink.app.ui.theme.Border
import com.camlink.app.ui.theme.Danger
import com.camlink.app.ui.theme.MonoStyle
import com.camlink.app.ui.theme.Surface as SurfaceColor
import com.camlink.app.ui.theme.SurfaceAlt
import com.camlink.app.ui.theme.TextMuted
import com.camlink.app.ui.theme.TextPrimary
import kotlin.math.roundToInt

/**
 * Settings for the running pipeline: encoder canvas, bitrate, UDP
 * destination, dashboard JPEG quality and the RTSP endpoint. Every
 * change is pushed through the pipeline first, then persisted.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(viewModel: AppViewModel, onDismiss: () -> Unit) {
    val settings by viewModel.settings.collectAsState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = SurfaceColor,
        contentColor = TextPrimary,
        scrimColor = Color(0x99000000),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        val current = settings
        if (current == null) {
            SettingsSkeleton()
        } else {
            SettingsContent(viewModel = viewModel, settings = current, onDismiss = onDismiss)
        }
    }
}

/** Flat placeholder rows while DataStore answers — never a spinner. */
@Composable
private fun SettingsSkeleton() {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        Box(Modifier.fillMaxWidth().height(44.dp).background(SurfaceAlt, RoundedCornerShape(6.dp)))
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(44.dp).background(SurfaceAlt, RoundedCornerShape(6.dp)))
    }
}

@Composable
private fun SettingsContent(
    viewModel: AppViewModel,
    settings: StreamSettings,
    onDismiss: () -> Unit,
) {
    val stats by viewModel.stats.collectAsState()
    val clipboard = LocalClipboardManager.current

    var ip by remember(settings.destinationIp) { mutableStateOf(settings.destinationIp) }
    var portText by remember(settings.destinationPort) {
        mutableStateOf(settings.destinationPort.toString())
    }
    var ipError by remember { mutableStateOf(false) }
    var portError by remember { mutableStateOf(false) }
    var bitrate by remember(settings.bitrateKbps) {
        mutableFloatStateOf(settings.bitrateKbps.toFloat())
    }
    var quality by remember(settings.mjpegQuality) {
        mutableFloatStateOf(settings.mjpegQuality.toFloat())
    }

    val host = stats.phoneIpAddress.ifBlank { "\u2026" }
    val rtspUrl = "rtsp://$host:${settings.rtspPort}/live"

    Column(
        Modifier.fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
    ) {
        SectionHeader(
            title = "SETTINGS",
            trailing = {
                TooltipIconButton(label = "Close", icon = Icons.Filled.Close, onClick = onDismiss)
            },
        )
        Spacer(Modifier.height(12.dp))
        Hairline()
        Spacer(Modifier.height(14.dp))

        // ---- encoder canvas ------------------------------------------
        SectionHeader("ENCODER RESOLUTION")
        Spacer(Modifier.height(4.dp))
        ResolutionPreset.entries.forEachIndexed { index, preset ->
            if (index > 0) Hairline()
            ResolutionOption(
                label = preset.label,
                selected = settings.resolution == preset,
                onClick = { viewModel.setResolution(preset) },
            )
        }

        Spacer(Modifier.height(16.dp))
        Hairline()
        Spacer(Modifier.height(14.dp))

        // ---- bitrate --------------------------------------------------
        SectionHeader(
            title = "BITRATE",
            trailing = {
                Text(
                    text = "${bitrate / 1000.0} Mbps",
                    style = MonoStyle.copy(fontSize = 13.sp),
                    color = TextPrimary,
                    maxLines = 1,
                )
            },
        )
        Spacer(Modifier.height(4.dp))
        ValueSlider(
            value = bitrate,
            onValueChange = { bitrate = it },
            onValueChangeFinished = { viewModel.setBitrateKbps(bitrate.roundToInt()) },
            valueRange = AppSettings.MIN_BITRATE_KBPS.toFloat()..AppSettings.MAX_BITRATE_KBPS.toFloat(),
            steps = ((AppSettings.MAX_BITRATE_KBPS - AppSettings.MIN_BITRATE_KBPS) / 500) - 1,
        )

        Spacer(Modifier.height(16.dp))
        Hairline()
        Spacer(Modifier.height(14.dp))

        // ---- udp destination ------------------------------------------
        SectionHeader("UDP DESTINATION")
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.Top) {
            OutlinedTextField(
                value = ip,
                onValueChange = {
                    ip = it
                    ipError = false
                },
                label = { Text("IP") },
                singleLine = true,
                isError = ipError,
                modifier = Modifier.weight(1.7f),
                colors = fieldColors(error = ipError),
            )
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(
                value = portText,
                onValueChange = { value ->
                    portText = value.filter { it.isDigit() }
                    portError = false
                },
                label = { Text("PORT") },
                singleLine = true,
                isError = portError,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
                colors = fieldColors(error = portError),
            )
        }
        if (ipError || portError) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (ipError) "INVALID IPv4 ADDRESS" else "INVALID PORT",
                style = MonoStyle.copy(fontSize = 11.sp),
                color = Danger,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(10.dp))
        CamButton(
            text = "Apply",
            style = CamButtonStyle.Primary,
            onClick = {
                val port = portText.toIntOrNull() ?: -1
                ipError = !isValidIPv4(ip)
                portError = !isValidPort(port)
                if (!ipError && !portError) {
                    viewModel.setUdpDestination(ip.trim(), port)
                }
            },
        )

        Spacer(Modifier.height(16.dp))
        Hairline()
        Spacer(Modifier.height(14.dp))

        // ---- dashboard jpeg -------------------------------------------
        SectionHeader(
            title = "MJPEG QUALITY",
            trailing = {
                Text(
                    text = "${quality.roundToInt()}%",
                    style = MonoStyle.copy(fontSize = 13.sp),
                    color = TextPrimary,
                    maxLines = 1,
                )
            },
        )
        Spacer(Modifier.height(4.dp))
        ValueSlider(
            value = quality,
            onValueChange = { quality = it },
            onValueChangeFinished = { viewModel.setMjpegQuality(quality.roundToInt()) },
            valueRange = AppSettings.MIN_MJPEG_QUALITY.toFloat()..AppSettings.MAX_MJPEG_QUALITY.toFloat(),
            steps = ((AppSettings.MAX_MJPEG_QUALITY - AppSettings.MIN_MJPEG_QUALITY) / 5) - 1,
        )

        Spacer(Modifier.height(16.dp))
        Hairline()
        Spacer(Modifier.height(14.dp))

        // ---- rtsp ------------------------------------------------------
        SectionHeader("RTSP ENDPOINT")
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.weight(1f)
                    .background(SurfaceAlt, RoundedCornerShape(8.dp))
                    .border(1.dp, Border, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 12.dp),
            ) {
                Text(
                    text = rtspUrl,
                    style = MonoStyle.copy(fontSize = 12.sp),
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            CamButton(
                text = "Copy",
                style = CamButtonStyle.Neutral,
                onClick = { clipboard.setText(AnnotatedString(rtspUrl)) },
            )
        }
    }
}

/** Radio row for [ResolutionPreset] — long labels do not fit a segmented row. */
@Composable
private fun ResolutionOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(18.dp).border(1.5.dp, if (selected) Accent else Border, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(Modifier.size(9.dp).background(Accent, CircleShape))
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = label,
            fontSize = 14.sp,
            color = if (selected) TextPrimary else TextMuted,
            modifier = Modifier.weight(1f),
            maxLines = 1,
        )
        if (selected) {
            Text(
                text = "ACTIVE",
                style = MonoStyle.copy(fontSize = 11.sp),
                color = Accent,
                maxLines = 1,
            )
        }
    }
}

/** Flat accent slider; the readout lives in the section header. */
@Composable
private fun ValueSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        steps = steps,
        modifier = Modifier.fillMaxWidth(),
        colors = SliderDefaults.colors(
            thumbColor = Accent,
            activeTrackColor = Accent,
            inactiveTrackColor = SurfaceAlt,
            activeTickColor = Accent,
            inactiveTickColor = SurfaceAlt,
        ),
    )
}

@Composable
private fun fieldColors(error: Boolean) = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = if (error) Danger else Accent,
    unfocusedBorderColor = if (error) Danger else Border,
    errorBorderColor = Danger,
    cursorColor = Accent,
    errorCursorColor = Danger,
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    errorTextColor = TextPrimary,
    focusedLabelColor = Accent,
    unfocusedLabelColor = TextMuted,
    errorLabelColor = Danger,
)
