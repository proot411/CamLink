package com.camlink.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.camlink.app.model.StreamState
import com.camlink.app.service.StreamService
import com.camlink.app.ui.screens.DeviceListScreen
import com.camlink.app.ui.screens.PreviewScreen
import com.camlink.app.ui.theme.CamLinkTheme

/**
 * Hosts the two CamLink screens: the USB device list while nothing is
 * open, the preview monitor while the pipeline runs. Also owns the
 * one-shot notification permission request and the `USB_DEVICE_ATTACHED`
 * launch intent.
 */
class MainActivity : ComponentActivity() {

    /** Registered during construction, as required before `onStart`. */
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /**
     * Android 13+ requires CAMERA before it will even show the USB
     * permission dialog for a UVC device. Granted once, then the queued
     * device (from a USB attach intent) opens.
     */
    private var pendingCameraDeviceId: Int? = null
    private var cameraRequestLaunched = false

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                pendingCameraDeviceId?.let { deviceId ->
                    pendingCameraDeviceId = null
                    StreamService.start(this, deviceId)
                }
            } else {
                StreamState.update {
                    it.copy(
                        lastError = "Camera permission is required for USB video — " +
                            "allow it in Settings → Apps → CamLink → Permissions"
                    )
                }
            }
        }

    private fun cameraGranted(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private val appViewModel: AppViewModel by lazy {
        ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AppViewModel(application) as T
            }
        ).get(AppViewModel::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val viewModel = appViewModel
        startPipelineFromAttachIntent(intent)

        setContent {
            CamLinkTheme {
                LaunchedEffect(Unit) {
                    val needsPermission = Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) != PackageManager.PERMISSION_GRANTED
                    if (needsPermission) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    // Android 13+ cannot show the USB permission dialog for
                    // a UVC device until CAMERA is granted — ask up front.
                    if (!cameraRequestLaunched && !cameraGranted()) {
                        cameraRequestLaunched = true
                        cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                }
                CamLinkApp(viewModel)
            }
        }
    }

    /**
     * The activity can be launched by plugging in a capture card: when
     * that intent carries a device we already hold permission for, open
     * it straight away. Without permission the device list shows up with
     * a "Grant access" button instead.
     */
    private fun startPipelineFromAttachIntent(intent: Intent?) {
        val device = readAttachedDevice(intent) ?: return
        if (StreamState.stats.value.previewing) return
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        if (!usbManager.hasPermission(device)) return // device list: Grant access
        if (cameraGranted()) {
            StreamService.start(this, device.deviceId)
        } else {
            // Hold the start until CAMERA lands; the result callback
            // resumes it (or shows the error when the user refuses).
            pendingCameraDeviceId = device.deviceId
            if (!cameraRequestLaunched) {
                cameraRequestLaunched = true
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        }
    }

    private fun readAttachedDevice(intent: Intent?): UsbDevice? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }
}

/** Picks the screen from the live pipeline state. */
@Composable
private fun CamLinkApp(viewModel: AppViewModel) {
    val stats by viewModel.stats.collectAsState()
    // The no-device screen keeps the user on the monitor — the pipeline
    // (and stream) is still alive behind the state card.
    if (stats.previewing || stats.placeholder != null) {
        PreviewScreen(viewModel)
    } else {
        DeviceListScreen(viewModel)
    }
}
