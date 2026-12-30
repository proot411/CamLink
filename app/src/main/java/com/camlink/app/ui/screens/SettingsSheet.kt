package com.camlink.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camlink.app.model.AppSettings
import com.camlink.app.model.PlaceholderKind
import com.camlink.app.model.ResolutionPreset
import com.camlink.app.model.StreamSettings
import com.camlink.app.model.isValidIPv4
import com.camlink.app.model.isValidPort
import com.camlink.app.preview.StateCardImages
import com.camlink.app.ui.AppViewModel
import com.camlink.app.ui.components.CamButton
import com.camlink.app.ui.components.CamButtonStyle
import com.camlink.app.ui.components.Hairline
import com.camlink.app.ui.components.SectionHeader
import com.camlink.app.ui.components.TooltipIconButton
import com.camlink.app.ui.theme.Accent
import com.camlink.app.ui.theme.Background
import com.camlink.app.ui.theme.Border
import com.camlink.app.ui.theme.Danger
import com.camlink.app.ui.theme.MonoStyle
import com.camlink.app.ui.theme.Rec
import com.camlink.app.ui.theme.Surface as SurfaceColor
import com.camlink.app.ui.theme.SurfaceAlt
import com.camlink.app.ui.theme.TextMuted
import com.camlink.app.ui.theme.TextPrimary
import kotlin.math.roundToInt

/**
 * Settings for the running pipeline: encoder canvas, bitrate, UDP
 * destination, dashboard JPEG quality, the RTSP endpoint, the
 * customizable state cards (no-device / no-signal) and the capture-card
 * firmware repository link. Every change is pushed through the pipeline
 * first, then persisted.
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

        Spacer(Modifier.height(16.dp))
        Hairline()
        Spacer(Modifier.height(14.dp))

        // ---- network services -----------------------------------------
        SectionHeader("SERVICES")
        Spacer(Modifier.height(4.dp))
        StateToggleRow(
            title = "Web dashboard",
            subtitle = "Live MJPEG view + JSON control API on :${AppSettings.DEFAULT_HTTP_PORT}",
            checked = settings.dashboardEnabled,
            onChecked = viewModel::setDashboardEnabled,
        )
        Hairline()
        StateToggleRow(
            title = "RTSP server",
            subtitle = "rtsp://<phone-ip>:${settings.rtspPort}/live for OBS and ffplay",
            checked = settings.rtspEnabled,
            onChecked = viewModel::setRtspEnabled,
        )
        Hairline()
        StateToggleRow(
            title = "UDP output",
            subtitle = "MPEG-TS to ${settings.destinationIp}:${settings.destinationPort} while streaming",
            checked = settings.udpEnabled,
            onChecked = viewModel::setUdpEnabled,
        )

        Spacer(Modifier.height(16.dp))
        Hairline()
        Spacer(Modifier.height(14.dp))

        // ---- state cards ----------------------------------------------
        SectionHeader("STATE CARDS")
        Spacer(Modifier.height(4.dp))
        StateToggleRow(
            title = "No-device screen on unplug",
            subtitle = "Keep preview, stream & dashboard alive behind a customizable card",
            checked = settings.keepAliveOnDisconnect,
            onChecked = viewModel::setKeepAliveOnDisconnect,
        )
        Hairline()
        StateToggleRow(
            title = "No-signal screen on HDMI loss",
            subtitle = "Swap the picture for a card when the capture card reports no signal",
            checked = settings.noSignalPlaceholder,
            onChecked = viewModel::setNoSignalPlaceholder,
        )
        Spacer(Modifier.height(12.dp))
        StateCardEditor(
            title = "NO-DEVICE CARD",
            kind = PlaceholderKind.DEVICE_LOST,
            viewModel = viewModel,
            message = settings.noDeviceMessage,
            color = settings.noDeviceColor,
            onMessage = viewModel::setNoDeviceMessage,
            onColor = viewModel::setNoDeviceColor,
        )
        Spacer(Modifier.height(14.dp))
        StateCardEditor(
            title = "NO-SIGNAL CARD",
            kind = PlaceholderKind.NO_SIGNAL,
            viewModel = viewModel,
            message = settings.noSignalMessage,
            color = settings.noSignalColor,
            onMessage = viewModel::setNoSignalMessage,
            onColor = viewModel::setNoSignalColor,
        )
        Spacer(Modifier.height(14.dp))
        SignalStatusRow(hdmiSignal = stats.hdmiSignal)

        Spacer(Modifier.height(16.dp))
        Hairline()
        Spacer(Modifier.height(14.dp))

        // ---- firmware repository --------------------------------------
        SectionHeader("CAPTURE CARD FIRMWARE")
        Spacer(Modifier.height(6.dp))
        FirmwareRepoRow()
    }
}

/**
 * Switch row for the two state-card behaviors. The whole row is
 * clickable; the switch itself consumes its own taps, so nothing fires
 * twice.
 */
@Composable
private fun StateToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable { onChecked(!checked) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.sp,
                color = if (checked) TextPrimary else TextMuted,
                maxLines = 1,
            )
            Text(
                text = subtitle,
                style = MonoStyle.copy(fontSize = 11.sp),
                color = TextMuted,
                maxLines = 2,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChecked,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Background,
                checkedTrackColor = Accent,
                checkedBorderColor = Accent,
                uncheckedThumbColor = TextMuted,
                uncheckedTrackColor = SurfaceAlt,
                uncheckedBorderColor = Border,
            ),
        )
    }
}

/**
 * Banner image + message field + palette chips + live sample for one
 * state card. The image is the preferred banner; the text is the
 * fallback shown when no image is set. The sample mirrors exactly what
 * [com.camlink.app.preview.PlaceholderCard] renders onto the picture.
 */
@Composable
private fun StateCardEditor(
    title: String,
    kind: PlaceholderKind,
    viewModel: AppViewModel,
    message: String,
    color: Int,
    onMessage: (String) -> Unit,
    onColor: (Int) -> Unit,
) {
    // Seed once; every keystroke persists immediately so the card on the
    // picture updates while the sheet is open.
    var text by remember { mutableStateOf(message) }

    // Banner presence re-reads after every import/clear (bannerTick).
    val bannerTick by viewModel.bannerTick.collectAsState()
    val bannerError by viewModel.bannerError.collectAsState()
    val hasImage = remember(bannerTick) { viewModel.hasBanner(kind) }
    val context = LocalContext.current
    val bannerBitmap = remember(bannerTick, hasImage) {
        if (hasImage) StateCardImages.load(context, kind, 480) else null
    }
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) viewModel.importBanner(kind, uri) { /* error flows via bannerError */ }
    }

    SectionHeader(title)
    Spacer(Modifier.height(6.dp))

    // ---- banner image (preferred) ------------------------------------
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "BANNER",
            style = MonoStyle.copy(fontSize = 11.sp),
            color = TextMuted,
            maxLines = 1,
        )
        Spacer(Modifier.width(12.dp))
        CamButton(
            text = if (hasImage) "Replace" else "Upload image",
            style = CamButtonStyle.Neutral,
            onClick = { picker.launch("image/*") },
        )
        if (hasImage) {
            Spacer(Modifier.width(8.dp))
            CamButton(
                text = "Remove",
                style = CamButtonStyle.Danger,
                onClick = { viewModel.clearBanner(kind) },
            )
        }
    }
    Spacer(Modifier.height(4.dp))
    Text(
        text = when {
            bannerError != null -> bannerError!!
            hasImage -> "Image set \u00B7 text below is the fallback when no image exists"
            else -> "No image \u00B7 the text below is shown on the card"
        },
        style = MonoStyle.copy(fontSize = 10.sp),
        color = if (bannerError != null) Rec else TextMuted,
        maxLines = 2,
    )
    Spacer(Modifier.height(10.dp))

    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            onMessage(it)
        },
        label = { Text(if (hasImage) "Fallback message" else "Message") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        colors = fieldColors(error = false),
    )
    Spacer(Modifier.height(10.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "COLOR",
            style = MonoStyle.copy(fontSize = 11.sp),
            color = TextMuted,
            maxLines = 1,
        )
        Spacer(Modifier.width(12.dp))
        AppSettings.PLACEHOLDER_COLOR_PRESETS.forEach { (name, argb) ->
            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color(argb))
                    .border(
                        width = if (argb == color) 2.dp else 1.dp,
                        color = if (argb == color) TextPrimary else Border,
                        shape = CircleShape,
                    )
                    .clickable { onColor(argb) }
                    .semantics { contentDescription = "$name state-card color" },
            )
            Spacer(Modifier.width(10.dp))
        }
    }
    Spacer(Modifier.height(10.dp))
    Box(
        Modifier
            .fillMaxWidth()
            .height(96.dp)
            .background(Background, RoundedCornerShape(6.dp))
            .border(1.dp, Border, RoundedCornerShape(6.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (bannerBitmap != null) {
            Image(
                bitmap = bannerBitmap.asImageBitmap(),
                contentDescription = "$title banner preview",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(6.dp),
            )
        } else {
            Text(
                text = text.ifBlank { "\u2014" },
                style = MonoStyle.copy(fontSize = 13.sp),
                color = Color(color),
                maxLines = 2,
                textAlign = TextAlign.Center,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
    }
}

/** Read-only live view of the capture card's HDMI flag — never editable. */
@Composable
private fun SignalStatusRow(hdmiSignal: Boolean?) {
    SectionHeader("HDMI SIGNAL (LIVE)")
    Spacer(Modifier.height(8.dp))
    val dotColor = when (hdmiSignal) {
        true -> Accent
        false -> Rec
        null -> TextMuted
    }
    val label = when (hdmiSignal) {
        true -> "SIGNAL PRESENT"
        false -> "SIGNAL ABSENT"
        null -> "UNKNOWN \u00B7 READER IDLES ON NON-D7 CARDS"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).background(dotColor, CircleShape))
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MonoStyle.copy(fontSize = 12.sp),
            color = dotColor,
            maxLines = 1,
        )
    }
}

/**
 * The firmware repository this app's signal reading is based on: the
 * MS2109 D7 LED/signal EEPROM mod with its flash guide and host tools.
 */
@Composable
private fun FirmwareRepoRow() {
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(FIRMWARE_REPO_URL))
                runCatching { context.startActivity(intent) }
            }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "ms2109-d7-hdmi-led",
                style = MonoStyle.copy(fontSize = 13.sp),
                color = Accent,
                maxLines = 1,
            )
            Text(
                text = "LED & HDMI-signal firmware mod for this capture card family \u2014 " +
                    "EEPROM image, CH341A flashing guide and Linux status tools",
                fontSize = 12.sp,
                color = TextMuted,
                maxLines = 3,
            )
        }
        Spacer(Modifier.width(8.dp))
        androidx.compose.material3.Icon(
            imageVector = Icons.Filled.KeyboardArrowRight,
            contentDescription = "Open the capture-card firmware repository",
            tint = TextMuted,
        )
    }
}

private const val FIRMWARE_REPO_URL = "https://github.com/proot411/ms2109-d7-hdmi-led"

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
