package com.fearmikey.camera.data.engine.stabilizer

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.view.Surface
import com.fearmikey.camera.domain.stabilizer.WarpGrid
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * The GL side of the stabilizer: stores camera frames as textures and draws them, warped, into the
 * recorder's surface. Everything runs on one thread. Any failure throws; the caller falls back.
 */
internal class StabilizerGl {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var idle: EGLSurface = EGL14.EGL_NO_SURFACE
    private var output: EGLSurface = EGL14.EGL_NO_SURFACE

    private var storeProgram = 0
    private var storeTransform = 0
    private var warpProgram = 0
    private var smallProgram = 0
    private var smallTexture = 0
    private var smallTarget = 0
    private val smallBuffers = IntArray(2)
    private var smallWidth = 0
    private var smallHeight = 0
    private var smallCount = 0
    private var frames = IntArray(0)
    private var targets = IntArray(0)
    private var width = 0
    private var height = 0

    /** The external texture the camera's SurfaceTexture writes to. */
    var cameraTexture = 0
        private set

    private val points = WarpGrid.POINTS
    private val corners = floats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val positions = floats(FloatArray(points * points * 2) { k ->
        val i = k / 2
        (if (k % 2 == 0) i % points else i / points) * 2f / (points - 1) - 1f
    })
    private val sources = floats(FloatArray(points * points * 2))
    private val indices: ByteBuffer = ByteBuffer.allocateDirect((points - 1) * (points - 1) * 6).apply {
        for (j in 0 until points - 1) for (i in 0 until points - 1) {
            val a = j * points + i
            for (v in intArrayOf(a, a + 1, a + points, a + 1, a + points + 1, a + points)) put(v.toByte())
        }
        flip()
    }

    fun start() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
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
        storeProgram = program(STORE_VERTEX, STORE_FRAGMENT)
        storeTransform = GLES30.glGetUniformLocation(storeProgram, "transform")
        warpProgram = program(WARP_VERTEX, WARP_FRAGMENT)
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        cameraTexture = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        linear(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        checkGl("start")
    }

    /** Draws to [surface] from now on, with [count] stored frames of its size. */
    fun open(surface: Surface, width: Int, height: Int, count: Int) {
        close()
        output = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        checkEgl(output != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface")
        this.width = width
        this.height = height
        frames = IntArray(count)
        targets = IntArray(count)
        GLES30.glGenTextures(count, frames, 0)
        GLES30.glGenFramebuffers(count, targets, 0)
        for (i in 0 until count) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frames[i])
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height)
            linear(GLES30.GL_TEXTURE_2D)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targets[i])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, frames[i], 0)
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) { "stored frame $i: framebuffer 0x${status.toString(16)}" }
            // Written once now, so memory that isn't there shows before a recording, not in it.
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        checkGl("open")
    }

    /** Lets go of the recorder's surface and the stored frames. */
    fun close() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglMakeCurrent(display, idle, idle, context)
        if (output != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, output)
        output = EGL14.EGL_NO_SURFACE
        if (frames.isNotEmpty()) {
            GLES30.glDeleteFramebuffers(targets.size, targets, 0)
            GLES30.glDeleteTextures(frames.size, frames, 0)
        }
        frames = IntArray(0)
        targets = IntArray(0)
    }

    /** Copies the camera's current frame, as [transform] turns it, into stored frame [slot]. */
    fun store(slot: Int, transform: FloatArray) {
        current(idle)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targets[slot])
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(storeProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES30.glUniformMatrix4fv(storeTransform, 1, false, transform, 0)
        attribute(0, corners)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /**
     * Draws stored frame [slot] through the grid [source] and hands it to the recorder, stamped
     * [nanos]. Also reports GL errors of the [store] before it (one check per frame).
     */
    fun draw(slot: Int, source: FloatArray, nanos: Long) {
        current(output)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(warpProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frames[slot])
        attribute(0, positions)
        sources.clear()
        sources.put(source).flip()
        attribute(1, sources)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indices.limit(), GLES30.GL_UNSIGNED_BYTE, indices)
        checkGl("store or draw")
        EGLExt.eglPresentationTimeANDROID(display, output, nanos)
        checkEgl(EGL14.eglSwapBuffers(display, output), "eglSwapBuffers")
    }

    /**
     * Draws the camera's current frame, as [transform] turns it, straight into the recorder: one
     * pass, no stored frame.
     */
    fun drawDirect(transform: FloatArray, nanos: Long) {
        current(output)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(storeProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES30.glUniformMatrix4fv(storeTransform, 1, false, transform, 0)
        attribute(0, corners)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        checkGl("draw direct")
        EGLExt.eglPresentationTimeANDROID(display, output, nanos)
        checkEgl(EGL14.eglSwapBuffers(display, output), "eglSwapBuffers")
    }

    /** Sets up small copies of the camera's frames, [width] x [height], for [small]. */
    fun openSmall(width: Int, height: Int) {
        closeSmall()
        current(idle)
        if (smallProgram == 0) smallProgram = program(STORE_VERTEX, SMALL_FRAGMENT)
        val v = IntArray(1)
        GLES30.glGenTextures(1, v, 0)
        smallTexture = v[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, smallTexture)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height)
        GLES30.glGenFramebuffers(1, v, 0)
        smallTarget = v[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, smallTarget)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, smallTexture, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) { "small frame: framebuffer" }
        GLES30.glGenBuffers(2, smallBuffers, 0)
        for (b in smallBuffers) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, b)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, width * height * 4, null, GLES30.GL_STREAM_READ)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        smallWidth = width
        smallHeight = height
        smallCount = 0
        checkGl("small frames")
    }

    fun closeSmall() {
        if (smallTarget == 0 || display == EGL14.EGL_NO_DISPLAY) return
        current(idle)
        GLES30.glDeleteFramebuffers(1, intArrayOf(smallTarget), 0)
        GLES30.glDeleteTextures(1, intArrayOf(smallTexture), 0)
        GLES30.glDeleteBuffers(2, smallBuffers, 0)
        smallTarget = 0
        smallTexture = 0
    }

    /**
     * Has the GPU make a small copy of the camera's current frame, as [transform] turns it, and gives [read] the copy
     * asked for the time before (RGBA, top row first): by then it is done, so nobody waits for the GPU.
     */
    fun small(transform: FloatArray, read: (ByteBuffer) -> Unit) {
        current(idle)
        // Upside down for GL is top row first in memory.
        val turned = transform.copyOf()
        for (i in 0..3) {
            turned[4 + i] = -transform[4 + i]
            turned[12 + i] = transform[12 + i] + transform[4 + i]
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, smallTarget)
        GLES30.glViewport(0, 0, smallWidth, smallHeight)
        GLES30.glUseProgram(smallProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(smallProgram, "transform"), 1, false, turned, 0)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(smallProgram, "third"),
            turned[0] / smallWidth / 3, turned[1] / smallWidth / 3, turned[4] / smallHeight / 3, turned[5] / smallHeight / 3)
        attribute(0, corners)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, smallBuffers[smallCount % 2])
        GLES30.glReadPixels(0, 0, smallWidth, smallHeight, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (smallCount++ > 0) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, smallBuffers[smallCount % 2])
            val bytes = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, smallWidth * smallHeight * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            if (bytes != null) read(bytes)
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        checkGl("small frame")
    }

    /**
     * Times the work of one stabilized frame, off screen: a copy into a stored frame and a warped
     * draw, [width] x [height] each. Reading a pixel back makes the GPU finish. Up to [count] times
     * in ms, while [more] (last time, times so far) says so.
     */
    fun time(width: Int, height: Int, count: Int, more: (Double, Int) -> Boolean): List<Double> {
        current(idle)
        val textures = IntArray(3)
        val buffers = IntArray(3)
        GLES30.glGenTextures(3, textures, 0)
        GLES30.glGenFramebuffers(3, buffers, 0)
        try {
            for (i in 0 until 3) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[i])
                GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height)
                linear(GLES30.GL_TEXTURE_2D)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, buffers[i])
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, textures[i], 0)
                check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "check: framebuffer" }
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }
            GLES30.glViewport(0, 0, width, height)
            GLES30.glUseProgram(warpProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            attribute(0, positions)
            sources.clear()
            sources.put(WarpGrid(width, height, 0.12).also { it.fill(1000.0, 0, 1) { _, c -> c.fill(0.0) } }.source).flip()
            attribute(1, sources)
            val pixel = ByteBuffer.allocateDirect(4)
            val times = ArrayList<Double>()
            while (times.size < count) {
                val begin = System.nanoTime()
                for (pass in 0..1) {
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[pass])
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, buffers[pass + 1])
                    GLES30.glDrawElements(GLES30.GL_TRIANGLES, indices.limit(), GLES30.GL_UNSIGNED_BYTE, indices)
                }
                GLES30.glReadPixels(width / 2, height / 2, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixel)
                times += (System.nanoTime() - begin) / 1e6
                if (!more(times.last(), times.size)) break
            }
            checkGl("check")
            return times
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(3, buffers, 0)
            GLES30.glDeleteTextures(3, textures, 0)
        }
    }

    fun release() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        close()
        closeSmall()
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, idle)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        // The display is shared with the rest of the app: it isn't terminated.
        idle = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        display = EGL14.EGL_NO_DISPLAY
    }

    private fun current(surface: EGLSurface) = checkEgl(EGL14.eglMakeCurrent(display, surface, surface, context), "eglMakeCurrent")

    private fun attribute(index: Int, data: FloatBuffer) {
        GLES30.glEnableVertexAttribArray(index)
        GLES30.glVertexAttribPointer(index, 2, GLES30.GL_FLOAT, false, 0, data)
    }

    private fun linear(target: Int) {
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun program(vertex: String, fragment: String): Int {
        val p = GLES30.glCreateProgram()
        val shaders = listOf(GLES30.GL_VERTEX_SHADER to vertex, GLES30.GL_FRAGMENT_SHADER to fragment).map { (type, code) ->
            GLES30.glCreateShader(type).also {
                GLES30.glShaderSource(it, code)
                GLES30.glCompileShader(it)
                GLES30.glAttachShader(p, it)
            }
        }
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES30.GL_TRUE) {
            "shader: " + GLES30.glGetProgramInfoLog(p) + shaders.joinToString { GLES30.glGetShaderInfoLog(it) }
        }
        shaders.forEach { GLES30.glDeleteShader(it) }
        return p
    }

    private fun checkGl(what: String) {
        val e = GLES30.glGetError()
        check(e == GLES30.GL_NO_ERROR) { "$what: GL error 0x${e.toString(16)}" }
    }

    private fun checkEgl(ok: Boolean, what: String) =
        check(ok) { "$what: EGL error 0x${EGL14.eglGetError().toString(16)}" }

    private fun floats(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a).flip() }

    private companion object {
        const val STORE_VERTEX = """#version 300 es
            layout(location = 0) in vec4 position;
            uniform mat4 transform;
            out vec2 uv;
            void main() {
                gl_Position = position;
                uv = (transform * vec4(position.xy * 0.5 + 0.5, 0.0, 1.0)).xy;
            }"""
        const val STORE_FRAGMENT = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES frame;
            in highp vec2 uv;
            out vec4 color;
            void main() { color = vec4(texture(frame, uv).rgb, 1.0); }"""

        /** One small pixel from nine places in the 6 x 6 it covers, each already the mean of four: no aliasing. */
        const val SMALL_FRAGMENT = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES frame;
            uniform highp vec4 third;
            in highp vec2 uv;
            out vec4 color;
            void main() {
                vec3 sum = vec3(0.0);
                for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++)
                    sum += texture(frame, uv + float(i) * third.xy + float(j) * third.zw).rgb;
                color = vec4(sum / 9.0, 1.0);
            }"""
        const val WARP_VERTEX = """#version 300 es
            layout(location = 0) in vec4 position;
            layout(location = 1) in vec2 source;
            out vec2 uv;
            void main() { gl_Position = position; uv = source; }"""
        const val WARP_FRAGMENT = """#version 300 es
            precision mediump float;
            uniform highp sampler2D frame;
            in highp vec2 uv;
            out vec4 color;
            void main() { color = vec4(texture(frame, uv).rgb, 1.0); }"""
    }
}
