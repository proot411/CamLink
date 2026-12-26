package com.camlink.app.stream.rtsp

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import kotlin.random.Random

/** Lifecycle of one client session (RFC 2326 §10.2 state machine, simplified). */
internal enum class RtspState { INIT, READY, PLAYING }

/**
 * One RTSP client session: its UDP RTP/RTCP port pair, SSRC, packetizer and state.
 *
 * Created by [RtspServer] on `SETUP`; destroyed on `TEARDOWN`, client disconnect,
 * server stop, or the60s timeout. All socket mutation happens under `this`.
 */
internal class RtspSession(
    val id: String,
    /** Address the client's RTP/RTCP ports live on (the RTSP peer address). */
    val clientAddress: InetAddress,
    val clientRtpPort: Int,
    val clientRtcpPort: Int,
    /** Absolute URL of the announced stream, used for `RTP-Info`. */
    val sessionUrl: String,
) {
    @Volatile
    var state: RtspState = RtspState.INIT

    /** Wall-clock time of the last request touching this session (for the60s timeout). */
    @Volatile
    var lastActivityMs: Long = System.currentTimeMillis()

    /** Server-side RTP socket, bound to an even port; `null` once closed. */
    @Volatile
    var rtpSocket: DatagramSocket? = null

    /** Server-side RTCP socket, bound to `rtpPort + 1`. */
    @Volatile
    var rtcpSocket: DatagramSocket? = null

    var serverRtpPort: Int = -1
        private set
    var serverRtcpPort: Int = -1
        private set

    /** Random32-bit SSRC shared by RTP packets and the RTCP Sender Report. */
    val ssrc: Int = Random.nextInt()

    val packetizer = RtpPacketizer(ssrc)

    /** RTCP packet/octet counters for the Sender Report (guarded by `this`). */
    private var rtcpPackets = 0L
    private var rtcpOctets = 0L
    private var nextRtcpAtMs: Long = 0L

    @Volatile
    private var stopped = false

    private var rtcpDrainThread: Thread? = null

    /** Binds the RTP+RTCP UDP socket pair. Throws [java.net.SocketException] if no pair is free. */
    @Throws(SocketException::class)
    fun bindSockets(rtp: DatagramSocket, rtcp: DatagramSocket, rtpPort: Int, rtcpPort: Int) {
        synchronized(this) {
            rtpSocket = rtp
            rtcpSocket = rtcp
            serverRtpPort = rtpPort
            serverRtcpPort = rtcpPort
            // Drain incoming RTCP (RR reports etc.) so the receive buffer never fills.
            rtcpDrainThread = Thread({ drainRtcp() }, "rtsp-rtcp-drain-$id").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Sends one access unit to the client if we are in the PLAYING state. */
    fun sendAccessUnit(annexB: ByteArray, presentationTimeUs: Long) {
        if (state != RtspState.PLAYING) return
        val socket = rtpSocket ?: return
        val target = clientRtpPort
        try {
            // Serialize per session: onAccessUnit comes from the encoder thread while
            // PAUSE/TEARDOWN may close sockets concurrently.
            synchronized(this) {
                if (state != RtspState.PLAYING || socket.isClosed) return
                val packets = packetizer.packetize(annexB, presentationTimeUs)
                for (packet in packets) {
                    socket.send(DatagramPacket(packet, packet.size, clientAddress, target))
                    rtcpPackets++
                    rtcpOctets += packet.size - RtpPacketizer.RTP_HEADER_SIZE
                }
            }
        } catch (e: SocketException) {
            // Socket closed concurrently (TEARDOWN/expiry) — nothing to do.
        } catch (e: Exception) {
            // Never let a send failure escape into the encoder drain thread.
        }
    }

    /** Sends an RTCP Sender Report if the5s period elapsed (called by the server's janitor). */
    fun maybeSendSenderReport(nowMs: Long) {
        if (nowMs < nextRtcpAtMs) return
        val socket = rtcpSocket ?: return
        try {
            synchronized(this) {
                if (socket.isClosed || state == RtspState.INIT) return
                nextRtcpAtMs = nowMs + RTCP_INTERVAL_MS
                val sr = buildSenderReport(nowMs)
                socket.send(DatagramPacket(sr, sr.size, clientAddress, clientRtcpPort))
            }
        } catch (e: Exception) {
            // Best-effort telemetry; ignore.
        }
    }

    /** Marks the session as no longer sending and releases all sockets. Idempotent. */
    fun close() {
        synchronized(this) {
            if (stopped) return
            stopped = true
            state = RtspState.INIT
            try {
                rtcpSocket?.close()
            } catch (_: Exception) {
            }
            try {
                rtpSocket?.close()
            } catch (_: Exception) {
            }
            rtcpSocket = null
            rtpSocket = null
        }
        rtcpDrainThread?.interrupt()
    }

    val isClosed: Boolean
        get() = stopped

    /** Discards incoming RTCP datagrams until the socket closes. */
    private fun drainRtcp() {
        val socket = rtcpSocket ?: return
        val buf = ByteArray(1500)
        try {
            socket.soTimeout = 1000 // wake up periodically to observe `stopped`
            while (!stopped && !socket.isClosed) {
                try {
                    socket.receive(DatagramPacket(buf, buf.size))
                } catch (_: java.net.SocketTimeoutException) {
                    // No RTCP received — just keep draining.
                }
            }
        } catch (_: Exception) {
            // Socket closed or reset — thread exits.
        }
    }

    /** Builds a28-byte RTCP Sender Report (PT=200, length=6), RFC 3550 §6.4.1. */
    private fun buildSenderReport(nowMs: Long): ByteArray {
        val sr = ByteArray(28)
        sr[0] = 0x80.toByte() // V=2, P=0, RC=0
        sr[1] = 200.toByte() // PT=SR
        sr[2] = 0
        sr[3] = 6 // length =7 words − 1
        sr[4] = ((ssrc ushr 24) and 0xFF).toByte()
        sr[5] = ((ssrc ushr 16) and 0xFF).toByte()
        sr[6] = ((ssrc ushr 8) and 0xFF).toByte()
        sr[7] = (ssrc and 0xFF).toByte()
        // NTP timestamp: seconds since1900-01-01 + fraction (2^32 ticks per second).
        val ntpSeconds = (nowMs / 1000) + 2_208_988_800L
        val ntpFraction = ((nowMs % 1000) * 0x1_0000_0000L) / 1000
        write32(sr, 8, ntpSeconds.toInt())
        write32(sr, 12, ntpFraction.toInt())
        // RTP timestamp (90 kHz) and counts.
        write32(sr, 16, packetizer.rtpTimestamp(nowMs * 1000))
        write32(sr, 20, rtcpPackets.toInt())
        write32(sr, 24, rtcpOctets.toInt())
        return sr
    }

    private fun write32(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = ((value ushr 24) and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 3] = (value and 0xFF).toByte()
    }

    companion object {
        /** RTCP Sender Report interval (RFC 3550 §6.2 suggests ≤5s). */
        const val RTCP_INTERVAL_MS = 5_000L
    }
}
