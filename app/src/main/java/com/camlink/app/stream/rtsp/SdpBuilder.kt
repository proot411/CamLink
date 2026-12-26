package com.camlink.app.stream.rtsp

import java.util.Base64

/**
 * Builds the SDP description served by [RtspServer] for `DESCRIBE` (RFC 2326 §A.1,
 * RFC 6184 §5.1 for the H264 fmtp line).
 *
 * Pure JVM: no Android dependencies.
 */
object SdpBuilder {

    /** Payload type used for H264 over RTP. */
    const val PAYLOAD_TYPE = 96

    /** Clock rate of the RTP timestamp for video (Hz). */
    const val CLOCK_RATE = 90_000

    /**
     * Serializes [info] into a complete SDP document.
     *
     * When [RtspStreamInfo.sps] or [RtspStreamInfo.pps] is null the `a=ffmtp` line is
     * omitted; callers should normally answer `503` before reaching this point, but the
     * builder stays defensive so a race with the encoder cannot produce a broken SDP.
     */
    fun build(info: RtspStreamInfo): String = buildString {
        appendLine("v=0")
        // o=- <sess-id> <sess-version> IN IP4 <address>  — RFC 4566 §5.1
        appendLine("o=- 0 0 IN IP4 127.0.0.1")
        appendLine("s=CamLink")
        appendLine("t=0 0")
        appendLine("a=tool:CamLink")
        appendLine("c=IN IP4 0.0.0.0")
        appendLine("m=video 0 RTP/AVP $PAYLOAD_TYPE")
        appendLine("a=rtpmap:$PAYLOAD_TYPE H264/$CLOCK_RATE")

        val sps = info.sps
        val pps = info.pps
        if (sps != null && pps != null && sps.size >= 4) {
            // RFC 6184 §5.3: profile-level-id is profile_idc + profile_icompat + level_idc,
            // i.e. bytes 1..3 of the SPS RBSP (byte 0 is the NAL header).
            val profileLevelId = "%02X%02X%02X".format(sps[1], sps[2], sps[3])
            val spropSps = Base64.getEncoder().encodeToString(sps)
            val spropPps = Base64.getEncoder().encodeToString(pps)
            appendLine(
                "a=fmtp:$PAYLOAD_TYPE packetization-mode=1;" +
                    "profile-level-id=$profileLevelId;" +
                    "sprop-parameter-sets=$spropSps,$spropPps"
            )
        }

        appendLine("a=framerate:${info.frameRate}")
        appendLine("a=control:streamid=0")
    }
}
