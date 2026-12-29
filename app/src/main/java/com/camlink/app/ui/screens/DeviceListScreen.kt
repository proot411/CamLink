package com.camlink.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.camlink.app.model.AppSettings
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
import com.camlink.app.ui.theme.RecDim
import com.camlink.app.ui.theme.Surface as SurfaceColor
import com.camlink.app.ui.theme.TextMuted
import com.camlink.app.ui.theme.TextPrimary
import com.camlink.app.uvc.UvcDeviceInfo

/**
 * Screen A — the USB video device list. Shown while no pipeline is
 * open; each row either connects straight away or asks for the USB
 * permission first.
 */
@Composable
fun DeviceListScreen(viewModel: AppViewModel, modifier: Modifier = Modifier) {
    val devices by viewModel.devices.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val stats by viewModel.stats.collectAsState()

    // A pipeline that failed during/after "Grant access" lands back on
    // this screen — without this strip the failure looks like a silent
    // restart, which is exactly what users report.
    var dismissedError by remember { mutableStateOf<String?>(null) }
    val pipelineError = stats.lastError

    // Settings live here too: the state-card customization and the
    // firmware link must be reachable with no device attached.
    var settingsOpen by remember { mutableStateOf(false) }

    // A cleared pipeline (null error) re-arms dismissal so the same
    // failure shows again on the next attempt.
    LaunchedEffect(pipelineError) {
        if (pipelineError == null) dismissedError = null
    }

    // Android 13+ needs CAMERA before the USB permission dialog can even
    // appear for a UVC device — request it inline, then continue the
    // grant that was waiting on it.
    val context = LocalContext.current
    var pendingGrantDeviceId by remember { mutableStateOf<Int?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val deviceId = pendingGrantDeviceId
        pendingGrantDeviceId = null
        if (granted && deviceId != null) {
            viewModel.grantAccess(deviceId)
        } else if (!granted) {
            viewModel.reportCameraPermissionNeeded()
        }
    }

    fun requestUsbPermission(deviceId: Int) {
        val cameraNeeded = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        if (cameraNeeded) {
            pendingGrantDeviceId = deviceId
            cameraLauncher.launch(Manifest.permission.CAMERA)
        } else {
            viewModel.grantAccess(deviceId)
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .background(Background)
            .padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column {
                Text(
                    text = "CamLink",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "USB VIDEO \u2192 OBS",
                    style = MonoStyle.copy(fontSize = 11.sp, letterSpacing = 1.4.sp),
                    color = TextMuted,
                )
            }
            TooltipIconButton(
                label = "Settings",
                icon = Icons.Filled.Settings,
                onClick = { settingsOpen = true },
                tint = TextPrimary,
            )
        }
        Spacer(Modifier.height(14.dp))
        Hairline()
        Spacer(Modifier.height(12.dp))

        SectionHeader(
            title = "USB VIDEO DEVICES",
            trailing = {
                if (devices.isNotEmpty()) {
                    Text(
                        text = "${devices.size} FOUND",
                        style = MonoStyle.copy(fontSize = 11.sp),
                        color = TextMuted,
                    )
                }
            },
        )
        Spacer(Modifier.height(8.dp))

        if (pipelineError != null && pipelineError != dismissedError) {
            PipelineErrorStrip(
                error = pipelineError,
                onDismiss = { dismissedError = pipelineError },
            )
            Spacer(Modifier.height(8.dp))
        }

        if (devices.isEmpty()) {
            EmptyDeviceState(
                onRescan = viewModel::refreshDevices,
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                items(devices, key = { it.deviceId }) { device ->
                    DeviceRow(
                        device = device,
                        onConnect = { viewModel.connect(device.deviceId) },
                        onGrant = { requestUsbPermission(device.deviceId) },
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Hairline()
        Spacer(Modifier.height(8.dp))
        Text(
            text = "UDP :${settings?.destinationPort ?: AppSettings.DEFAULT_UDP_PORT}" +
                "  \u00B7  RTSP :${settings?.rtspPort ?: AppSettings.DEFAULT_RTSP_PORT}" +
                "  \u00B7  DASH :${AppSettings.DEFAULT_HTTP_PORT}",
            style = MonoStyle.copy(fontSize = 11.sp),
            color = TextMuted,
            maxLines = 1,
        )
    }

    if (settingsOpen) {
        SettingsSheet(viewModel = viewModel, onDismiss = { settingsOpen = false })
    }
}

/** One attached device: identity, permission state, one action. */
@Composable
private fun DeviceRow(
    device: UvcDeviceInfo,
    onConnect: () -> Unit,
    onGrant: () -> Unit,
) {
    Surface(
        color = SurfaceColor,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = device.name,
                    fontSize = 14.sp,
                    color = TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "VID_%04X \u00B7 PID_%04X".format(device.vendorId, device.productId),
                    style = MonoStyle.copy(fontSize = 11.sp),
                    color = TextMuted,
                    maxLines = 1,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = if (device.hasPermission) {
                        "USB PERMISSION OK"
                    } else {
                        "USB PERMISSION REQUIRED"
                    },
                    style = MonoStyle.copy(fontSize = 11.sp),
                    color = if (device.hasPermission) Accent else TextMuted,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(12.dp))
            if (device.hasPermission) {
                CamButton("Connect", onClick = onConnect, style = CamButtonStyle.Primary)
            } else {
                CamButton("Grant access", onClick = onGrant, style = CamButtonStyle.Neutral)
            }
        }
    }
}

/** Bordered panel + Rescan — a static state, never a spinner. */
@Composable
private fun EmptyDeviceState(onRescan: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        color = SurfaceColor,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Border),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "NO USB VIDEO DEVICE DETECTED",
                style = MonoStyle.copy(fontSize = 12.sp),
                color = TextMuted,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Plug in a webcam or HDMI capture card.",
                fontSize = 13.sp,
                color = TextMuted,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            CamButton("Rescan", onClick = onRescan, style = CamButtonStyle.Neutral)
        }
    }
}

/**
 * Why the pipeline died, shown where the user will see it: a RecDim
 * strip with the raw error in the instrument voice, dismissible.
 */
@Composable
private fun PipelineErrorStrip(error: String, onDismiss: () -> Unit) {
    Surface(
        color = RecDim,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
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
}
