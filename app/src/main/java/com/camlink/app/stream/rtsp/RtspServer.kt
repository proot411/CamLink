package com.camlink.app.stream.rtsp

import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Minimal RTSP/1.0 server (RFC 2326) serving one H264 (RFC 6184) video track so that
 * OBS / ffplay can connect with `rtsp://<phone-ip>:8554/live`.
 *
 * Threading: one accept thread (which also runs the60s session janitor and RTCP
 * Sender Reports via a1s `ServerSocket.soTimeout` tick) plus one reader thread per
 * client connection. [onAccessUnit] runs on the caller's (encoder) thread and never
 * blocks beyond a best-effort datagram send or interleaved TCP write.
 *
 * Transports: UDP unicast (classic `client_port` pair) and TCP interleaved
 * (RFC 2326 §10.12), so ffplay/OBS work with `-rtsp_transport tcp` as well.
 *
 * Pure JVM: no Android dependencies — fully unit-testable.
 *
 * Usage:
 * ```
 * val server = RtspServer(port = 8554) { pipelineStreamInfo() }
 * server.start()
 * server.onAccessUnit(annexB, ptsUs, isKeyFrame)   // encoder drain thread
 * server.stop()
 * ```
 *
 * @param port TCP port to bind; `0` picks an ephemeral port (see [localPort]).
 * @param streamInfo lazy snapshot of the encoded stream (SPS/PPS/dimensions).
 */
class RtspServer(
    private val port: Int = 8554,
    private val streamInfo: () -> RtspStreamInfo,
) {
    /** Invoked with a human-readable description whenever an internal error occurs. */
    @Volatile
    var onError: ((String) -> Unit)? = null

    /** Number of sessions currently in the PLAYING state. */
    val clientCount: Int
        get() = sessions.values.count { it.state == RtspState.PLAYING }

    /** The actual TCP port in use (after [start]); `-1` when not started. Useful with `port = 0`. */
    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    private val sessions = ConcurrentHashMap<String, RtspSession>()
    private val clientSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val readerThreads = ConcurrentHashMap.newKeySet<Thread>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    @Volatile
    private var acceptThread: Thread? = null

    /** Binds the TCP listener and starts the accept thread. Idempotent. */
    @Synchronized
    fun start() {
        if (running) return
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            ss.soTimeout = ACCEPT_TICK_MS // accept() doubles as our1s maintenance tick
            serverSocket = ss
            running = true
            acceptThread = Thread(::acceptLoop, "rtsp-accept").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            serverSocket = null
            running = false
            reportError("RTSP start failed on port $port: $e")
        }
    }

    /** Closes every socket and joins the threads (within ~1s). Idempotent. */
    fun stop() {
        synchronized(this) {
            if (!running && serverSocket == null) return
            running = false
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null

        // Unblock reader threads and release UDP ports.
        for (socket in clientSockets) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
        clientSockets.clear()
        for (session in sessions.values) {
            session.close()
        }
        sessions.clear()

        // Join accept + reader threads with a shared ~1s budget; all their sockets
        // are already closed above, so they should return almost immediately.
        val deadline = System.currentTimeMillis() + JOIN_TIMEOUT_MS
        val accept = acceptThread
        acceptThread = null
        val threads = mutableListOf<Thread>()
        if (accept != null) threads += accept
        threads += readerThreads
        readerThreads.clear()
        for (thread in threads) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            if (thread === Thread.currentThread()) continue
            try {
                thread.join(remaining)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
    }

    /**
     * Called from the encoder drain thread for every encoded access unit. MUST NOT block.
     * Returns immediately when no client session exists (hot path).
     *
     * @param annexB full access unit with Annex-B start codes.
     * @param presentationTimeUs encoder PTS; converted to a 90 kHz RTP timestamp.
     * @param isKeyFrame informational; all frames are forwarded once a client is PLAYing.
     */
    fun onAccessUnit(annexB: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean) {
        if (sessions.isEmpty()) return // hot path: no clients → no work
        for (session in sessions.values) {
            try {
                session.sendAccessUnit(annexB, presentationTimeUs)
            } catch (e: Exception) {
                reportError("RTP send failed for session ${session.id}: $e")
            }
        }
    }

    // ------------------------------------------------------------------ accept loop

    private fun acceptLoop() {
        val ss = serverSocket ?: return
        while (running) {
            try {
                val socket = ss.accept()
                socket.tcpNoDelay = true
                clientSockets += socket
                val reader = Thread({ handleClient(socket) }, "rtsp-client").apply {
                    isDaemon = true
                }
                readerThreads += reader
                reader.start()
            } catch (_: SocketTimeoutException) {
                // Periodic tick: expire idle sessions and emit due RTCP Sender Reports.
                maintenanceTick()
            } catch (e: Exception) {
                if (running) reportError("RTSP accept failed: $e")
            }
        }
    }

    /** Expires sessions idle past [SESSION_TIMEOUT_MS] and sends due RTCP SRs. */
    private fun maintenanceTick() {
        val now = System.currentTimeMillis()
        for (session in sessions.values) {
            if (now - session.lastActivityMs > SESSION_TIMEOUT_MS) {
                // Expired: close sockets and drop the session (RFC 2326 §13.5.1 timeout=60).
                sessions.remove(session.id, session)
                session.close()
            } else {
                session.maybeSendSenderReport(now)
            }
        }
    }

    // ------------------------------------------------------------------ per-connection reader

    private fun handleClient(socket: Socket) {
        var boundSession: RtspSession? = null // session created by this connection's SETUP
        try {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val buffer = ByteArray(REQUEST_BUFFER_SIZE)
            var buffered = 0
            var eof = false

            while (running && !eof) {
                // Parse every complete request already buffered (requests may span reads).
                while (true) {
                    val parsed = try {
                        RtspRequest.parse(buffer, buffered)
                    } catch (e: IllegalArgumentException) {
                        // Malformed request line/header → 400 and drop the buffer.
                        respond(rtspResponse(null, 400, "Bad Request"), boundSession, output)
                        buffered = 0
                        break
                    }
                    if (parsed == null) break // need more bytes
                    val (request, consumed) = parsed
                    // Shift any pipelined bytes down.
                    System.arraycopy(buffer, consumed, buffer, 0, buffered - consumed)
                    buffered -= consumed

                    // dispatch() also reports the connection's new bound session:
                    // SETUP binds it, TEARDOWN releases it, everything else keeps it.
                    val (response, nextBound) = dispatch(request, socket.inetAddress, boundSession, output)
                    boundSession = nextBound
                    if (response != null) respond(response, nextBound, output)
                }

                if (buffered == buffer.size) {
                    // Header terminator never arrived within the buffer → give up.
                    respond(rtspResponse(null, 400, "Bad Request"), boundSession, output)
                    break
                }
                val read = try {
                    input.read(buffer, buffered, buffer.size - buffered)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (read < 0) {
                    eof = true // client disconnected
                    break
                }
                buffered += read
            }
        } catch (e: IOException) {
            // Connection reset / closed during stop() — normal teardown paths.
        } catch (e: Exception) {
            reportError("RTSP connection error: $e")
        } finally {
            readerThreads -= Thread.currentThread()
            clientSockets -= socket
            try {
                socket.close()
            } catch (_: Exception) {
            }
            // Client disconnect also cleans up its session.
            val session = boundSession
            if (session != null && sessions.remove(session.id, session)) {
                session.close()
            }
        }
    }

    /**
     * Writes a response on the connection. When the connection carries an
     * interleaved TCP session, the write goes through the session's monitor —
     * RTP frames from the encoder thread share the same stream, so bytes
     * must never interleave mid-frame.
     */
    private fun respond(bytes: ByteArray, session: RtspSession?, output: OutputStream) {
        if (session != null && session.interleaved) {
            session.writeMessage(bytes)
        } else {
            output.write(bytes)
            output.flush()
        }
    }

    /** Returns the session referenced by the request's `Session` header, if any. */
    private fun lookupSession(request: RtspRequest): RtspSession? {
        val raw = request.header("session") ?: return null
        val id = raw.substringBefore(';').trim()
        if (id.isEmpty()) return null
        val session = sessions[id] ?: return null
        // ANY request on a session refreshes its60s timeout (RFC 2326 §13.5.1).
        session.lastActivityMs = System.currentTimeMillis()
        return session
    }

    // ------------------------------------------------------------------ method dispatch

    /**
     * Executes [request] and returns the response bytes plus the session this connection
     * is bound to afterwards (`SETUP` binds a new one, successful `TEARDOWN` releases it).
     * The bytes are `null` only for PLAY on an interleaved session, which writes
     * its response itself (atomic with the PLAYING flip — see [RtspSession.beginPlay]).
     */
    private fun dispatch(
        request: RtspRequest,
        peer: InetAddress,
        bound: RtspSession?,
        output: OutputStream,
    ): Pair<ByteArray?, RtspSession?> {
        val cSeq = request.header("cseq")
            ?: return rtspResponse(null, 400, "Bad Request") to bound
        // Refresh timeout for session-scoped requests before any state check.
        lookupSession(request)

        val result: Pair<ByteArray?, RtspSession?> = when (request.method) {
            "OPTIONS" -> rtspResponse(
                cSeq, 200, "OK",
                "Public" to "OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER",
            ) to bound

            "DESCRIBE" -> describe(request, cSeq, peer) to bound
            "SETUP" -> setup(request, cSeq, peer, bound, output)
            "PLAY" -> play(request, cSeq) to bound
            "PAUSE" -> pause(request, cSeq) to bound
            "TEARDOWN" -> teardown(request, cSeq, bound)
            "GET_PARAMETER", "SET_PARAMETER" -> keepAlive(request, cSeq) to bound
            else -> rtspResponse(cSeq, 405, "Method Not Allowed", "Allow" to ALLOWED_METHODS) to bound
        }
        return result
    }

    private fun describe(request: RtspRequest, cSeq: String, peer: InetAddress): ByteArray {
        val info = streamInfo()
        if (info.sps == null || info.pps == null) {
            // Encoder has not emitted codec config yet — retry later.
            return rtspResponse(cSeq, 503, "Service Not Available")
        }
        val sdp = SdpBuilder.build(info)
        return rtspResponse(
            cSeq, 200, "OK",
            "Content-Type" to "application/sdp",
            "Content-Base" to contentBase(request, peer),
            body = sdp,
        )
    }

    private fun setup(
        request: RtspRequest,
        cSeq: String,
        peer: InetAddress,
        bound: RtspSession?,
        output: OutputStream,
    ): Pair<ByteArray, RtspSession?> {
        // Single-track server: a second SETUP on this connection is invalid state.
        if (bound != null && !bound.isClosed) {
            return rtspResponse(cSeq, 455, "Method Not Valid in This State") to bound
        }
        val transport = request.header("transport")
            ?: return rtspResponse(cSeq, 461, "Unsupported Transport") to bound
        val clientTransport = parseTransport(transport)
            ?: return rtspResponse(cSeq, 461, "Unsupported Transport") to bound

        return when (clientTransport) {
            // TCP interleaved: RTP shares this connection — no UDP ports involved.
            is ClientTransport.Tcp -> {
                val id = newSessionId()
                val session = RtspSession(
                    id = id,
                    clientAddress = peer,
                    clientRtpPort = 0,
                    clientRtcpPort = 0,
                    sessionUrl = contentBase(request, peer),
                    interleavedChannel = clientTransport.channel,
                    streamOut = output,
                )
                sessions[id] = session
                // SETUP completes → READY; PLAY will move it to PLAYING.
                session.state = RtspState.READY
                val response = rtspResponse(
                    cSeq, 200, "OK",
                    "Transport" to "RTP/AVP/TCP;unicast;" +
                        "interleaved=${clientTransport.channel}-${clientTransport.channel + 1}",
                    "Session" to "$id;timeout=$SESSION_TIMEOUT_SECONDS",
                )
                response to session
            }

            is ClientTransport.Udp -> {
                // Allocate an even RTP port + odd RTCP port from5004..50998.
                val pair = allocateUdpPair()
                    ?: return rtspResponse(cSeq, 503, "Service Not Available") to bound

                val id = newSessionId()
                val session = RtspSession(
                    id = id,
                    clientAddress = peer,
                    clientRtpPort = clientTransport.rtpPort,
                    clientRtcpPort = clientTransport.rtcpPort,
                    sessionUrl = contentBase(request, peer),
                )
                try {
                    session.bindSockets(pair.first, pair.second, pair.third, pair.third + 1)
                } catch (e: Exception) {
                    pair.first.close()
                    pair.second.close()
                    reportError("SETUP socket bind failed: $e")
                    return rtspResponse(cSeq, 503, "Service Not Available") to bound
                }
                sessions[id] = session
                // SETUP completes → READY; PLAY will move it to PLAYING.
                session.state = RtspState.READY

                val ssrcHex = "%08X".format(session.ssrc)
                val sdpTransport = "RTP/AVP;unicast;client_port=${clientTransport.rtpPort}-${clientTransport.rtcpPort};" +
                    "server_port=${pair.third}-${pair.third + 1};ssrc=$ssrcHex"
                val response = rtspResponse(
                    cSeq, 200, "OK",
                    "Transport" to sdpTransport,
                    "Session" to "$id;timeout=$SESSION_TIMEOUT_SECONDS",
                )
                response to session
            }
        }
    }

    private fun play(request: RtspRequest, cSeq: String): ByteArray? {
        val session = requireSession(request, cSeq) ?: return badRequestOr454(request, cSeq)
        return when (session.state) {
            RtspState.INIT ->
                rtspResponse(cSeq, 455, "Method Not Valid in This State")

            RtspState.READY, RtspState.PLAYING -> {
                // seq = the next sequence number that will be put on the wire; rtptime=0 at start.
                val response = rtspResponse(
                    cSeq, 200, "OK",
                    "Session" to session.id,
                    "Range" to "npt=0.000-",
                    "RTP-Info" to
                        "url=${session.sessionUrl};seq=${session.packetizer.sequence};rtptime=0",
                )
                if (session.beginPlay(response)) {
                    null // interleaved TCP: already on the wire, atomically with PLAYING
                } else {
                    session.state = RtspState.PLAYING
                    response
                }
            }
        }
    }

    private fun pause(request: RtspRequest, cSeq: String): ByteArray {
        val session = requireSession(request, cSeq) ?: return badRequestOr454(request, cSeq)
        if (session.state != RtspState.PLAYING) {
            return rtspResponse(cSeq, 455, "Method Not Valid in This State")
        }
        session.state = RtspState.READY // stop sending, keep the sockets
        return rtspResponse(cSeq, 200, "OK", "Session" to session.id)
    }

    private fun teardown(
        request: RtspRequest,
        cSeq: String,
        bound: RtspSession?,
    ): Pair<ByteArray, RtspSession?> {
        val session = requireSession(request, cSeq)
            ?: return badRequestOr454(request, cSeq) to bound
        sessions.remove(session.id, session)
        session.close()
        return rtspResponse(cSeq, 200, "OK", "Session" to session.id) to null
    }

    private fun keepAlive(request: RtspRequest, cSeq: String): ByteArray {
        // GET/SET_PARAMETER: refresh + acknowledge; unknown session → 454.
        val raw = request.header("session")
        if (raw != null) {
            val id = raw.substringBefore(';').trim()
            if (!sessions.containsKey(id)) {
                return rtspResponse(cSeq, 454, "Session Not Found")
            }
            return rtspResponse(cSeq, 200, "OK", "Session" to id)
        }
        return rtspResponse(cSeq, 200, "OK")
    }

    /** Resolves the session named by the `Session` header, or emits the right error. */
    private fun requireSession(request: RtspRequest, cSeq: String): RtspSession? {
        val raw = request.header("session")
        if (raw == null) return null
        val id = raw.substringBefore(';').trim()
        val session = sessions[id]
        if (session != null) session.lastActivityMs = System.currentTimeMillis()
        return session
    }

    /** Chooses between `400` (no Session header at all) and `454` (unknown session). */
    private fun badRequestOr454(request: RtspRequest, cSeq: String): ByteArray =
        if (request.header("session") == null) {
            rtspResponse(cSeq, 400, "Bad Request")
        } else {
            rtspResponse(cSeq, 454, "Session Not Found")
        }

    // ------------------------------------------------------------------ helpers

    /** `rtsp://host:port/path` — absolute URL of the announced stream. */
    private fun contentBase(request: RtspRequest, peer: InetAddress): String {
        val uri = request.uri
        if (uri.startsWith("rtsp://", ignoreCase = true)) return uri
        // Prefer the Host header; fall back to the RTSP peer address + bound port.
        val host = request.header("host")?.takeIf { it.isNotBlank() }
            ?: "${peer.hostAddress}:$localPort"
        return "rtsp://$host$uri"
    }

    /** Parses `client_port=A-B` from a Transport header (tolerates `RTP/AVP/UDP`). */
    private fun parseClientPorts(transport: String): Pair<Int, Int>? {
        val match = CLIENT_PORT_REGEX.find(transport) ?: return null
        val rtp = match.groupValues[1].toIntOrNull() ?: return null
        val rtcp = match.groupValues[2].toIntOrNull() ?: return null
        if (rtp !in 1..65535 || rtcp !in 1..65535) return null
        return rtp to rtcp
    }

    /** What the client asked for in SETUP's Transport header. */
    private sealed interface ClientTransport {
        /** UDP unicast: the client's RTP/RTCP port pair. */
        data class Udp(val rtpPort: Int, val rtcpPort: Int) : ClientTransport

        /** TCP interleaved on [channel] (RFC 2326 §10.12). */
        data class Tcp(val channel: Int) : ClientTransport
    }

    /**
     * Parses a Transport header, honoring comma-separated alternatives in the
     * client's preference order. The previous UDP-only parser answered `400`
     * to `RTP/AVP/TCP;unicast;interleaved=0-1`, so ffprobe with
     * `-rtsp_transport tcp` (and OBS's default) died at SETUP before PLAY.
     */
    private fun parseTransport(transport: String): ClientTransport? {
        for (alternative in transport.split(',')) {
            if (alternative.contains("TCP", ignoreCase = true)) {
                // Clients may omit `interleaved`; the RFC's default channels are 0-1.
                val channel = TCP_CHANNEL_REGEX.find(alternative)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                // channel + 1 must stay a valid byte — it carries RTCP.
                return if (channel in 0..254) ClientTransport.Tcp(channel) else null
            }
            parseClientPorts(alternative)?.let { (rtp, rtcp) -> return ClientTransport.Udp(rtp, rtcp) }
        }
        return null
    }

    /** Binds an even/odd UDP pair in [SERVER_PORT_MIN]..[SERVER_PORT_MAX]; null when exhausted. */
    private fun allocateUdpPair(): Triple<java.net.DatagramSocket, java.net.DatagramSocket, Int>? {
        var port = SERVER_PORT_MIN
        while (port <= SERVER_PORT_MAX) {
            val rtp = try {
                // No SO_REUSEADDR: we must detect a genuinely busy port and move on.
                java.net.DatagramSocket(null).apply {
                    bind(InetSocketAddress(port))
                }
            } catch (_: Exception) {
                port += 2
                continue
            }
            val rtcp = try {
                java.net.DatagramSocket(null).apply {
                    bind(InetSocketAddress(port + 1))
                }
            } catch (_: Exception) {
                rtp.close()
                port += 2
                continue
            }
            return Triple(rtp, rtcp, port)
        }
        return null
    }

    /** Random numeric session id, guaranteed not to collide with a live session. */
    private fun newSessionId(): String {
        while (true) {
            val id = Random.nextLong(SESSION_ID_MIN, SESSION_ID_MAX).toString()
            if (!sessions.containsKey(id)) return id
        }
    }

    private fun reportError(message: String) {
        try {
            onError?.invoke(message)
        } catch (_: Exception) {
            // Never let a user callback kill the server threads.
        }
    }

    private companion object {
        const val ACCEPT_TICK_MS = 1_000
        const val JOIN_TIMEOUT_MS = 1_000
        const val SESSION_TIMEOUT_SECONDS = 60
        const val SESSION_TIMEOUT_MS = SESSION_TIMEOUT_SECONDS * 1000L
        const val REQUEST_BUFFER_SIZE = 16 * 1024

        const val SERVER_PORT_MIN = 5004
        const val SERVER_PORT_MAX = 50998 // even start ports; RTCP uses port+1

        const val SESSION_ID_MIN = 100_000_000L
        const val SESSION_ID_MAX = 1_000_000_000L

        const val ALLOWED_METHODS =
            "OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER"

        val CLIENT_PORT_REGEX = Regex("""client_port\s*=\s*(\d+)\s*-\s*(\d+)""")
        val TCP_CHANNEL_REGEX = Regex("""interleaved\s*=\s*(\d+)""")
    }
}
