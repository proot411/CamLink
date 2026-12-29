package com.camlink.app.uvc

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import dev.branowl.uvc.UvcCameraSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Discovers attached USB video devices and owns the permission dance.
 *
 * Discovery filters to UVC-class devices plus Macrosilicon capture cards
 * (0x534D — some firmwares report vendor-specific descriptors that would
 * otherwise be invisible to a class-only scan). Attach/detach broadcasts
 * keep [devices] current while the receiver is registered.
 */
class UsbDeviceWatcher(context: Context) {

    private val appContext = context.applicationContext
    private val usbManager: UsbManager =
        appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    private val _devices = MutableStateFlow<List<UvcDeviceInfo>>(emptyList())
    val devices: StateFlow<List<UvcDeviceInfo>> = _devices

    /** Invoked with (deviceId, granted) when the user answers the permission dialog. */
    @Volatile
    var onPermissionResult: ((deviceId: Int, granted: Boolean) -> Unit)? = null

    /** Invoked when the device being used is unplugged. */
    @Volatile
    var onDeviceDetached: ((deviceId: Int) -> Unit)? = null

    /** Invoked when a (possibly re-enumerated) device shows up. */
    @Volatile
    var onDeviceAttached: ((deviceId: Int) -> Unit)? = null

    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    android.util.Log.i(
                        "UsbDeviceWatcher",
                        "permission result: device=${device?.deviceId} granted=$granted"
                    )
                    refresh()
                    device?.let { onPermissionResult?.invoke(it.deviceId, granted) }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    android.util.Log.i("UsbDeviceWatcher", "USB device attached")
                    refresh()
                    val attached = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    attached?.let { onDeviceAttached?.invoke(it.deviceId) }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    android.util.Log.i(
                        "UsbDeviceWatcher",
                        "USB device detached: device=${device?.deviceId}"
                    )
                    refresh()
                    device?.let { onDeviceDetached?.invoke(it.deviceId) }
                }
            }
        }
    }

    /** Starts receiving USB broadcasts and performs the initial scan. */
    fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            // RECEIVER_EXPORTED on purpose: the USB permission result is
            // delivered by the SYSTEM (uid 1000) through our PendingIntent,
            // and a NOT_EXPORTED receiver silently refuses that broadcast —
            // the grant dialog would close with no callback, which reads as
            // "nothing happened". The action string is package-scoped and
            // the intent carries only a device extra, so a spoofed grant
            // cannot open a device the app lacks real permission for.
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter)
        }
        registered = true
        refresh()
    }

    fun unregister() {
        if (!registered) return
        runCatching { appContext.unregisterReceiver(receiver) }
        registered = false
    }

    /** Rescans [UsbManager.deviceList] and publishes the UVC candidates. */
    fun refresh() {
        _devices.value = usbManager.deviceList.values
            .filter { isUvcCandidate(it) }
            .map { device ->
                UvcDeviceInfo(
                    deviceId = device.deviceId,
                    name = device.productName?.takeIf { it.isNotBlank() }
                        ?: String.format("VID_%04X&PID_%04X", device.vendorId, device.productId),
                    vendorId = device.vendorId,
                    productId = device.productId,
                    hasPermission = usbManager.hasPermission(device)
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    fun findDevice(deviceId: Int): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { it.deviceId == deviceId }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    /**
     * Shows the system USB permission dialog. The result arrives on
     * [onPermissionResult]; a device that previously chose "always" resolves
     * immediately without a dialog.
     */
    fun requestPermission(device: UsbDevice) {
        if (usbManager.hasPermission(device)) {
            android.util.Log.i("UsbDeviceWatcher", "requestPermission: already granted, device=${device.deviceId}")
            onPermissionResult?.invoke(device.deviceId, true)
            return
        }
        android.util.Log.i(
            "UsbDeviceWatcher",
            "requestPermission: showing system dialog for device=${device.deviceId} " +
                "(${String.format("VID_%04X&PID_%04X", device.vendorId, device.productId)})"
        )
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
            .putExtra(UsbManager.EXTRA_DEVICE, device)
        val flags = if (Build.VERSION.SDK_INT >= 31) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pending = PendingIntent.getBroadcast(appContext, 0, intent, flags)
        usbManager.requestPermission(device, pending)
    }

    /** Opens a claimed connection to the device, or null when permission is missing. */
    fun openConnection(device: UsbDevice) =
        if (usbManager.hasPermission(device)) usbManager.openDevice(device) else null

    companion object {
        private const val ACTION_USB_PERMISSION = "com.camlink.app.USB_PERMISSION"

        private const val MACROSILICON_VID = 0x534D

        /**
         * True for devices that plausibly speak UVC: device- or interface-level
         * Video class (0x0E), or any Macrosilicon capture card regardless of
         * how its descriptors are classed.
         */
        fun isUvcCandidate(device: UsbDevice): Boolean {
            if (device.vendorId == MACROSILICON_VID) return true
            if (UvcCameraSession.isUvcDevice(device)) return true
            // Belt and braces: scan interfaces for the Video class directly so
            // a library change can never hide a device from the list.
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) return true
            }
            return false
        }
    }
}
