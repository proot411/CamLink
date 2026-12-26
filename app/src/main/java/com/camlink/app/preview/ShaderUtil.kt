package com.camlink.app.preview

import android.opengl.GLES20

/**
 * Thrown when EGL/GL setup fails. [GlPipeline] reports it through `onError` instead of crashing
 * the GL thread.
 */
internal class GlSetupException(message: String) : RuntimeException(message)

/** Compile/link helpers for the pipeline's single textured-quad program. GL thread only. */
internal object ShaderUtil {

    /** Compiles a shader, throwing [GlSetupException] with the driver's info log on failure. */
    fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) {
            throw GlSetupException("glCreateShader(type=$type) failed")
        }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw GlSetupException("Shader compile failed: $log")
        }
        return shader
    }

    /** Links a program from two compiled shaders, throwing [GlSetupException] on failure. */
    fun linkProgram(vertexShader: Int, fragmentShader: Int): Int {
        val program = GLES20.glCreateProgram()
        if (program == 0) {
            throw GlSetupException("glCreateProgram failed")
        }
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw GlSetupException("Program link failed: $log")
        }
        return program
    }
}
