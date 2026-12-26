package com.camlink.app.stream.rtsp

import kotlin.random.Random

/**
 * Packages one Annex-B access unit into RTP packets (RFC 6184, payload type 96).
 *
 * One instance holds the per-session sequence-number state; the server creates one
 * packetizer per client session. Instances are NOT thread-safe — the server serializes
 * calls per session.
 *
 * Pure JVM: no Android dependencies.
 */
class RtpPacketizer(
    /** The32-bit SSRC placed in every packet header. */
    val ssrc: Int,
    /** First sequence number; defaults to a random value as recommended by RFC 3550 §5.1. */
    initialSequence: Int = Random.nextInt(0, 1 shl 16),
) {
    /** Next sequence number to be used (0..65535, wraps). */
    var sequence: Int = initialSequence and 0xFFFF
        private set

    /**
     * Converts a presentation timestamp in microseconds to a 90 kHz RTP timestamp
     * (`presentationTimeUs * 9 / 100`), truncated to 32 bits.
     */
    fun rtpTimestamp(presentationTimeUs: Long): Int =
        ((presentationTimeUs * 9 / 100) and 0xFFFF_FFFFL).toInt()

    /**
     * Splits a full access unit into RTP packets.
     *
     * @param annexB access unit with `00 00 01` / `00 00 00 01` start codes.
     * @param presentationTimeUs encoder PTS; all packets of the AU share its 90 kHz timestamp.
     * @return the packets in send order; the marker bit is set only on the last one.
     */
    fun packetize(annexB: ByteArray, presentationTimeUs: Long): List<ByteArray> {
        val timestamp = rtpTimestamp(presentationTimeUs)
        val nals = splitAnnexB(annexB)
        if (nals.isEmpty()) return emptyList()

        val packets = ArrayList<ByteArray>(4)
        for (nal in nals) {
            // RFC 6184 §5.6: NALs up to the packet size limit go out as single NAL units.
            if (nal.size <= MAX_SINGLE_NAL) {
                packets += buildPacket(marker = false, timestamp = timestamp, payload = nal)
            } else {
                // §5.8: larger NALs are fragmented with FU-A.
                packets += fragmentFuA(nal, timestamp)
            }
        }
        // Marker marks the last packet of an access unit (frame), RFC 6184 §5.1.
        val last = packets.last()
        packets[packets.size - 1] = setMarker(last)
        return packets
    }

    /** Builds a single-NAL RTP packet:12-byte header followed by the raw NAL bytes. */
    private fun buildPacket(marker: Boolean, timestamp: Int, payload: ByteArray): ByteArray {
        val packet = ByteArray(RTP_HEADER_SIZE + payload.size)
        writeHeader(packet, marker, timestamp)
        payload.copyInto(packet, RTP_HEADER_SIZE)
        bumpSequence()
        return packet
    }

    /** Splits [nal] (header byte included) into FU-A packets of at most [MAX_SINGLE_NAL] payload bytes. */
    private fun fragmentFuA(nal: ByteArray, timestamp: Int): List<ByteArray> {
        require(nal.size > MAX_SINGLE_NAL) { "NAL too small to fragment" }
        val nalHeader = nal[0].toInt() and 0xFF
        // FU indicator reuses the NAL's F/Type bits with type 28 (FU-A), RFC 6184 §5.8.
        val fuIndicator = ((nalHeader and 0xE0) or 28).toByte()
        // Fragment payload = NAL without its1-byte header.
        val body = nal.copyOfRange(1, nal.size)
        val chunks = (body.size + MAX_SINGLE_NAL - 1) / MAX_SINGLE_NAL

        val packets = ArrayList<ByteArray>(chunks)
        var offset = 0
        var index = 0
        while (offset < body.size) {
            val len = minOf(MAX_SINGLE_NAL, body.size - offset)
            val first = index == 0
            val last = offset + len >= body.size
            // FU header: S (start) | E (end) | R=0 | original NAL type (5 bits).
            val fuHeader = ((if (first) 0x80 else 0) or
                (if (last) 0x40 else 0) or
                (nalHeader and 0x1F)).toByte()

            val payload = ByteArray(2 + len)
            payload[0] = fuIndicator
            payload[1] = fuHeader
            body.copyInto(payload, 2, offset, offset + len)

            packets += buildPacket(marker = false, timestamp = timestamp, payload = payload)
            offset += len
            index++
        }
        return packets
    }

    /** Writes the12-byte RTP header (V=2, PT=96, current sequence) into [dst]. */
    private fun writeHeader(dst: ByteArray, marker: Boolean, timestamp: Int) {
        dst[0] = 0x80.toByte() // V=2, P=0, X=0, CC=0
        dst[1] = ((if (marker) 0x80 else 0) or PAYLOAD_TYPE).toByte()
        dst[2] = ((sequence shr 8) and 0xFF).toByte()
        dst[3] = (sequence and 0xFF).toByte()
        dst[4] = ((timestamp ushr 24) and 0xFF).toByte()
        dst[5] = ((timestamp ushr 16) and 0xFF).toByte()
        dst[6] = ((timestamp ushr 8) and 0xFF).toByte()
        dst[7] = (timestamp and 0xFF).toByte()
        dst[8] = ((ssrc ushr 24) and 0xFF).toByte()
        dst[9] = ((ssrc ushr 16) and 0xFF).toByte()
        dst[10] = ((ssrc ushr 8) and 0xFF).toByte()
        dst[11] = (ssrc and 0xFF).toByte()
    }

    private fun bumpSequence() {
        sequence = (sequence + 1) and 0xFFFF
    }

    companion object {
        /** RTP header length in bytes. */
        const val RTP_HEADER_SIZE = 12

        /** Maximum RTP payload for a single NAL unit packet / FU-A fragment chunk. */
        const val MAX_SINGLE_NAL = 1200

        /** H264 static payload type used by CamLink. */
        const val PAYLOAD_TYPE = 96

        /** FU-A NAL type (RFC 6184 §5.8). */
        const val NAL_TYPE_FU_A = 28

        /**
         * Splits an Annex-B buffer into raw NAL units (start codes stripped,
         * `00 00 01` and `00 00 00 01` both recognized). Empty NALs are dropped.
         */
        fun splitAnnexB(annexB: ByteArray): List<ByteArray> {
            val nals = ArrayList<ByteArray>(4)
            var i = 0
            val n = annexB.size
            var start = -1
            while (i + 2 < n) {
                val isStartCode = annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                    (annexB[i + 2] == 1.toByte() ||
                        (annexB[i + 2] == 0.toByte() && i + 3 < n && annexB[i + 3] == 1.toByte()))
                if (isStartCode) {
                    if (start in 0 until i && i > start) {
                        val nal = annexB.copyOfRange(start, i)
                        if (nal.isNotEmpty()) nals += nal
                    }
                    // Skip the start code:3 or4 bytes.
                    i += if (annexB[i + 2] == 1.toByte()) 3 else 4
                    start = i
                } else {
                    i++
                }
            }
            if (start in 0 until n) {
                val nal = annexB.copyOfRange(start, n)
                if (nal.isNotEmpty()) nals += nal
            }
            return nals
        }

        /** Sets (or clears) the marker bit on a complete RTP packet, returning a new array. */
        fun setMarker(packet: ByteArray): ByteArray {
            val out = packet.copyOf()
            out[1] = (out[1].toInt() or 0x80).toByte()
            return out
        }
    }
}
