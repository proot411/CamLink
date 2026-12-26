package com.camlink.app.preview

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.sin

/**
 * GL-thread-side half of [GlPipeline]: the EGL state machine, frame upload and drawing.
 * Every method here runs on the "camlink-gl" thread — the public API never touches this class
 * directly; it reaches it only through tasks drained by that thread's loop.
 *
 * EGL state machine (all transitions happen on the GL thread):
 *
 * ```
 *  init       eglGetDisplay → eglInitialize → eglChooseConfig (ES2 window+pbuffer, RGBA8888)
 *             → eglCreateContext(ES2) → 1×1 pbuffer → eglMakeCurrent(pbuffer)
 *             → compile/link the quad program, allocate the texture (setup drawable = pbuffer,
 *               so setup never depends on a window surface or on surfaceless-context support).
 *  per draw   eglMakeCurrent(preview) → eglQuerySurface(W/H) → viewport → quad → swap
 *             eglMakeCurrent(encoder) → eglQuerySurface(W/H) → viewport → quad → swap
 *             (one shared context; switching the drawable each frame instead of using
 *             shared contexts, as allowed/preferred by the contract).
 *  attach     eglCreateWindowSurface(surface). The Surface may already be dead (race with
 *             surfaceDestroyed); creation failure is logged and swallowed, never thrown.
 *  detach     unbind first if the surface is current, eglDestroySurface, drop the handle.
 *  release    rebind pbuffer → delete GL objects → unbind → destroy pbuffer →
 *             eglDestroyContext → eglTerminate.
 * ```
 *
 * Rendering is a single textured triangle-strip quad. The matrix is built per draw: a
 * clockwise rotation (preview only), then a contain-fit scale that letterboxes the source
 * into the target (never distorts), with an optional screen-space horizontal flip (mirror).
 * All scratch state is preallocated — the steady-state draw path allocates nothing.
 */
internal class GlRenderer(private val reportError: (Throwable) -> Unit) {

    private enum class DrawResult {
        /** The frame was drawn and swapped successfully. */
        DRAWN,
        /** Surface exists but reports 0 width/height (mid-resize); keep dirty and retry. */
        SKIPPED,
        /** The surface is unusable (destroyed race / EGL failure); the caller must drop it. */
        DEAD,
    }

    companion object {
        private const val TAG = "CamLinkGl"

        /** ES2-compatible RGBA8888 config; both window surfaces (preview/encoder) and the
         *  setup pbuffer are created from it. No depth/stencil — this pipeline only blits. */
        private val CONFIG_ATTRS = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        private val PBUFFER_ATTRS = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE,
        )
        private val CONTEXT_ATTRS = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE,
        )
        private val SURFACE_ATTRS = intArrayOf(EGL14.EGL_NONE)

        private const val VERTEX_SHADER_SRC = """
attribute vec2 aPosition;
attribute vec2 aTexCoord;
uniform mat4 uMvp;
varying vec2 vTexCoord;
void main() {
    gl_Position = uMvp * vec4(aPosition, 0.0, 1.0);
    vTexCoord = aTexCoord;
}
"""

        private const val FRAGMENT_SHADER_SRC = """
precision mediump float;
uniform sampler2D uTexture;
varying vec2 vTexCoord;
void main() {
    gl_FragColor = texture2D(uTexture, vTexCoord);
}
"""
    }

    // ---- EGL objects (GL thread only) ----
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var setupPbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEgl: EGLSurface = EGL14.EGL_NO_SURFACE

    /**
     * The surface most recently passed to a successful eglMakeCurrent (identity comparison
     * against the handles this class itself created). Tracks what must be unbound before
     * that surface can be destroyed, so a dead encoder/preview surface is never left as the
     * stale current drawable.
     */
    private var currentEgl: EGLSurface = EGL14.EGL_NO_SURFACE

    // ---- GL program/texture (GL thread only) ----
    private var program = 0
    private var textureId = 0
    private var texWidth = 0
    private var texHeight = 0
    private var textureReady = false
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uMvpLoc = -1
    private var uTextureLoc = -1

    // ---- Frame/matrix state (GL thread only; mutated by tasks from the public API) ----
    private var mirror = false
    private var rotationDegrees = 0
    private var previewDirty = false
    private var encoderDirty = false

    // ---- Scratch, allocated once and reused every draw ----
    private val surfaceSize = IntArray(2)
    private val mvp = FloatArray(16)
    private val positionBuffer = directFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val texCoordBuffer = directFloatBuffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))

    // ------------------------------------------------------------------
    // Setup / teardown
    // ------------------------------------------------------------------

    /**
     * Runs the init phase of the state machine: display, config, context, setup pbuffer,
     * program and texture. Throws [GlSetupException] (or a driver throwable) on failure;
     * [GlPipeline] reports it through `onError` and stops the GL thread.
     */
    fun initEgl() {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy == null || dpy == EGL14.EGL_NO_DISPLAY) {
            throw GlSetupException("eglGetDisplay failed: ${eglError()}")
        }
        val versions = IntArray(2)
        if (!EGL14.eglInitialize(dpy, versions, 0, versions, 1)) {
            throw GlSetupException("eglInitialize failed: ${eglError()}")
        }
        display = dpy

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, CONFIG_ATTRS, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] == 0
        ) {
            throw GlSetupException("eglChooseConfig failed: ${eglError()}")
        }
        val config = configs[0] ?: throw GlSetupException("eglChooseConfig returned no config")
        eglConfig = config

        val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, CONTEXT_ATTRS, 0)
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
            throw GlSetupException("eglCreateContext failed: ${eglError()}")
        }
        context = ctx

        val pbuffer = EGL14.eglCreatePbufferSurface(display, config, PBUFFER_ATTRS, 0)
        if (pbuffer == null || pbuffer == EGL14.EGL_NO_SURFACE) {
            throw GlSetupException("eglCreatePbufferSurface failed: ${eglError()}")
        }
        setupPbuffer = pbuffer
        if (!EGL14.eglMakeCurrent(display, setupPbuffer, setupPbuffer, context)) {
            throw GlSetupException("eglMakeCurrent(setup pbuffer) failed: ${eglError()}")
        }
        currentEgl = setupPbuffer
        initGl()
    }

    private fun initGl() {
        val vertexShader = ShaderUtil.compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER_SRC)
        val fragmentShader = try {
            ShaderUtil.compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_SRC)
        } catch (t: Throwable) {
            GLES20.glDeleteShader(vertexShader)
            throw t
        }
        try {
            program = ShaderUtil.linkProgram(vertexShader, fragmentShader)
        } finally {
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
        }

        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uMvpLoc = GLES20.glGetUniformLocation(program, "uMvp")
        uTextureLoc = GLES20.glGetUniformLocation(program, "uTexture")
        if (aPositionLoc < 0 || aTexCoordLoc < 0 || uMvpLoc < 0 || uTextureLoc < 0) {
            throw GlSetupException(
                "shader location lookup failed: pos=$aPositionLoc uv=$aTexCoordLoc " +
                    "mvp=$uMvpLoc tex=$uTextureLoc",
            )
        }

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        if (textureId == 0) {
            throw GlSetupException("glGenTextures failed")
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
    }

    /**
     * Teardown phase of the state machine: rebinds the setup pbuffer (so GL objects can be
     * freed once the window surfaces are gone), destroys both window surfaces, deletes the
     * texture/program, then unbinds and destroys the pbuffer, context and display.
     * Safe to call after a partial [initEgl] failure. GL thread only.
     */
    fun release() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        try {
            val rebound = EGL14.eglMakeCurrent(display, setupPbuffer, setupPbuffer, context)
            if (rebound) {
                currentEgl = setupPbuffer
            } else {
                Log.w(TAG, "eglMakeCurrent(pbuffer) failed during release: ${eglError()}")
            }
            destroyEncoderSurface()
            destroyPreviewSurface()
            if (rebound) {
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                    textureId = 0
                }
                if (program != 0) {
                    GLES20.glDeleteProgram(program)
                    program = 0
                }
            }
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT,
            )
            currentEgl = EGL14.EGL_NO_SURFACE
            if (setupPbuffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, setupPbuffer)
                setupPbuffer = EGL14.EGL_NO_SURFACE
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
                context = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(display)
        } finally {
            display = EGL14.EGL_NO_DISPLAY
            eglConfig = null
            textureReady = false
            texWidth = 0
            texHeight = 0
            previewDirty = false
            encoderDirty = false
        }
    }

    // ------------------------------------------------------------------
    // Surfaces (invoked from tasks drained on the GL thread)
    // ------------------------------------------------------------------

    /**
     * Destroys any previously attached preview surface first (a repeated attach without
     * detach replaces it), then wraps [surface] in a new EGL window surface. A surface that
     * died between enqueue and use fails creation here and is simply not attached.
     */
    fun setPreviewSurface(surface: Surface?) {
        destroyPreviewSurface()
        if (surface == null) return
        val eglSurface = createWindowSurface(surface) ?: return
        previewEgl = eglSurface
        previewDirty = true
    }

    /** Same as [setPreviewSurface] but for the encoder input surface; `null` detaches. */
    fun setEncoderSurface(surface: Surface?) {
        destroyEncoderSurface()
        if (surface == null) return
        val eglSurface = createWindowSurface(surface) ?: return
        encoderEgl = eglSurface
        encoderDirty = true
    }

    private fun createWindowSurface(surface: Surface): EGLSurface? {
        val config = eglConfig ?: return null
        return try {
            val eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, SURFACE_ATTRS, 0)
            if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
                // Typical for a SurfaceView/MediaCodec surface destroyed between enqueue and
                // this task — an expected race, not a pipeline failure.
                Log.w(TAG, "eglCreateWindowSurface failed: ${eglError()} (surface already gone?)")
                null
            } else {
                eglSurface
            }
        } catch (t: Throwable) {
            Log.w(TAG, "eglCreateWindowSurface threw for a dead surface", t)
            null
        }
    }

    private fun destroyPreviewSurface() {
        if (previewEgl == EGL14.EGL_NO_SURFACE) return
        destroyWindowSurface(previewEgl)
        previewEgl = EGL14.EGL_NO_SURFACE
        previewDirty = false
    }

    private fun destroyEncoderSurface() {
        if (encoderEgl == EGL14.EGL_NO_SURFACE) return
        destroyWindowSurface(encoderEgl)
        encoderEgl = EGL14.EGL_NO_SURFACE
        encoderDirty = false
    }

    /**
     * Destroys an EGL window surface, unbinding it first when it is the current drawable —
     * this is what prevents a destroyed encoder/preview surface from remaining current and
     * being drawn to again by a later eglMakeCurrent-less path.
     */
    private fun destroyWindowSurface(surface: EGLSurface) {
        try {
            if (currentEgl === surface) {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT,
                )
                currentEgl = EGL14.EGL_NO_SURFACE
            }
            if (!EGL14.eglDestroySurface(display, surface)) {
                Log.w(TAG, "eglDestroySurface failed: ${eglError()}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "eglDestroySurface threw", t)
        }
    }

    // ------------------------------------------------------------------
    // Frame upload and state
    // ------------------------------------------------------------------

    /**
     * Uploads [bitmap] into the shared texture: `glTexSubImage2D` when the size is unchanged,
     * otherwise a reallocation through the Android Bitmap overload (`GLUtils.texImage2D`).
     * The input is documented as ARGB_8888; anything else is copied first (and the copy is
     * recycled right after the synchronous upload).
     */
    fun uploadFrame(bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        val src: Bitmap? = if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            try {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } catch (t: Throwable) {
                reportError(t)
                null
            }
        }
        if (src == null) return
        val ownedCopy = src !== bitmap
        try {
            if (src.width <= 0 || src.height <= 0) return
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            if (src.width == texWidth && src.height == texHeight) {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, src)
            } else {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, src, 0)
                texWidth = src.width
                texHeight = src.height
            }
            textureReady = true
            // A new frame invalidates both targets: the encoder output mirrors too.
            previewDirty = true
            encoderDirty = true
        } catch (t: Throwable) {
            reportError(t)
        } finally {
            if (ownedCopy) src.recycle()
        }
    }

    /**
     * Applies the preview rotation (clockwise, like [android.graphics.Matrix.postRotate];
     * encoder output is never rotated — capture cards are landscape).
     */
    fun setRotationDegrees(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        if (rotationDegrees == normalized) return
        rotationDegrees = normalized
        previewDirty = true
    }

    /**
     * Horizontal mirror, applied to BOTH the preview and the encoder output (a screen-space
     * flip of the final image) so the streamed picture matches what the operator sees.
     */
    fun setMirror(mirror: Boolean) {
        if (this.mirror == mirror) return
        this.mirror = mirror
        previewDirty = true
        encoderDirty = true
    }

    // ------------------------------------------------------------------
    // Drawing
    // ------------------------------------------------------------------

    /**
     * Draws every attached target whose state is dirty: new frame, new surface, rotation or
     * mirror change. Targets without a new frame but with pending surface changes get a
     * clear-black draw, so a freshly attached surface never shows stale garbage.
     * Returns true when any GL work happened (the caller skips its idle park in that case).
     */
    fun drawDirty(): Boolean {
        var didWork = false
        if (previewDirty && previewEgl != EGL14.EGL_NO_SURFACE) {
            when (renderTo(previewEgl, rotationDegrees)) {
                DrawResult.DRAWN -> {
                    previewDirty = false
                    didWork = true
                }
                DrawResult.DEAD -> destroyPreviewSurface()
                DrawResult.SKIPPED -> Unit
            }
        }
        if (encoderDirty && encoderEgl != EGL14.EGL_NO_SURFACE) {
            when (renderTo(encoderEgl, 0)) {
                DrawResult.DRAWN -> {
                    encoderDirty = false
                    didWork = true
                }
                DrawResult.DEAD -> destroyEncoderSurface()
                DrawResult.SKIPPED -> Unit
            }
        }
        return didWork
    }

    /** Makes [surface] current, letterboxes the quad into it and swaps. */
    private fun renderTo(surface: EGLSurface, rotation: Int): DrawResult {
        try {
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                Log.w(TAG, "eglMakeCurrent failed: ${eglError()} — dropping surface")
                return DrawResult.DEAD
            }
            currentEgl = surface
            surfaceSize[0] = 0
            surfaceSize[1] = 0
            if (!EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, surfaceSize, 0) ||
                !EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, surfaceSize, 1)
            ) {
                Log.w(TAG, "eglQuerySurface failed: ${eglError()} — dropping surface")
                return DrawResult.DEAD
            }
            val width = surfaceSize[0]
            val height = surfaceSize[1]
            if (width <= 0 || height <= 0) {
                return DrawResult.SKIPPED
            }

            GLES20.glViewport(0, 0, width, height)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (textureReady) {
                buildMatrix(rotation, mirror, texWidth, texHeight, width, height)
                drawQuad()
            }
            if (!EGL14.eglSwapBuffers(display, surface)) {
                Log.w(TAG, "eglSwapBuffers failed: ${eglError()} — dropping surface")
                return DrawResult.DEAD
            }
            return DrawResult.DRAWN
        } catch (t: Throwable) {
            reportError(t)
            return DrawResult.DEAD
        }
    }

    private fun drawQuad() {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(uTextureLoc, 0)
        GLES20.glUniformMatrix4fv(uMvpLoc, 1, false, mvp, 0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, positionBuffer)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
    }

    /**
     * Builds `MVP = [mirror] · S · R` in column-major order into [mvp], with no allocation:
     *
     *  - `R` rotates the quad clockwise by [rotationDegrees] on screen (y-up NDC, so the
     *    angle is negated relative to Android's y-down `Matrix.postRotate`).
     *  - `S` is the contain-fit (letterbox) scale. After rotation the source aspect is
     *    swapped for 90°/270°; fitting `eff = srcH/srcW` (or `srcW/srcH`) into the target
     *    aspect keeps the on-screen pixels square — black bars, never distortion.
     *  - `[mirror]` pre-multiplies a screen-space x-flip so the whole output mirrors.
     */
    private fun buildMatrix(
        rotationDegrees: Int,
        mirror: Boolean,
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
    ) {
        val srcAspect = srcWidth.toFloat() / srcHeight.toFloat()
        val dstAspect = dstWidth.toFloat() / dstHeight.toFloat()
        val effectiveAspect =
            if (rotationDegrees == 90 || rotationDegrees == 270) 1f / srcAspect else srcAspect
        // Contain-fit: fill one axis exactly, shrink the other so the ratio is preserved.
        val scaleX: Float
        val scaleY: Float
        if (effectiveAspect >= dstAspect) {
            scaleX = 1f
            scaleY = dstAspect / effectiveAspect
        } else {
            scaleX = effectiveAspect / dstAspect
            scaleY = 1f
        }

        val radians = Math.toRadians(rotationDegrees.toDouble())
        val cos = cos(radians).toFloat()
        val sin = sin(radians).toFloat()

        val m = mvp
        m[0] = scaleX * cos
        m[1] = -scaleY * sin
        m[2] = 0f
        m[3] = 0f
        m[4] = scaleX * sin
        m[5] = scaleY * cos
        m[6] = 0f
        m[7] = 0f
        m[8] = 0f
        m[9] = 0f
        m[10] = 1f
        m[11] = 0f
        m[12] = 0f
        m[13] = 0f
        m[14] = 0f
        m[15] = 1f
        if (mirror) {
            // Row 0 of a column-major matrix lives at indices 0 and 4.
            m[0] = -m[0]
            m[4] = -m[4]
        }
    }

    private fun eglError(): String = "0x${Integer.toHexString(EGL14.eglGetError())}"
}

/** Allocates a native-order direct float buffer filled with [values]; used once at init. */
private fun directFloatBuffer(values: FloatArray): FloatBuffer =
    ByteBuffer.allocateDirect(values.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(values)
            position(0)
        }
