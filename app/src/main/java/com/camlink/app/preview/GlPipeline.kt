package com.camlink.app.preview

import android.graphics.Bitmap
import android.util.Log
import android.view.Surface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * OpenGL ES 2.0 rendering pipeline for CamLink's camera preview and OBS stream.
 *
 * Threading model: a single daemon thread ("camlink-gl") owns all EGL/GL state. Public methods
 * either enqueue a small task onto a [ConcurrentLinkedQueue] (surface attach/detach, encoder
 * switch, rotation, mirror) or — for [submitFrame] — swap the newest frame into an
 * [AtomicReference] without ever blocking the decoder thread. The GL thread drains the queue,
 * consumes the latest frame, draws every dirty target and parks for ~16 ms when idle, so
 * surface changes are handled promptly even when no frames are flowing.
 *
 * Frames are **conflated**, never queued: a 1080p frame that arrives while the previous one is
 * still uploading simply overwrites the pending slot, so a slow renderer drops frames instead
 * of building backlog.
 *
 * Rendering letterboxes (contains) the source into each target — black bars, never distortion —
 * and queries each surface's size on every draw. The preview honors [setRotationDegrees]
 * (clockwise, like [android.graphics.Matrix.postRotate]) and [setMirror]; the encoder output is
 * never rotated (capture cards are landscape). The mirror is applied to **both** the preview and
 * the encoder so the streamed picture matches what the operator sees.
 *
 * All failures (EGL setup, shader compile/link, unexpected GL exceptions) are routed to
 * [onError] instead of crashing; expected races with `surfaceDestroyed` are logged and handled
 * by dropping the dead EGL surface.
 */
class GlPipeline {

    companion object {
        private const val TAG = "CamLinkGl"

        /** Idle wait so attach/detach/encoder tasks are serviced within ~one frame. */
        private const val IDLE_PARK_NANOS = 16_000_000L

        /** [release] gives the GL thread at most this long to finish teardown. */
        private const val SHUTDOWN_JOIN_TIMEOUT_MS = 1_000L
    }

    /** Optional sink for pipeline errors (EGL failures, shader compile, unexpected GL throws). */
    @Volatile
    var onError: ((Throwable) -> Unit)? = null

    /**
     * Conflation slot: the decoder thread writes the newest frame with [AtomicReference.set];
     * the GL thread takes it with `getAndSet(null)` once per iteration. At most one frame is
     * ever pending, so submitting frames never queues and never blocks.
     */
    private val latestFrame = AtomicReference<Bitmap?>(null)

    /** Work items for the GL thread; only ever drained on that thread. */
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    @Volatile
    private var glThread: Thread? = null

    /** Set by the GL thread once constructed; read only by tasks running on that thread. */
    @Volatile
    private var renderer: GlRenderer? = null

    /** Written by [release] from any thread; observed by the GL loop to exit. */
    @Volatile
    private var shutdownRequested = false

    @Volatile
    private var released = false

    /**
     * Binds the preview surface. Called when the SurfaceView/TextureView gets its surface, from
     * any thread. Repeated calls without a matching [detachPreview] replace the previous surface
     * (its EGL window surface is destroyed first). No-op after [release].
     */
    fun attachPreview(surface: Surface) {
        if (released) return
        enqueue { it.setPreviewSurface(surface) }
    }

    /** Unbinds the preview surface (surface destroyed). No-op after [release]. */
    fun detachPreview() {
        if (released) return
        enqueue { it.setPreviewSurface(null) }
    }

    /**
     * Sets (or clears, with `null`) the encoder input surface from
     * `MediaCodec.createInputSurface()`. While non-null, every frame is also drawn into this
     * surface so the H.264 encoder receives the mirrored, contain-fitted (never rotated) image.
     * No-op after [release].
     */
    fun setEncoderSurface(surface: Surface?) {
        if (released) return
        enqueue { it.setEncoderSurface(surface) }
    }

    /**
     * Feeds one decoded camera frame (ARGB_8888). Safe to call from any thread — the decoder
     * thread never blocks: the frame is swapped into an atomic slot, conflating with (i.e.
     * replacing) any frame the GL thread has not picked up yet, and the GL thread is unparked.
     * No-op after [release].
     */
    fun submitFrame(bitmap: Bitmap) {
        if (released) return
        // Fast path: after the first call the thread exists, so this stays lock-free.
        if (glThread == null) ensureGlThread()
        latestFrame.set(bitmap)
        LockSupport.unpark(glThread)
    }

    /**
     * Enables/disables horizontal mirroring. Applied to BOTH the preview and the encoder output
     * (a screen-space flip) so the stream matches the operator's mirrored view. No-op after [release].
     */
    fun setMirror(mirror: Boolean) {
        if (released) return
        enqueue { it.setMirror(mirror) }
    }

    /**
     * Preview rotation in degrees — 0, 90, 180 or 270 (other values are normalized modulo 360),
     * applied clockwise on screen, like [android.graphics.Matrix.postRotate]. The encoder output
     * is never rotated. No-op after [release].
     */
    fun setRotationDegrees(degrees: Int) {
        if (released) return
        enqueue { it.setRotationDegrees(degrees) }
    }

    /**
     * Tears everything down: signals the GL thread to exit, joins it for up to one second while
     * it destroys both window surfaces, the pbuffer, the context and the display, then clears
     * the pending frame. Idempotent; after this call every other method is a no-op.
     */
    fun release() {
        // Capturing the thread and flipping `released` atomically under the same lock that
        // ensureGlThread() uses: either we see a live thread to join, or no thread ever starts.
        val thread = synchronized(this) {
            if (released) return
            released = true
            glThread
        }
        shutdownRequested = true
        if (thread != null && thread !== Thread.currentThread()) {
            LockSupport.unpark(thread)
            try {
                thread.join(SHUTDOWN_JOIN_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (thread.isAlive) {
                Log.w(TAG, "GL thread did not stop within ${SHUTDOWN_JOIN_TIMEOUT_MS}ms")
            }
        }
        latestFrame.set(null)
        tasks.clear()
    }

    // ------------------------------------------------------------------
    // GL thread plumbing
    // ------------------------------------------------------------------

    /** Starts the "camlink-gl" daemon thread on first use; guarded so it starts at most once. */
    private fun ensureGlThread() {
        if (glThread != null || released) return
        synchronized(this) {
            if (glThread != null || released) return
            val thread = Thread({ glLoop() }, "camlink-gl")
            thread.isDaemon = true
            glThread = thread
            thread.start()
        }
    }

    /** Queues [task] for the GL thread and wakes it (unpark is a no-op if it is running). */
    private fun enqueue(task: (GlRenderer) -> Unit) {
        ensureGlThread()
        tasks.add(Runnable {
            // Only ever run on the GL thread, after the renderer was installed by glLoop().
            val r = renderer ?: return@Runnable
            try {
                task(r)
            } catch (t: Throwable) {
                reportError(t)
            }
        })
        LockSupport.unpark(glThread)
    }

    /**
     * The GL thread body: install the renderer, run the EGL init phase (throwing here means the
     * pipeline cannot work — the error goes to [onError] and the thread exits cleanly), then loop:
     * drain tasks → take the latest frame → draw dirty targets → park ~16 ms. Any throwable is
     * reported instead of crashing the thread; teardown always runs in `finally`.
     */
    private fun glLoop() {
        var created: GlRenderer? = null
        try {
            val gl = GlRenderer(::reportError)
            created = gl
            this.renderer = gl
            gl.initEgl()
            while (!shutdownRequested) {
                var didWork = false

                // 1. Surface/state changes requested by the public API.
                while (!shutdownRequested) {
                    val task = tasks.poll() ?: break
                    didWork = true
                    try {
                        task.run()
                    } catch (t: Throwable) {
                        reportError(t)
                    }
                }
                if (shutdownRequested) break

                // 2. Consume the newest frame (older pending ones were already overwritten).
                val frame = latestFrame.getAndSet(null)
                if (frame != null) {
                    gl.uploadFrame(frame)
                    didWork = true
                }

                // 3. Draw whatever is dirty: new frame, new surface, rotation/mirror change.
                if (gl.drawDirty()) didWork = true

                // 4. Nothing to do — sleep until unparked or ~16 ms elapse.
                if (!didWork) {
                    LockSupport.parkNanos(IDLE_PARK_NANOS)
                }
            }
        } catch (t: Throwable) {
            reportError(t)
        } finally {
            this.renderer = null
            try {
                created?.release()
            } catch (t: Throwable) {
                reportError(t)
            }
            tasks.clear()
        }
    }

    /** Delivers a pipeline error to [onError], falling back to logcat when no handler is set. */
    private fun reportError(t: Throwable) {
        val handler = onError
        if (handler == null) {
            Log.e(TAG, "GL pipeline error", t)
            return
        }
        try {
            handler(t)
        } catch (e: Throwable) {
            Log.e(TAG, "onError handler threw", e)
        }
    }
}
