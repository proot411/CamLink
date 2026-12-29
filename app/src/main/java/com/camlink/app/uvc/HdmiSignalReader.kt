package com.camlink.app.uvc

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log

/**
 * Reads the MS2109 D7 capture card's HDMI-signal flag straight from its
 * vendor HID interface — the phone-side equivalent of the PC watcher in
 * [ms2109-d7-hdmi-led/hdmi_keys.py](https://github.com/proot411/ms2109-d7-hdmi-led),
 * minus the keystrokes: transitions arrive through [onSignal] instead.
 *
 * Protocol (from that repo's `check_led_status.py`, vendor command 0xB5 =
 * XDATA read):
 *
 * ```
 * SET_FEATURE: [0xB5, addr>>8, addr&0xFF, 0,0,0,0,0]  (report id 0 lives in wValue)
 * GET_FEATURE : echo of command+address, value at byte 3 (8-byte reply)
 *               or byte 4 (9-byte reply with a leading report-id 0)
 * signal present = (byte(0x20) and 0x10) == 0
 * ```
 *
 * On Android there is no root-accessible `/dev/hidraw*`, so the same
 * requests go over **usbfs control transfers** on EP0 through
 * [UsbDeviceConnection]: class SET_REPORT / GET_REPORT to the HID
 * interface, claimed with `force = true` (detaches the kernel hid driver;
 * the interface carries no input usages, so nothing loses a device).
 *
 * Guard rails ported from the PC tooling:
 *  - chip id at 0xF800 must read 0xD7 before the flag is interpreted
 *    (other revisions map 0x20 differently — never guess);
 *  - a read failure pauses detection (state → unknown) instead of
 *    reporting a false "no signal";
 *  - one silent baseline per connection via [SignalDebouncer], 1 s stable,
 *    polled every 200 ms while capture is active.
 */
class HdmiSignalReader(context: Context) {

    /**
     * Debounced signal transitions. (present, baseline): [baseline]=true
     * marks the first stable reading of a connection — record the state
     * but expect the caller to decide whether it warrants a UI change.
     */
    @Volatile
    var onSignal: ((present: Boolean, baseline: Boolean) -> Unit)? = null

    /** One-shot report when detection cannot run (logged, state → unknown). */
    @Volatile
    var onUnavailable: ((reason: String) -> Unit)? = null

    private val appContext = context.applicationContext
    private val usbManager: UsbManager =
        appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    @Volatile
    private var running = false

    private var thread: Thread? = null

    fun start(device: UsbDevice) {
        if (running) return
        running = true
        thread = Thread({ loop(device) }, "camlink-hdmi").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    // ------------------------------------------------------------------
    // Poll loop
    // ------------------------------------------------------------------

    private fun loop(device: UsbDevice) {
        var conn: UsbDeviceConnection? = null
        var hid: UsbInterface? = null
        val debouncer = SignalDebouncer()
        var reported = false      // one onUnavailable per outage
        var backoffUntil = 0L
        Log.i(TAG, "reader thread started for ${device.deviceName}")

        while (running) {
            try {
                if (conn == null) {
                    val now = System.currentTimeMillis()
                    if (now < backoffUntil) {
                        Thread.sleep(200)
                        continue
                    }
                    conn = openAndClaim(device)
                    hid = findCommandInterface(device)
                    if (!conn.claimInterface(hid, true)) {
                        throw IllegalStateException("claimInterface(${hid.id}) failed")
                    }
                    reported = false
                    val chip = readByte(conn, hid, 0xF800)
                    if (chip != 0xD7) {
                        // Other revisions put other things at 0x20 — the
                        // PC tooling refuses them too. Disable cleanly.
                        onUnavailable?.invoke(
                            String.format("chip id 0x%02X is not MS2109 D7 — signal state unsupported", chip)
                        )
                        Log.i(TAG, "unsupported chip id 0x${Integer.toHexString(chip)}; reader idle")
                        while (running) Thread.sleep(500)
                        return
                    }
                    Log.i(TAG, "MS2109 D7 verified; polling IRAM 0x20 for HDMI signal")
                }

                // Re-establish non-null locals: the open branch above
                // guarantees both, but the compiler can't carry that
                // invariant across the loop back-edge.
                val c = conn ?: error("connection state lost")
                val h = hid ?: error("command interface state lost")
                val flags = readByte(c, h, 0x20)
                val present = flags and 0x10 == 0
                val update = debouncer.update(present, System.nanoTime() / 1e9)
                if (update != null) {
                    Log.i(
                        TAG,
                        if (update.baseline) "baseline: HDMI " + (if (update.stable) "present" else "absent")
                        else "HDMI signal " + (if (update.stable) "appeared" else "disappeared") +
                            " (flags20=0x${Integer.toHexString(flags)})"
                    )
                    onSignal?.invoke(update.stable, update.baseline)
                }
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (t: Throwable) {
                if (!running) break
                runCatching { conn?.close() }
                conn = null
                hid = null
                debouncer.reset() // reconnect = silent re-baseline
                backoffUntil = System.currentTimeMillis() + RETRY_DELAY_MS
                if (!reported) {
                    reported = true
                    Log.w(TAG, "HID read unavailable: ${t.message}; pausing (state → unknown)")
                    onUnavailable?.invoke(t.message ?: "HID read failed")
                }
            }
        }
        runCatching { conn?.close() }
        Log.i(TAG, "reader thread stopped")
    }

    private fun openAndClaim(device: UsbDevice): UsbDeviceConnection =
        usbManager.openDevice(device)
            ?: throw IllegalStateException("openDevice returned null (permission lost?)")

    /** Vendor command channel: the HID class interface, else vendor-specific. */
    private fun findCommandInterface(device: UsbDevice): UsbInterface {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_HID) return iface
        }
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC) return iface
        }
        throw IllegalStateException("no HID/vendor interface for vendor commands")
    }

    // ------------------------------------------------------------------
    // Vendor read (0xB5) over usbfs
    // ------------------------------------------------------------------

    /** Wire layout to try first: command byte first (report id 0 lives in wValue). */
    private var layoutCommandFirst = true
    private var layoutProbed = false

    private fun readByte(conn: UsbDeviceConnection, hid: UsbInterface, address: Int): Int {
        val hi = (address shr 8) and 0xFF
        val lo = address and 0xFF
        val attempts = if (layoutProbed) listOf(layoutCommandFirst) else listOf(true, false)
        var lastError: Exception? = null
        for (commandFirst in attempts) {
            try {
                val value = transferOnce(conn, hid, hi, lo, commandFirst)
                layoutCommandFirst = commandFirst
                layoutProbed = true
                return value
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("HID read failed")
    }

    private fun transferOnce(
        conn: UsbDeviceConnection,
        hid: UsbInterface,
        hi: Int,
        lo: Int,
        commandFirst: Boolean,
    ): Int {
        // SET_FEATURE: report type Feature (3), report id 0 → wValue 0x0300.
        val payload = if (commandFirst) {
            byteArrayOf(0xB5.toByte(), hi.toByte(), lo.toByte(), 0, 0, 0, 0, 0)
        } else {
            byteArrayOf(0, 0xB5.toByte(), hi.toByte(), lo.toByte(), 0, 0, 0, 0, 0)
        }
        val sent = conn.controlTransfer(
            REQ_TYPE_SET, REQ_SET_REPORT, VALUE_FEATURE_REPORT, hid.id,
            payload, payload.size, TIMEOUT_MS,
        )
        if (sent != payload.size) {
            throw IllegalStateException("SET_REPORT failed ($sent)")
        }

        val reply = ByteArray(REPLY_SIZE)
        val got = conn.controlTransfer(
            REQ_TYPE_GET, REQ_GET_REPORT, VALUE_FEATURE_REPORT, hid.id,
            reply, reply.size, TIMEOUT_MS,
        )
        if (got < 4) throw IllegalStateException("GET_REPORT returned $got bytes")

        // Echo check: command + address must come back before the value.
        val echoOk = when {
            got >= 4 && u8(reply[0]) == 0xB5 && u8(reply[1]) == hi && u8(reply[2]) == lo ->
                u8(reply[3])
            got >= 5 && u8(reply[0]) == 0 && u8(reply[1]) == 0xB5 &&
                u8(reply[2]) == hi && u8(reply[3]) == lo ->
                u8(reply[4])
            else -> throw IllegalStateException(
                "HID echo mismatch (got $got: ${reply.take(got).joinToString(" ") { "%02x".format(it) }})"
            )
        }
        return echoOk
    }

    private fun u8(b: Byte): Int = b.toInt() and 0xFF

    companion object {
        private const val TAG = "HdmiSignalReader"
        private const val POLL_INTERVAL_MS = 200L   // same cadence as hdmi_keys.py
        private const val RETRY_DELAY_MS = 1_000L
        private const val TIMEOUT_MS = 500

        // bmRequestType: class | interface. bRequest: HID SET_REPORT / GET_REPORT.
        private const val REQ_TYPE_SET = 0x21
        private const val REQ_TYPE_GET = 0xA1
        private const val REQ_SET_REPORT = 0x09
        private const val REQ_GET_REPORT = 0x01
        private const val VALUE_FEATURE_REPORT = 0x0300
        private const val REPLY_SIZE = 9
    }
}
