package com.camlink.app.stream.rtsp

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.Closeable
import java.io.EOFException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Drives a real [RtspServer] (bound to an ephemeral port) with a plain [Socket]
 * client plus local UDP sockets for RTP/RTCP. Deterministic and fast: every socket
 * carries a short timeout so nothing can hang the suite.
 */
class RtspProtocolTest {

    /** Response status/headers/body triple. */
    private class Resp(val status: Int, val headers: Map<String, String>, val body: String) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private class SetupResult(val sessionId: String, val serverRtp: Int, val serverRtcp: Int, val ssrc: String)

    /** Minimal RTSP-over-TCP client with its own CSeq counter and RTP/RTCP UDP ports. */
    private inner class Client : Closeable {
        val socket = Socket("127.0.0.1", server.localPort).apply { soTimeout = 2_000 }
        val rtp = DatagramSocket(0, InetAddress.getLoopbackAddress()).apply { soTimeout = 300 }
        val rtcp = DatagramSocket(0, InetAddress.getLoopbackAddress()).apply { soTimeout = 500 }
        var cseq = 0

        fun request(
            method: String,
            uri: String = this@RtspProtocolTest.uri,
            vararg headers: Pair<String, String>,
        ): Resp {
            cseq++
            val text = buildString {
                append("$method $uri RTSP/1.0\r\n")
                append("CSeq: $cseq\r\n")
                for ((name, value) in headers) append("$name: $value\r\n")
                append("\r\n")
            }
            socket.getOutputStream().write(text.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            return readResponse(socket)
        }

        /** SETUP with this client's advertised UDP ports; returns the parsed result. */
        fun setup(uri: String = this@RtspProtocolTest.uri): SetupResult {
            val resp = request(
                "SETUP", uri,
                "Transport" to
                    "RTP/AVP;unicast;client_port=${rtp.localPort}-${rtcp.localPort}",
            )
            assertEquals("SETUP must succeed", 200, resp.status)
            val session = resp.header("Session") ?: fail("missing Session header").let { "" }
            val transport = resp.header("Transport") ?: fail("missing Transport header").let { "" }
            val ports = Regex("""server_port=(\d+)-(\d+)""").find(transport)
                ?: fail("no server_port in: $transport").let { null }
            val ssrc = Regex("""ssrc=([0-9A-Fa-f]{8})""").find(transport)
                ?: fail("no ssrc in: $transport").let { null }
            return SetupResult(
                sessionId = session.substringBefore(';'),
                serverRtp = ports!!.groupValues[1].toInt(),
                serverRtcp = ports.groupValues[2].toInt(),
                ssrc = ssrc!!.groupValues[1],
            )
        }

        /** Receives one RTP datagram from the server. */
        fun receiveRtp(): ByteArray {
            val buf = ByteArray(2048)
            val packet = DatagramPacket(buf, buf.size)
            rtp.receive(packet)
            return buf.copyOf(packet.length)
        }

        override fun close() {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            rtp.close()
            rtcp.close()
        }
    }

    // ------------------------------------------------------------------ fixtures

    private val sps = byteArrayOf(
        0x67, 0x42, 0xC0.toByte(), 0x1E, 0xD9.toByte(), 0x00, 0x50, 0x1F,
        0xD9.toByte(), 0x68, 0x1E, 0x00, 0x84.toByte(), 0x00, 0x3D,
        0x0A, 0x04, 0x5A, 0x80.toByte(),
    )
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

    @Volatile
    private var info = RtspStreamInfo(1280, 720, 30, sps, pps)

    private lateinit var server: RtspServer
    private val uri get() = "rtsp://127.0.0.1:${server.localPort}/live"
    private val clients = mutableListOf<Client>()

    @Before
    fun setUp() {
        info = RtspStreamInfo(1280, 720, 30, sps, pps)
        server = RtspServer(port = 0) { info }
        server.start()
        assertTrue("server must bind an ephemeral port", server.localPort > 0)
    }

    @After
    fun tearDown() {
        for (client in clients) client.close()
        clients.clear()
        server.stop()
    }

    private fun newClient(): Client = Client().also { clients += it }

    /** Reads one interleaved frame (`$ <channel> <len16>` + RTP payload) from the control connection. */
    private fun readInterleaved(socket: Socket): Pair<Int, ByteArray> {
        val input = socket.getInputStream()
        val head = ByteArray(4)
        var read = 0
        while (read < 4) {
            val n = input.read(head, read, 4 - read)
            if (n < 0) throw EOFException("server closed the connection")
            read += n
        }
        assertEquals("interleaved frame marker", 0x24, head[0].toInt() and 0xFF)
        val channel = head[1].toInt() and 0xFF
        val length = ((head[2].toInt() and 0xFF) shl 8) or (head[3].toInt() and 0xFF)
        val payload = ByteArray(length)
        var got = 0
        while (got < length) {
            val n = input.read(payload, got, length - got)
            if (n < 0) throw EOFException("server closed mid-frame")
            got += n
        }
        return channel to payload
    }

    /** Reads one full RTSP response (headers + Content-Length body) from [socket]. */
    private fun readResponse(socket: Socket): Resp {
        val input = socket.getInputStream()
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) throw EOFException("server closed the connection")
            header.append(b.toChar())
        }
        val lines = header.toString().split("\r\n")
        val status = lines[0].split(' ')[1].toInt()
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            headers[line.substring(0, colon)] = line.substring(colon + 1).trim()
        }
        val contentLength = headers.entries
            .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.toInt() ?: 0
        val body = if (contentLength > 0) {
            val bytes = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(bytes, read, contentLength - read)
                if (n < 0) throw EOFException("server closed mid-body")
                read += n
            }
            String(bytes, Charsets.ISO_8859_1)
        } else {
            ""
        }
        return Resp(status, headers, body)
    }

    // ------------------------------------------------------------------ tests

    @Test
    fun `options echoes cseq and advertises the public methods`() {
        val client = newClient()
        val resp = client.request("OPTIONS", uri)
        assertEquals(200, resp.status)
        assertEquals(client.cseq.toString(), resp.header("CSeq"))
        assertEquals("CamLink", resp.header("Server"))
        val public = resp.header("Public") ?: fail("missing Public").let { "" }
        for (method in listOf("OPTIONS", "DESCRIBE", "SETUP", "PLAY", "PAUSE", "TEARDOWN", "GET_PARAMETER", "SET_PARAMETER")) {
            assertTrue("$method not advertised in: $public", public.contains(method))
        }
    }

    @Test
    fun `describe returns sdp carrying the codec parameters`() {
        val client = newClient()
        val resp = client.request("DESCRIBE", uri, "Accept" to "application/sdp")
        assertEquals(200, resp.status)
        assertEquals("application/sdp", resp.header("Content-Type"))
        assertTrue(resp.body.contains("a=rtpmap:96 H264/90000"))
        assertTrue(resp.body.contains("profile-level-id=42C01E"))
        val expectedSps = "Z0LAHtkAUB/ZaB4AhAA9CgRagA=="
        val expectedPps = "aM48gA=="
        assertTrue(resp.body.contains("sprop-parameter-sets=$expectedSps,$expectedPps"))
        assertTrue(resp.body.contains("a=framerate:30"))
        assertTrue(resp.body.contains("a=control:streamid=0"))
    }

    @Test
    fun `describe answers503 until the encoder has emitted codec config`() {
        info = RtspStreamInfo(1280, 720, 30, null, null)
        val client = newClient()
        val resp = client.request("DESCRIBE", uri)
        assertEquals(503, resp.status)
    }

    @Test
    fun `setup extracts client ports and replies with an even server port pair and ssrc`() {
        val client = newClient()
        val result = client.setup()

        assertTrue("session id must be numeric", result.sessionId.all { it.isDigit() })
        assertTrue("server RTP port must be even", result.serverRtp % 2 == 0)
        assertEquals("RTCP must be RTP+1", result.serverRtp + 1, result.serverRtcp)
        assertTrue(result.serverRtp in 5004..50998)
        assertEquals(8, result.ssrc.length)
        assertTrue(result.ssrc.all { it in '0'..'9' || it in 'A'..'F' })
        assertEquals(0, server.clientCount) // not PLAYing yet
    }

    @Test
    fun `play streams rtp packets to the advertised client ports`() {
        val client = newClient()
        val setup = client.setup()
        val play = client.request("PLAY", uri, "Session" to setup.sessionId)
        assertEquals(200, play.status)
        assertEquals(setup.sessionId, play.header("Session")?.substringBefore(';'))
        val rtpInfo = play.header("RTP-Info") ?: fail("missing RTP-Info").let { "" }
        assertTrue("RTP-Info must carry seq: $rtpInfo", rtpInfo.contains("seq="))
        assertTrue("RTP-Info must carry rtptime=0: $rtpInfo", rtpInfo.contains("rtptime=0"))
        assertTrue("RTP-Info must carry url: $rtpInfo", rtpInfo.contains("url="))
        assertEquals(1, server.clientCount)

        // Feed one access unit (SPS+PPS+IDR) through the encoder entry point.
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0x7F)
        val au = byteArrayOf(0, 0, 0, 1) + sps +
            byteArrayOf(0, 0, 0, 1) + pps +
            byteArrayOf(0, 0, 0, 1) + idr
        server.onAccessUnit(au, presentationTimeUs = 1_000_000L, isKeyFrame = true)

        val first = client.receiveRtp()
        assertEquals(96, first[1].toInt() and 0x7F) // payload type
        assertEquals(0x80, first[0].toInt() and 0xC0) // V=2
        // 1_000_000 µs → 90_000 at 90 kHz.
        val ts = ((first[4].toInt() and 0xFF) shl 24) or ((first[5].toInt() and 0xFF) shl 16) or
            ((first[6].toInt() and 0xFF) shl 8) or (first[7].toInt() and 0xFF)
        assertEquals(90_000, ts)
        // Third packet is the IDR slice with the marker bit set.
        var markerPacket = first
        var count = 1
        try {
            while (true) {
                markerPacket = client.receiveRtp()
                count++
            }
        } catch (_: SocketTimeoutException) {
            // expected: AU exhausted
        }
        assertEquals(3, count)
        assertTrue("marker must be set on the last packet", (markerPacket[1].toInt() and 0x80) != 0)
        assertArrayEquals(idr, markerPacket.copyOfRange(12, markerPacket.size))
    }

    @Test
    fun `pause stops sending and teardown releases the session`() {
        val client = newClient()
        val setup = client.setup()
        assertEquals(200, client.request("PLAY", uri, "Session" to setup.sessionId).status)

        val au = byteArrayOf(0, 0, 0, 1, 0x65, 0x01, 0x02, 0x03)
        server.onAccessUnit(au, 0, true)
        client.receiveRtp() // sanity: data flows while PLAYing

        assertEquals(200, client.request("PAUSE", uri, "Session" to setup.sessionId).status)
        assertEquals(0, server.clientCount)
        server.onAccessUnit(au, 33_333, false)
        try {
            client.receiveRtp()
            fail("no RTP must be sent while PAUSED")
        } catch (_: SocketTimeoutException) {
            // expected
        }

        // PLAY again after PAUSE is legal (READY → PLAYING).
        assertEquals(200, client.request("PLAY", uri, "Session" to setup.sessionId).status)
        assertEquals(1, server.clientCount)

        assertEquals(200, client.request("TEARDOWN", uri, "Session" to setup.sessionId).status)
        assertEquals(0, server.clientCount)
        // The session is gone: another PLAY must fail with 454 Session Not Found.
        assertEquals(454, client.request("PLAY", uri, "Session" to setup.sessionId).status)
    }

    @Test
    fun `state errors unknown methods and malformed requests use the contract status codes`() {
        val client = newClient()
        val setup = client.setup()

        // PAUSE before PLAY → session in READY → 455.
        assertEquals(455, client.request("PAUSE", uri, "Session" to setup.sessionId).status)
        // Second SETUP on the same connection → 455.
        assertEquals(
            455,
            client.request(
                "SETUP", uri,
                "Transport" to "RTP/AVP;unicast;client_port=5000-5001",
            ).status,
        )
        // Unknown method → 405.
        assertEquals(405, client.request("RECORD", uri).status)
        // Session-scoped method without a Session header → 400.
        assertEquals(400, client.request("PLAY", uri).status)
        // Unknown session → 454.
        assertEquals(454, client.request("PLAY", uri, "Session" to "123456789").status)

        // Malformed request line → 400.
        client.cseq++
        client.socket.getOutputStream().write("NOT-A-REQUEST\r\n\r\n".toByteArray())
        client.socket.getOutputStream().flush()
        assertEquals(400, readResponse(client.socket).status)

        // Valid request line but missing CSeq → 400.
        client.socket.getOutputStream().write("OPTIONS $uri RTSP/1.0\r\n\r\n".toByteArray())
        client.socket.getOutputStream().flush()
        assertEquals(400, readResponse(client.socket).status)
    }

    @Test
    fun `get parameter acts as a session keepalive`() {
        val client = newClient()
        val setup = client.setup()
        val resp = client.request("GET_PARAMETER", uri, "Session" to setup.sessionId)
        assertEquals(200, resp.status)
        assertEquals(setup.sessionId, resp.header("Session"))
        val set = client.request(
            "SET_PARAMETER", uri,
            "Session" to setup.sessionId,
            "Content-Type" to "text/parameters",
        )
        assertEquals(200, set.status)
        assertEquals(setup.sessionId, set.header("Session"))
    }

    @Test
    fun `requests split across tcp reads are reassembled`() {
        val client = newClient()
        client.cseq++
        val text = "OPTIONS $uri RTSP/1.0\r\nCSeq: ${client.cseq}\r\n\r\n"
        val out = client.socket.getOutputStream()
        // Send the request in two chunks with a pause in between.
        out.write(text.substring(0, 10).toByteArray())
        out.flush()
        Thread.sleep(30)
        out.write(text.substring(10).toByteArray())
        out.flush()
        val resp = readResponse(client.socket)
        assertEquals(200, resp.status)
        assertEquals(client.cseq.toString(), resp.header("CSeq"))
    }

    @Test
    fun `two simultaneous clients get distinct sessions ports and ssrcs`() {
        val a = newClient()
        val b = newClient()
        val setupA = a.setup()
        val setupB = b.setup()

        assertNotEquals(setupA.sessionId, setupB.sessionId)
        assertNotEquals(setupA.serverRtp, setupB.serverRtp)
        assertNotEquals(setupA.ssrc, setupB.ssrc)

        assertEquals(200, a.request("PLAY", uri, "Session" to setupA.sessionId).status)
        assertEquals(200, b.request("PLAY", uri, "Session" to setupB.sessionId).status)
        assertEquals(2, server.clientCount)

        // Each client only receives on its own port.
        val au = byteArrayOf(0, 0, 0, 1, 0x65, 0x42)
        server.onAccessUnit(au, 0, true)
        val packetA = a.receiveRtp()
        val packetB = b.receiveRtp()
        assertEquals(96, packetA[1].toInt() and 0x7F)
        assertEquals(96, packetB[1].toInt() and 0x7F)
        assertNotEquals(
            String(packetA, 8, 4, Charsets.ISO_8859_1),
            String(packetB, 8, 4, Charsets.ISO_8859_1),
        ) // different SSRCs

        assertEquals(200, a.request("TEARDOWN", uri, "Session" to setupA.sessionId).status)
        assertEquals(1, server.clientCount)
    }

    @Test
    fun `tcp interleaved transport streams rtp over the control connection`() {
        val client = newClient()
        val setup = client.request(
            "SETUP", uri,
            "Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1",
        )
        assertEquals(200, setup.status)
        val transport = setup.header("Transport") ?: fail("missing Transport header").let { "" }
        assertTrue("echo must stay interleaved: $transport", transport.contains("interleaved=0-1"))
        val sessionId = (setup.header("Session") ?: fail("missing Session header").let { "" })
            .substringBefore(';')
        assertEquals(0, server.clientCount) // not PLAYing yet

        val play = client.request("PLAY", uri, "Session" to sessionId)
        assertEquals(200, play.status)
        val rtpInfo = play.header("RTP-Info") ?: fail("missing RTP-Info").let { "" }
        assertTrue("RTP-Info must carry seq: $rtpInfo", rtpInfo.contains("seq="))
        assertEquals(1, server.clientCount)

        // Feed one access unit (SPS+PPS+IDR): three NALs → three interleaved frames.
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0x7F)
        val au = byteArrayOf(0, 0, 0, 1) + sps +
            byteArrayOf(0, 0, 0, 1) + pps +
            byteArrayOf(0, 0, 0, 1) + idr
        server.onAccessUnit(au, presentationTimeUs = 1_000_000L, isKeyFrame = true)

        val (firstChannel, first) = readInterleaved(client.socket)
        assertEquals("RTP must ride channel0", 0, firstChannel)
        assertEquals(96, first[1].toInt() and 0x7F) // payload type
        assertEquals(0x80, first[0].toInt() and 0xC0) // V=2
        //1_000_000 µs →90_000 at90 kHz.
        val ts = ((first[4].toInt() and 0xFF) shl 24) or ((first[5].toInt() and 0xFF) shl 16) or
            ((first[6].toInt() and 0xFF) shl 8) or (first[7].toInt() and 0xFF)
        assertEquals(90_000, ts)

        var last = first
        var count = 1
        try {
            while (true) {
                val (channel, payload) = readInterleaved(client.socket)
                assertEquals("every frame rides channel0", 0, channel)
                last = payload
                count++
            }
        } catch (_: SocketTimeoutException) {
            // expected: AU exhausted
        }
        assertEquals(3, count)
        assertTrue("marker must be set on the last packet", (last[1].toInt() and 0x80) != 0)
        assertArrayEquals(idr, last.copyOfRange(12, last.size))
    }

    @Test
    fun `tcp transport without interleaved defaults to channel0 and unusable transports get461`() {
        val client = newClient()
        val setup = client.request("SETUP", uri, "Transport" to "RTP/AVP/TCP;unicast")
        assertEquals(200, setup.status)
        val transport = setup.header("Transport") ?: fail("missing Transport header").let { "" }
        assertTrue("default channels are0-1: $transport", transport.contains("interleaved=0-1"))

        // No client_port and no TCP → nothing we can serve (was400, RFC says461).
        val bad = newClient()
        assertEquals(461, bad.request("SETUP", uri, "Transport" to "RTP/AVP;unicast").status)
        assertEquals(461, bad.request("SETUP", uri).status) // Transport header missing entirely
    }
}
