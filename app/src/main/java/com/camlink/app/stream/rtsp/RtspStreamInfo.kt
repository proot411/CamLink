package com.camlink.app.stream.rtsp

/**
 * Lazy snapshot of the encoded stream; supplied by the pipeline.
 *
 * [sps] and [pps] are raw NAL bytes **without** any Annex-B start code and may be
 * `null` before the encoder has emitted its codec-config buffer.
 */
data class RtspStreamInfo(
    val width: Int,
    val height: Int,
    val frameRate: Int,
    /** Raw SPS NAL (no start code); `null` until the encoder emits codec config. */
    val sps: ByteArray?,
    /** Raw PPS NAL (no start code); `null` until the encoder emits codec config. */
    val pps: ByteArray?,
) {
    // data class with ByteArray requires manual equals/hashCode/toString.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RtspStreamInfo) return false
        return width == other.width && height == other.height && frameRate == other.frameRate &&
            sps.contentEquals(other.sps) && pps.contentEquals(other.pps)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + frameRate
        result = 31 * result + (sps?.contentHashCode() ?: 0)
        result = 31 * result + (pps?.contentHashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "RtspStreamInfo(width=$width, height=$height, frameRate=$frameRate, " +
            "sps=${sps?.size}B, pps=${pps?.size}B)"
}
