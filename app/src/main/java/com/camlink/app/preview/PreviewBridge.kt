package com.camlink.app.preview

/**
 * Process-wide handle between the Compose UI's preview surface and the
 * GL pipeline owned by [com.camlink.app.service.StreamService].
 *
 * The UI's `AndroidView(SurfaceView)` attaches/detaches its surface here;
 * the service renders into it. Same-process, so a direct reference is the
 * whole protocol.
 */
object PreviewBridge {
    val gl: GlPipeline = GlPipeline()

    /** Latest decoded camera frame, kept for snapshots. */
    @Volatile
    var latestFrame: android.graphics.Bitmap? = null
        internal set
}
