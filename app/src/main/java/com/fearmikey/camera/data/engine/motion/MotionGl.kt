package com.fearmikey.camera.data.engine.motion

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Draws the camera's frames into the viewfinder and, for motion photos, into the clip's encoder.
 * Everything runs on one thread. Any failure throws.
 */
internal class MotionGl {
    /** A surface that is drawn to. */
    class Target(val surface: EGLSurface, val width: Int, val height: Int)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var idle: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var transform = 0
    private val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).flip() }

    fun start() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        checkEgl(EGL14.eglInitialize(display, version, 0, version, 1), "eglInitialize")
        val configs = arrayOfNulls<EGLConfig>(1)
        val found = IntArray(1)
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, EGL14.EGL_TRUE, EGL14.EGL_NONE,
        )
        checkEgl(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, found, 0) && found[0] > 0, "eglChooseConfig")
        config = configs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        checkEgl(context != EGL14.EGL_NO_CONTEXT, "eglCreateContext")
        idle = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        checkEgl(idle != EGL14.EGL_NO_SURFACE, "eglCreatePbufferSurface")
        current(idle)
        program = GLES30.glCreateProgram()
        for ((type, code) in listOf(GLES30.GL_VERTEX_SHADER to VERTEX, GLES30.GL_FRAGMENT_SHADER to FRAGMENT)) {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, code)
            GLES30.glCompileShader(shader)
            GLES30.glAttachShader(program, shader)
            GLES30.glDeleteShader(shader)
        }
        GLES30.glLinkProgram(program)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES30.GL_TRUE) { "shader: ${GLES30.glGetProgramInfoLog(program)}" }
        transform = GLES30.glGetUniformLocation(program, "transform")
    }

    /** A texture for a SurfaceTexture the camera writes to. */
    fun newTexture(): Int {
        current(idle)
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
        for ((key, value) in listOf(
            GLES30.GL_TEXTURE_MIN_FILTER to GLES30.GL_LINEAR, GLES30.GL_TEXTURE_MAG_FILTER to GLES30.GL_LINEAR,
            GLES30.GL_TEXTURE_WRAP_S to GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_TEXTURE_WRAP_T to GLES30.GL_CLAMP_TO_EDGE,
        )) GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, key, value)
        return t[0]
    }

    fun deleteTexture(texture: Int) {
        current(idle)
        GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
    }

    /** [waits]: false for the viewfinder, which shows the newest frame and must not hold up the camera. */
    fun open(surface: Surface, width: Int, height: Int, waits: Boolean): Target {
        val s = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        checkEgl(s != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface")
        current(s)
        if (!waits) EGL14.eglSwapInterval(display, 0)
        return Target(s, width, height)
    }

    fun close(target: Target) {
        current(idle)
        EGL14.eglDestroySurface(display, target.surface)
    }

    /** Draws [texture]'s frame, as [matrix] turns and crops it, into all of [target]; stamped [nanos] when given. */
    fun draw(target: Target, texture: Int, matrix: FloatArray, nanos: Long?) {
        current(target.surface)
        GLES30.glViewport(0, 0, target.width, target.height)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES30.glUniformMatrix4fv(transform, 1, false, matrix, 0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, corners)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        val e = GLES30.glGetError()
        check(e == GLES30.GL_NO_ERROR) { "draw: GL error 0x${e.toString(16)}" }
        if (nanos != null) EGLExt.eglPresentationTimeANDROID(display, target.surface, nanos)
        checkEgl(EGL14.eglSwapBuffers(display, target.surface), "eglSwapBuffers")
    }

    /** For SurfaceTexture.updateTexImage, which needs the context and no surface in particular. */
    fun idle() = current(idle)

    fun release() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, idle)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
        display = EGL14.EGL_NO_DISPLAY
    }

    private fun current(surface: EGLSurface) = checkEgl(EGL14.eglMakeCurrent(display, surface, surface, context), "eglMakeCurrent")

    private fun checkEgl(ok: Boolean, what: String) = check(ok) { "$what: EGL error 0x${EGL14.eglGetError().toString(16)}" }

    private companion object {
        const val VERTEX = """#version 300 es
            layout(location = 0) in vec4 position;
            uniform mat4 transform;
            out vec2 uv;
            void main() {
                gl_Position = position;
                uv = (transform * vec4(position.xy * 0.5 + 0.5, 0.0, 1.0)).xy;
            }"""
        const val FRAGMENT = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES frame;
            in highp vec2 uv;
            out vec4 color;
            void main() { color = vec4(texture(frame, uv).rgb, 1.0); }"""
    }
}
