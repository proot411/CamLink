package com.camlink.app.server

import android.util.Log
import com.camlink.app.model.AppSettings
import com.camlink.app.model.StreamState
import com.camlink.app.model.isValidIPv4
import com.camlink.app.model.isValidPort
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Applied by HttpServer's /api/control to the live pipeline.
 * Implemented by StreamService; every method is safe to call from an
 * HTTP worker thread.
 */
interface ControlHandler {
    fun setBitrateKbps(kbps: Int)

    /** Rebuilds the encoder stage at the new canvas size (preview keeps running). */
    fun setResolution(width: Int, height: Int)

    fun requestKeyFrame()
    fun setUdpDestination(ip: String, port: Int)

    /** Live MJPEG preview quality (JPEG 30..100). Applied immediately. */
    fun setMjpegQuality(quality: Int)

    /** Sets the dashboard MJPEG preview size and rebuilds the JPEG stage. */
    fun setMjpegResolution(width: Int, height: Int)

    /** Starts MP4 recording. Returns false when already recording or no stream. */
    fun startRecording(): Boolean

    /** Stops MP4 recording and finalizes the file. False when not recording. */
    fun stopRecording(): Boolean

    /** Saves a still JPEG of the current preview frame. False when no frame yet. */
    fun takeSnapshot(): Boolean

    /** Starts encoder + UDP/RTSP outputs while the UVC preview runs. */
    fun startStream(): Boolean

    /** Stops encoder + outputs; the preview keeps running. */
    fun stopStream(): Boolean
}

/**
 * A small, dependency-free HTTP/1.1 server implemented directly on top of
 * ServerSocket. It intentionally does not pull in a third-party HTTP
 * framework: the surface area needed here (a handful of fixed routes, one
 * multipart streaming endpoint) is small enough to implement directly and
 * keeps the whole HTTP+MJPEG path auditable in one file.
 */
class HttpServer(
    private val port: Int,
    private val appSettings: AppSettings,
    private val controlHandler: ControlHandler
) {
    companion object {
        private const val TAG = "HttpServer"
        private const val BOUNDARY = "frame"
    }

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val clientExecutor = Executors.newCachedThreadPool()
    private var acceptThread: Thread? = null

    // Each connected /mjpeg/live client gets its own bounded queue; pushMjpegFrame()
    // fans the latest JPEG out to all of them without blocking the capture thread.
    private val mjpegClients = CopyOnWriteArrayList<LinkedBlockingQueue<ByteArray>>()

    fun start() {
        if (running.get()) return
        running.set(true)
        serverSocket = ServerSocket(port)
        acceptThread = Thread({ acceptLoop() }, "CamLink-HttpAccept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "HTTP server listening on port $port")
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        mjpegClients.clear()
        clientExecutor.shutdownNow()
    }

    /** Called by the pipeline whenever a new dashboard JPEG frame is ready. */
    fun pushMjpegFrame(jpeg: ByteArray) {
        for (queue in mjpegClients) {
            if (!queue.offer(jpeg)) {
                queue.poll()
                queue.offer(jpeg)
            }
        }
    }

    /** True while at least one browser is watching /mjpeg/live. */
    val hasMjpegClients: Boolean
        get() = mjpegClients.isNotEmpty()

    private fun acceptLoop() {
        val server = serverSocket ?: return
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                if (running.get()) Log.w(TAG, "accept() failed: ${e.message}")
                break
            }
            clientExecutor.submit { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            // Drain remaining request headers (we don't need them, but must
            // read them off the socket before responding on keep-alive-less
            // connections).
            var line: String?
            var contentLength = 0
            while (true) {
                line = reader.readLine()
                if (line.isNullOrEmpty()) break
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            var body = ""
            if (contentLength > 0) {
                val buf = CharArray(contentLength)
                reader.read(buf, 0, contentLength)
                body = String(buf)
            }

            val out = BufferedOutputStream(socket.getOutputStream())
            routeRequest(method, path, body, out, socket)
        } catch (e: Exception) {
            Log.w(TAG, "Client handling error: ${e.message}")
        } finally {
            // /mjpeg/live intentionally keeps the socket open until the
            // client disconnects; everything else closes immediately after
            // responding.
        }
    }

    private fun routeRequest(method: String, rawPath: String, body: String, out: OutputStream, socket: Socket) {
        val path = rawPath.substringBefore("?")
        when {
            path == "/" && method == "GET" -> {
                val html = DashboardHtml.render(port)
                writeHttpResponse(out, 200, "text/html; charset=utf-8", html.toByteArray())
                out.flush()
                socket.close()
            }
            path == "/mjpeg/live" && method == "GET" -> {
                serveMjpegStream(out, socket)
            }
            path == "/api/status" && method == "GET" -> {
                val json = buildStatusJson()
                writeHttpResponse(out, 200, "application/json", json.toByteArray())
                out.flush()
                socket.close()
            }
            path == "/api/control" && (method == "GET" || method == "POST") -> {
                val json = handleControl(rawPath, body, method)
                writeHttpResponse(out, 200, "application/json", json.toByteArray())
                out.flush()
                socket.close()
            }
            else -> {
                val msg = "{\"error\":\"not found\"}"
                writeHttpResponse(out, 404, "application/json", msg.toByteArray())
                out.flush()
                socket.close()
            }
        }
    }

    private fun serveMjpegStream(out: OutputStream, socket: Socket) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
            "Cache-Control: no-cache, private\r\n" +
            "Pragma: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.flush()

        val queue = LinkedBlockingQueue<ByteArray>(4)
        mjpegClients.add(queue)
        try {
            while (running.get() && !socket.isClosed) {
                val frame = queue.poll(2, java.util.concurrent.TimeUnit.SECONDS) ?: continue
                val partHeader = "--$BOUNDARY\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: ${frame.size}\r\n\r\n"
                out.write(partHeader.toByteArray())
                out.write(frame)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } catch (e: Exception) {
            // Client disconnected; this is the normal way an MJPEG stream ends.
        } finally {
            mjpegClients.remove(queue)
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun buildStatusJson(): String {
        val s = StreamState.stats.value
        val json = JSONObject()
        json.put("streaming", s.streaming)
        json.put("previewing", s.previewing)
        // JSONObject.put(key, null) REMOVES the key — use the sentinel so
        // "unknown signal" serializes as JSON null instead of vanishing.
        json.put("hdmi_signal", s.hdmiSignal ?: JSONObject.NULL)
        json.put(
            "placeholder",
            when (s.placeholder) {
                com.camlink.app.model.PlaceholderKind.DEVICE_LOST -> "device_lost"
                com.camlink.app.model.PlaceholderKind.NO_SIGNAL -> "no_signal"
                null -> JSONObject.NULL
            }
        )
        json.put("device_connected", s.deviceConnected)
        json.put("encoder_status", s.encoderStatus.name)
        json.put("device_name", s.deviceName)
        json.put("device_id", s.deviceId)
        json.put("format", s.format)
        json.put("transfer", s.transfer)
        json.put("resolution", s.resolution)
        json.put("target_fps", s.targetFps)
        json.put("measured_fps", s.measuredFps)
        json.put("bitrate_kbps", s.bitrateKbps)
        json.put("total_encoded_frames", s.totalEncodedFrames)
        json.put("dropped_frames", s.droppedFrames)
        json.put("udp_destination_ip", s.udpDestinationIp)
        json.put("udp_destination_port", s.udpDestinationPort)
        json.put("udp_packets_sent", s.udpPacketsSent)
        json.put("udp_send_errors", s.udpSendErrors)
        json.put("rtsp_up", s.rtspUp)
        json.put("rtsp_port", s.rtspPort)
        json.put("rtsp_clients", s.rtspClients)
        json.put("http_port", s.httpPort)
        json.put("http_server_up", s.httpServerUp)
        json.put("mjpeg_quality", s.mjpegQuality)
        json.put("mjpeg_resolution", s.mjpegResolution)
        json.put("recording", s.recording)
        json.put("record_seconds", s.recordSeconds)
        json.put("battery_percent", s.batteryPercent)
        json.put("phone_ip", s.phoneIpAddress)
        json.put("last_error", s.lastError)
        return json.toString()
    }

    private fun handleControl(rawPath: String, body: String, method: String): String {
        val query = if (method == "GET" && rawPath.contains("?")) rawPath.substringAfter("?") else body
        val params = parseParams(query)
        val action = params["action"] ?: return errorJson("missing 'action' parameter")

        return try {
            when (action) {
                "bitrate" -> {
                    val kbps = params["value"]?.toIntOrNull()
                        ?: return errorJson("bitrate requires numeric 'value' (kbps)")
                    if (kbps < AppSettings.MIN_BITRATE_KBPS || kbps > AppSettings.MAX_BITRATE_KBPS) {
                        return errorJson("bitrate must be between ${AppSettings.MIN_BITRATE_KBPS} and ${AppSettings.MAX_BITRATE_KBPS} kbps")
                    }
                    controlHandler.setBitrateKbps(kbps)
                    runBlocking { appSettings.update(bitrateKbps = kbps) }
                    okJson()
                }
                "resolution" -> {
                    val value = params["value"] ?: return errorJson("resolution requires 'value' as WIDTHxHEIGHT")
                    val dims = value.split("x", "X")
                    if (dims.size != 2) return errorJson("resolution must look like 1280x720")
                    val w = dims[0].toIntOrNull()
                    val h = dims[1].toIntOrNull()
                    if (w == null || h == null) return errorJson("resolution must look like 1280x720")
                    controlHandler.setResolution(w, h)
                    okJson()
                }
                "keyframe" -> {
                    controlHandler.requestKeyFrame()
                    okJson()
                }
                "udp_destination" -> {
                    val ip = params["ip"] ?: return errorJson("udp_destination requires 'ip'")
                    val portValue = params["port"]?.toIntOrNull()
                        ?: return errorJson("udp_destination requires numeric 'port'")
                    if (!isValidIPv4(ip)) return errorJson("invalid IPv4 address")
                    if (!isValidPort(portValue)) return errorJson("invalid port")
                    controlHandler.setUdpDestination(ip, portValue)
                    runBlocking { appSettings.update(destinationIp = ip, destinationPort = portValue) }
                    okJson()
                }
                "mjpeg_quality" -> {
                    val quality = params["value"]?.toIntOrNull()
                        ?: return errorJson("mjpeg_quality requires numeric 'value' (30..100)")
                    if (quality < AppSettings.MIN_MJPEG_QUALITY || quality > AppSettings.MAX_MJPEG_QUALITY) {
                        return errorJson(
                            "mjpeg_quality must be between ${AppSettings.MIN_MJPEG_QUALITY} and ${AppSettings.MAX_MJPEG_QUALITY}"
                        )
                    }
                    controlHandler.setMjpegQuality(quality)
                    runBlocking { appSettings.update(mjpegQuality = quality) }
                    okJson()
                }
                "mjpeg_resolution" -> {
                    val value = params["value"] ?: return errorJson("mjpeg_resolution requires 'value' as WIDTHxHEIGHT")
                    val dims = value.split("x", "X")
                    if (dims.size != 2) return errorJson("mjpeg_resolution must look like 640x360")
                    val w = dims[0].toIntOrNull()
                    val h = dims[1].toIntOrNull()
                    if (w == null || h == null) return errorJson("mjpeg_resolution must look like 640x360")
                    controlHandler.setMjpegResolution(w, h)
                    okJson()
                }
                "record" -> {
                    val start = parseBool(params["value"])
                    val applied = if (start) controlHandler.startRecording() else controlHandler.stopRecording()
                    if (applied) okJson()
                    else errorJson(if (start) "recording could not start (no active stream)" else "not recording")
                }
                "snapshot" -> {
                    if (controlHandler.takeSnapshot()) okJson()
                    else errorJson("no preview frame available yet")
                }
                "start" -> {
                    if (controlHandler.startStream()) okJson()
                    else errorJson("stream could not start (is a USB device connected?)")
                }
                "stop" -> {
                    controlHandler.stopStream()
                    okJson()
                }
                else -> errorJson("unknown action '$action'")
            }
        } catch (e: Exception) {
            errorJson("control action failed: ${e.message}")
        }
    }

    private fun parseParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf("=")
            if (idx < 0) return@mapNotNull null
            val key = java.net.URLDecoder.decode(pair.substring(0, idx), "UTF-8")
            val value = java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            key to value
        }.toMap()
    }

    private fun parseBool(value: String?): Boolean =
        value != null && (value == "1" || value.equals("true", true) || value.equals("on", true))

    private fun okJson() = "{\"ok\":true}"
    private fun errorJson(message: String) = JSONObject().put("ok", false).put("error", message).toString()

    private fun writeHttpResponse(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val statusText = if (status == 200) "OK" else if (status == 404) "Not Found" else "Error"
        val header = "HTTP/1.1 $status $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.write(body)
    }
}
