package com.camlink.app.stream.rtsp

/**
 * A single parsed RTSP request (RFC 2326 §1.2: a request line, headers, blank line,
 * optional body).
 */
internal class RtspRequest(
    val method: String,
    val uri: String,
    /** Version string, e.g. `RTSP/1.0`. Kept for diagnostics only. */
    val version: String,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    /** Case-insensitive header lookup; RTSP header names are case-insensitive (RFC 2326 §9.2). */
    fun header(name: String): String? = headers[name.lowercase()]

    companion object {
        /**
         * Attempts to parse one request from [buffer].
         *
         * @return the request plus the number of bytes consumed, or `null` when more data
         *   is needed (header terminator not seen yet, or body shorter than Content-Length).
         * @throws IllegalArgumentException when the buffered bytes cannot form a valid
         *   request (malformed request line); callers translate that to `400`.
         */
        fun parse(buffer: ByteArray, length: Int): Pair<RtspRequest, Int>? {
            // Find the blank line that ends the header section (\r\n\r\n).
            var headerEnd = -1
            run {
                var i = 0
                while (i + 3 < length) {
                    if (buffer[i] == '\r'.code.toByte() && buffer[i + 1] == '\n'.code.toByte() &&
                        buffer[i + 2] == '\r'.code.toByte() && buffer[i + 3] == '\n'.code.toByte()
                    ) {
                        headerEnd = i + 4
                        break
                    }
                    i++
                }
            }
            if (headerEnd < 0) return null // keep buffering until \r\n\r\n arrives

            val headerText = String(buffer, 0, headerEnd, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.first()
            val parts = requestLine.split(' ')
            if (parts.size != 3 || !parts[2].startsWith("RTSP/")) {
                throw IllegalArgumentException("malformed request line: $requestLine")
            }
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (line.isEmpty()) continue
                val colon = line.indexOf(':')
                if (colon <= 0) throw IllegalArgumentException("malformed header: $line")
                // Header values may be folded; we only need the first line for CamLink's subset.
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength < 0) throw IllegalArgumentException("negative Content-Length")
            if (length < headerEnd + contentLength) return null // body not fully received yet

            val body = if (contentLength > 0) {
                buffer.copyOfRange(headerEnd, headerEnd + contentLength)
            } else {
                ByteArray(0)
            }
            return RtspRequest(parts[0].uppercase(), parts[1], parts[2], headers, body) to
                (headerEnd + contentLength)
        }
    }
}

/** Builds a complete RTSP response, echoing the request's `CSeq` and adding `Server: CamLink`. */
internal fun rtspResponse(
    cSeq: String?,
    code: Int,
    reason: String,
    vararg headers: Pair<String, String>,
    body: String? = null,
): ByteArray {
    val text = buildString {
        append("RTSP/1.0 $code $reason\r\n")
        append("CSeq: ${cSeq ?: "0"}\r\n")
        append("Server: CamLink\r\n")
        for ((name, value) in headers) append("$name: $value\r\n")
        if (body != null) {
            append("Content-Length: ${body.toByteArray(Charsets.ISO_8859_1).size}\r\n")
        }
        append("\r\n")
        if (body != null) append(body)
    }
    return text.toByteArray(Charsets.ISO_8859_1)
}
