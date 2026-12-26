package com.camlink.app.stream.rtsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Validates RFC 6184 packetization: headers, fragmentation, sequence and marker rules. */
class RtpPacketizerTest {

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        for (nal in nals) {
            out.addAll(listOf(0, 0, 0, 1).map { it.toByte() })
            out.addAll(nal.toList())
        }
        return out.toByteArray()
    }

    private fun nal(type: Int, size: Int): ByteArray =
        ByteArray(size) { i -> if (i == 0) (0x60 or type).toByte() else (i and 0xFF).toByte() }

    private fun rtpTimestampOf(packet: ByteArray): Int =
        ((packet[4].toInt() and 0xFF) shl 24) or
            ((packet[5].toInt() and 0xFF) shl 16) or
            ((packet[6].toInt() and 0xFF) shl 8) or
            (packet[7].toInt() and 0xFF)

    private fun seqOf(packet: ByteArray): Int =
        ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)

    private fun ssrcOf(packet: ByteArray): Int =
        ((packet[8].toInt() and 0xFF) shl 24) or
            ((packet[9].toInt() and 0xFF) shl 16) or
            ((packet[10].toInt() and 0xFF) shl 8) or
            (packet[11].toInt() and 0xFF)

    @Test
    fun `single nal unit packet has exact header bytes and marker set`() {
        val slice = nal(type = 5, size = 6) // IDR slice, tiny
        val packets = RtpPacketizer(ssrc = 0x12345678, initialSequence = 100)
            .packetize(annexB(slice), presentationTimeUs = 0)

        assertEquals(1, packets.size)
        val p = packets[0]
        assertEquals(0x80, p[0].toInt() and 0xFF) // V=2, P=0, X=0, CC=0
        assertEquals(0xE0 or 96, p[1].toInt() and 0xFF) // M=1, PT=96
        assertEquals(100, seqOf(p))
        assertEquals(0, rtpTimestampOf(p))
        assertEquals(0x12345678, ssrcOf(p))
        assertArrayEquals(slice, p.copyOfRange(RtpPacketizer.RTP_HEADER_SIZE, p.size))
    }

    @Test
    fun `multi nal access unit keeps sequence contiguous and marks only the last packet`() {
        val sps = nal(type = 7, size = 8)
        val pps = nal(type = 8, size = 4)
        val idr = nal(type = 5, size = 100)
        val packets = RtpPacketizer(ssrc = 1, initialSequence = 0)
            .packetize(annexB(sps, pps, idr), presentationTimeUs = 0)

        assertEquals(3, packets.size)
        // Sequence continuity across all packets of the AU.
        assertEquals(listOf(0, 1, 2), packets.map { seqOf(it) })
        // Marker only on the last packet.
        assertFalse((packets[0][1].toInt() and 0x80) != 0)
        assertFalse((packets[1][1].toInt() and 0x80) != 0)
        assertTrue((packets[2][1].toInt() and 0x80) != 0)
        // Payloads survive in order (start codes stripped).
        assertArrayEquals(sps, packets[0].copyOfRange(12, packets[0].size))
        assertArrayEquals(pps, packets[1].copyOfRange(12, packets[1].size))
        assertArrayEquals(idr, packets[2].copyOfRange(12, packets[2].size))
    }

    @Test
    fun `nal of exactly max size goes out as a single nal unit packet`() {
        val big = nal(type = 1, size = RtpPacketizer.MAX_SINGLE_NAL)
        val packets = RtpPacketizer(ssrc = 2, initialSequence = 7)
            .packetize(annexB(big), presentationTimeUs = 0)

        assertEquals(1, packets.size)
        val p = packets[0]
        assertEquals(RtpPacketizer.RTP_HEADER_SIZE + RtpPacketizer.MAX_SINGLE_NAL, p.size)
        assertEquals(0xE0 or 96, p[1].toInt() and 0xFF) // single packet AU → marker
        assertArrayEquals(big, p.copyOfRange(12, p.size))
    }

    @Test
    fun `nal one byte over max is fragmented into a single start and end fu`() {
        val big = nal(type = 1, size = RtpPacketizer.MAX_SINGLE_NAL + 1) // 1201
        val packets = RtpPacketizer(ssrc = 3, initialSequence = 0)
            .packetize(annexB(big), presentationTimeUs = 0)

        assertEquals(1, packets.size)
        val p = packets[0]
        val payloadSize = p.size - RtpPacketizer.RTP_HEADER_SIZE
        // FU indicator (type 28) + FU header +1200-byte body.
        assertEquals(2 + RtpPacketizer.MAX_SINGLE_NAL, payloadSize)
        assertEquals(0x80, p[0].toInt() and 0xFF)
        assertEquals(0xE0 or 96, p[1].toInt() and 0xFF) // last packet of the AU → marker
        val fuIndicator = p[12].toInt() and 0xFF
        assertEquals((big[0].toInt() and 0xE0) or RtpPacketizer.NAL_TYPE_FU_A, fuIndicator)
        val fuHeader = p[13].toInt() and 0xFF
        assertEquals(0x80 or 0x40 or (big[0].toInt() and 0x1F), fuHeader) // S=1, E=1
        // First body byte after the NAL header must be the fragment content.
        assertEquals(big[1], p[14])
    }

    @Test
    fun `nal of 2400 splits into two fu-a fragments with correct s e flags and sizes`() {
        val big = nal(type = 5, size = 2400)
        val packets = RtpPacketizer(ssrc = 4, initialSequence = 10)
            .packetize(annexB(big), presentationTimeUs = 0)

        assertEquals(2, packets.size)
        assertEquals(listOf(10, 11), packets.map { seqOf(it) })

        val first = packets[0]
        val second = packets[1]
        // Chunk sizes: body = 2399 → 1200 + 1199 (plus2 FU bytes each).
        assertEquals(12 + 2 + 1200, first.size)
        assertEquals(12 + 2 + 1199, second.size)

        // First: S=1, E=0; second: S=0, E=1; both carry the original NAL type.
        val nalType = big[0].toInt() and 0x1F
        assertEquals(0x80 or nalType, first[13].toInt() and 0xFF)
        assertEquals(0x40 or nalType, second[13].toInt() and 0xFF)
        // FU indicator keeps F/Type bits of the original NAL with type 28.
        assertEquals((big[0].toInt() and 0xE0) or 28, first[12].toInt() and 0xFF)
        assertEquals((big[0].toInt() and 0xE0) or 28, second[12].toInt() and 0xFF)
        // Marker only on the final fragment.
        assertFalse((first[1].toInt() and 0x80) != 0)
        assertTrue((second[1].toInt() and 0x80) != 0)
        // Fragment bodies are contiguous slices of the original NAL body.
        assertArrayEquals(
            big.copyOfRange(1, 1 + 1200),
            first.copyOfRange(14, first.size),
        )
        assertArrayEquals(
            big.copyOfRange(1 + 1200, 2400),
            second.copyOfRange(14, second.size),
        )
    }

    @Test
    fun `sequence numbers wrap and continue across access units`() {
        val p = RtpPacketizer(ssrc = 5, initialSequence = 65534)
        val au = annexB(nal(type = 1, size = 10))
        val firstAu = p.packetize(au, presentationTimeUs = 0) // seq 65534
        val secondAu = p.packetize(au, presentationTimeUs = 33333) // seq 65535
        val thirdAu = p.packetize(au, presentationTimeUs = 66666) // seq 0 (wraps)

        assertEquals(65534, seqOf(firstAu[0]))
        assertEquals(65535, seqOf(secondAu[0]))
        assertEquals(0, seqOf(thirdAu[0]))
        // Packetizer exposes the next sequence number to be used.
        assertEquals(1, p.sequence)
    }

    @Test
    fun `timestamp converts microseconds to90khz and is shared by the whole au`() {
        val p = RtpPacketizer(ssrc = 6, initialSequence = 0)
        assertEquals(90_000, p.rtpTimestamp(1_000_000L))
        assertEquals(0, p.rtpTimestamp(0L))
        assertEquals(9_000, p.rtpTimestamp(100_000L))

        // Two packets of one AU share the same timestamp; the next AU advances it.
        val au = annexB(nal(type = 7, size = 5), nal(type = 5, size = 50))
        val first = p.packetize(au, presentationTimeUs = 1_000_000L)
        val second = p.packetize(au, presentationTimeUs = 1_033_367L)
        assertEquals(90_000, rtpTimestampOf(first[0]))
        assertEquals(90_000, rtpTimestampOf(first[1]))
        // 1_033_367 * 9 / 100 = 93_003 (integer division).
        assertEquals(93_003, rtpTimestampOf(second[0]))
    }

    @Test
    fun `splitAnnexB handles three and four byte start codes and drops empty nals`() {
        // Note: a NAL byte of 0x00 immediately before the next start code is treated as
        // Annex-B trailing_zero_8bits (ITU-T H.264 §B.2.2), so the NALs here don't end
        // in 0x00 — that ambiguity is resolved by the spec, not by the scanner.
        val a = byteArrayOf(0x67, 0x42, 0x1E)
        val b = byteArrayOf(0x68, 0xCE.toByte())
        val data = byteArrayOf(
            0, 0, 0, 1, a[0], a[1], a[2],
            0, 0, 1, b[0], b[1],
            0, 0, 0, 1, // trailing empty NAL → dropped
        )
        val nals = RtpPacketizer.splitAnnexB(data)
        assertEquals(2, nals.size)
        assertArrayEquals(a, nals[0])
        assertArrayEquals(b, nals[1])
    }

    @Test
    fun `empty access unit produces no packets and consumes no sequence numbers`() {
        val p = RtpPacketizer(ssrc = 7, initialSequence = 0)
        val packets = p.packetize(ByteArray(0), presentationTimeUs = 0)
        assertTrue(packets.isEmpty())
        assertEquals(0, p.sequence)
    }
}
