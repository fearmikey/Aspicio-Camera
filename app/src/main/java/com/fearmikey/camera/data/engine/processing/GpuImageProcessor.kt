package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.opengl.*
import android.util.Log
import androidx.camera.core.ImageProxy
import com.fearmikey.camera.domain.model.PhotoColor
import com.fearmikey.camera.domain.model.PixelBinning
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale

/**
 * Handles GPU-accelerated image processing using OpenGL ES 3.0.
 * Ensures all GL operations happen on a consistent thread context.
 */
class GpuImageProcessor {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var binningProgramId: Int = -1
    private var binning2DProgramId: Int = -1
    /** GL_MAX_TEXTURE_SIZE; 2048 is what OpenGL ES 3.0 guarantees. */
    private var maxTextureSide = 2048
    private var vertexBuffer: FloatBuffer

    init {
        // Standard texture coordinates.
        val vertices = floatArrayOf(
            -1f, -1f, 0f, 0f, 
            1f, -1f, 1f, 0f,  
            -1f, 1f, 0f, 1f,  
            1f, 1f, 1f, 1f    
        )
        vertexBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(vertices)
        vertexBuffer.position(0)
        
        initEGL()
    }

    fun loadBinningShader(vertexSource: String, fragmentOESSource: String, fragment2DSource: String) {
        makeCurrent()
        binningProgramId = createProgram(vertexSource, fragmentOESSource)
        binning2DProgramId = createProgram(vertexSource, fragment2DSource)
        val limit = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, limit, 0)
        if (limit[0] > 0) maxTextureSide = limit[0]
        releaseCurrent()
        android.util.Log.i("GpuImageProcessor", "Largest texture $maxTextureSide")
        android.util.Log.i("GpuImageProcessor", "Shaders loaded: OES=$binningProgramId, 2D=$binning2DProgramId")
    }

    private fun initEGL() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0)

        val surfaceAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], surfaceAttribs, 0)
        android.util.Log.i("GpuImageProcessor", "EGL Initialized")
    }

    private fun makeCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            android.util.Log.e("GpuImageProcessor", "eglMakeCurrent failed")
        }
    }

    private fun releaseCurrent() {
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
    }

    /**
     * The photo of [imageProxy], upright and at most about [PixelBinning.TARGET_PIXELS]; null when
     * the frame can't be read. A JPEG larger than [maxDecodePixels] is already reduced while it is
     * decoded. Throws OutOfMemoryError when not even that fits.
     */
    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    fun performPixelBinning(imageProxy: ImageProxy, rotationDegrees: Int, maxDecodePixels: Long): Bitmap? {
        val input = imageProxyToBitmap(imageProxy, maxDecodePixels)
        if (input == null) {
            Log.e(TAG, "Failed to convert imageProxy to Bitmap (format ${imageProxy.format})")
            return null
        }
        val inputWidth = input.width
        val inputHeight = input.height
        // Scalable Binning: Calculate appropriate factor to reach ~12.5MP super-pixels
        val binFactor = Math.sqrt(inputWidth.toDouble() * inputHeight / PixelBinning.TARGET_PIXELS).coerceAtLeast(1.0)
        val outputWidth = (inputWidth / binFactor).toInt()
        val outputHeight = (inputHeight / binFactor).toInt()
        // The GPU only averages the stored values: the result keeps the frame's color space and
        // (Ultra HDR, same framing) its gain map.
        ImageTags.normalizeDecoded(input)
        Log.i(TAG, "Input: ${ImageTags.describe(input)} of ${imageProxy.width}x${imageProxy.height}, factor ${"%.2f".format(Locale.US, binFactor)}, output ${outputWidth}x$outputHeight")

        if (binning2DProgramId > 0 && PixelBinning.fitsTexture(inputWidth, inputHeight, maxTextureSide)) {
            // Held on a 1x1 stand-in, so the big frame can go once it is on the graphics chip.
            val tags = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).also { ImageTags.carry(input, it) }
            val binned = binOnGpu(input, outputWidth, outputHeight, tags)
            tags.recycle()
            if (binned != null) {
                // On this device, glReadPixels matches the Bitmap coordinate origin.
                // We only need to apply the sensor's mounting rotation (it turns the gain map too).
                val upright = ImageTags.transformed(
                    binned, 0, 0, outputWidth, outputHeight, Matrix().apply { postRotate(rotationDegrees.toFloat()) }, true
                )
                if (upright !== binned) binned.recycle()
                return upright
            }
        }
        Log.w(TAG, "Reducing the photo on the CPU (largest texture $maxTextureSide)")
        val matrix = Matrix().apply {
            postScale(outputWidth.toFloat() / inputWidth, outputHeight.toFloat() / inputHeight)
            postRotate(rotationDegrees.toFloat())
        }
        return ImageTags.transformed(input, 0, 0, inputWidth, inputHeight, matrix, true).also { if (it !== input) input.recycle() }
    }

    /**
     * [input] averaged down to [outputWidth] x [outputHeight], with [tags]' color space and gain
     * map. Recycles [input] on success; null (and [input] untouched) when the graphics chip has
     * no memory for it.
     */
    private fun binOnGpu(input: Bitmap, outputWidth: Int, outputHeight: Int, tags: Bitmap): Bitmap? {
        val textures = IntArray(2)
        val framebuffer = IntArray(1)
        makeCurrent()
        try {
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) Unit // only this photo's errors count
            GLES30.glGenTextures(2, textures, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[1])
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, outputWidth, outputHeight, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, input, 0)
            GLES30.glGenFramebuffers(1, framebuffer, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, textures[1], 0)
            val complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
            val error = GLES30.glGetError()
            if (error != GLES30.GL_NO_ERROR || !complete) {
                Log.w(TAG, "No room on the graphics chip for ${input.width}x${input.height} (error $error)")
                return null
            }
            val inputWidth = input.width
            val inputHeight = input.height
            input.recycle()

            GLES30.glViewport(0, 0, outputWidth, outputHeight)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val programId = binning2DProgramId
            GLES30.glUseProgram(programId)
            val posLoc = GLES30.glGetAttribLocation(programId, "aPosition")
            val texCoordLoc = GLES30.glGetAttribLocation(programId, "aTexCoord")
            val texLoc = GLES30.glGetUniformLocation(programId, "uTexture")
            val sizeLoc = GLES30.glGetUniformLocation(programId, "uTexelSize")

            GLES30.glEnableVertexAttribArray(posLoc)
            GLES30.glEnableVertexAttribArray(texCoordLoc)
            vertexBuffer.position(0)
            GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)
            vertexBuffer.position(2)
            GLES30.glVertexAttribPointer(texCoordLoc, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[0])
            GLES30.glUniform1i(texLoc, 0)
            GLES30.glUniform2f(sizeLoc, 1.0f / inputWidth, 1.0f / inputHeight)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(posLoc)
            GLES30.glDisableVertexAttribArray(texCoordLoc)

            val result = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
            ImageTags.carry(tags, result)
            val buffer = ByteBuffer.allocateDirect(outputWidth * outputHeight * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, outputWidth, outputHeight, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buffer)
            buffer.rewind()
            result.copyPixelsFromBuffer(buffer)
            return result
        } finally {
            GLES30.glDeleteTextures(2, textures, 0)
            GLES30.glDeleteFramebuffers(1, framebuffer, 0)
            releaseCurrent()
        }
    }

    private fun imageProxyToBitmap(image: ImageProxy, maxDecodePixels: Long): Bitmap? {
        return try {
            if (PhotoColor.isJpegFormat(image.format)) {
                // JPEG, or Ultra HDR's JPEG_R: on Android 14+ the decoder attaches the gain map.
                val buffer = image.planes[0].buffer.duplicate().apply { rewind() }
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                decodeJpeg(bytes, image.width, image.height, maxDecodePixels)
            } else if (image.format == android.graphics.ImageFormat.YUV_420_888) {
                // CameraX's converter honors row/pixel strides (the previous manual
                // NV21 packing corrupted images on devices with padded rows).
                image.toBitmap()
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error converting imageProxy to Bitmap", e)
            null
        }
    }

    /** Decodes at the size [PixelBinning] allows, and smaller again if memory runs out. */
    private fun decodeJpeg(bytes: ByteArray, width: Int, height: Int, maxPixels: Long): Bitmap? {
        var sample = PixelBinning.sampleSize(width, height, maxPixels)
        while (true) {
            try {
                return BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size, ImageTags.decodeOptions().apply { inSampleSize = sample }
                )
            } catch (e: OutOfMemoryError) {
                val next = PixelBinning.nextSample(width, height, sample) ?: throw e
                Log.w(TAG, "No memory to decode ${width}x$height at 1/$sample; trying 1/$next")
                sample = next
            }
        }
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = loadShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = loadShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        if (vertexShader == 0 || fragmentShader == 0) return 0
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vertexShader)
        GLES30.glAttachShader(program, fragmentShader)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            android.util.Log.e("GpuImageProcessor", "Program link error: " + GLES30.glGetProgramInfoLog(program))
            return 0
        }
        return program
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, shaderCode)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            android.util.Log.e("GpuImageProcessor", "Shader compile error: " + GLES30.glGetShaderInfoLog(shader))
            return 0
        }
        return shader
    }

    /** Destroys the EGL context. Only call when the processor is no longer used. */
    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
    }

    private companion object {
        const val TAG = "GpuImageProcessor"
    }
}
