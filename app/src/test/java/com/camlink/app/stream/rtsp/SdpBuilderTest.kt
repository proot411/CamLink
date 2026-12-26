package com.camlink.app.stream.rtsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Validates the SDP document produced by [SdpBuilder] against the RFC 4566 /
 * RFC 6184 layout the contract requires.
 */
class SdpBuilderTest {

    // A real Baseline-profile SPS (20 bytes): profile_idc=0x42, compat=0xC0, level=0x1E.
    private val sps = byteArrayOf(
        0x67, 0x42, 0xC0.toByte(), 0x1E, 0xD9.toByte(), 0x00, 0x50, 0x1F,
        0xD9.toByte(), 0x68, 0x1E, 0x00, 0x84.toByte(), 0x00, 0x3D,
        0x0A, 0x04, 0x5A, 0x80.toByte(),
    )

    // Real PPS: nal_ref_idc=3, type=8.
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

    private fun info(
        sps: ByteArray? = this.sps,
        pps: ByteArray? = this.pps,
        frameRate: Int = 30,
    ) = RtspStreamInfo(width = 1280, height = 720, frameRate = frameRate, sps = sps, pps = pps)

    @Test
    fun `contains required fixed lines`() {
        val sdp = SdpBuilder.build(info())
        val lines = sdp.lines()
        assertTrue(lines.contains("v=0"))
        assertTrue(lines.contains("o=- 0 0 IN IP4 127.0.0.1"))
        assertTrue(lines.contains("s=CamLink"))
        assertTrue(lines.contains("t=0 0"))
        assertTrue(lines.contains("a=tool:CamLink"))
        assertTrue(lines.contains("m=video 0 RTP/AVP 96"))
        assertTrue(lines.contains("c=IN IP4 0.0.0.0"))
        assertTrue(lines.contains("a=rtpmap:96 H264/90000"))
        assertTrue(lines.contains("a=control:streamid=0"))
    }

    @Test
    fun `profile-level-id comes from sps bytes one to three`() {
        val sdp = SdpBuilder.build(info())
        // SPS bytes[1..3] = 42 C0 1E → uppercase hex "42C01E".
        assertTrue(sdp.contains("profile-level-id=42C01E"))
    }

    @Test
    fun `sprop parameter sets are base64 of raw nals in sps pps order`() {
        val sdp = SdpBuilder.build(info())
        // Pre-computed base64 of the raw NALs (no start code).
        val expectedSps = "Z0LAHtkAUB/ZaB4AhAA9CgRagA=="
        val expectedPps = "aM48gA=="
        assertTrue(sdp.contains("sprop-parameter-sets=$expectedSps,$expectedPps"))
        // And it must sit on the fmtp line for payload type 96 with packetization-mode=1.
        assertTrue(
            sdp.lineSequence().any {
                it.startsWith("a=fmtp:96 packetization-mode=1;") &&
                    it.contains("profile-level-id=42C01E") &&
                    it.contains("sprop-parameter-sets=")
            }
        )
    }

    @Test
    fun `framerate line reflects stream info`() {
        val sdp = SdpBuilder.build(info(frameRate = 25))
        assertTrue(sdp.lines().contains("a=framerate:25"))
    }

    @Test
    fun `null sps and pps omit fmtp but keep the rest of the sdp`() {
        val sdp = SdpBuilder.build(info(sps = null, pps = null))
        assertFalse(sdp.contains("a=fmtp:"))
        assertFalse(sdp.contains("sprop-parameter-sets"))
        assertFalse(sdp.contains("profile-level-id"))
        // rtpmap and the rest must survive so the document stays well-formed.
        assertTrue(sdp.contains("a=rtpmap:96 H264/90000"))
        assertTrue(sdp.contains("a=control:streamid=0"))
    }

    @Test
    fun `only one of sps or pps being null still omits fmtp`() {
        val sdp = SdpBuilder.build(info(sps = null, pps = pps))
        assertFalse(sdp.contains("a=fmtp:"))
    }
}
