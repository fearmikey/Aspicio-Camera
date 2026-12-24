package com.fearmikey.camera.domain.stabilizer

import kotlin.math.abs

/**
 * How the finished video picture sits on the phone (back camera): the picture's right, down and
 * into-the-scene directions as signed device axes, and the direction the sensor reads its rows.
 */
class PictureAxes private constructor(
    private val right: IntArray,
    private val down: IntArray,
    /** Rows are read towards this picture direction: (right, down). */
    val readoutRight: Int,
    val readoutDown: Int,
) {
    /**
     * Device rotation (SensorEvent axes: x right, y up, z out of the screen) to rotation around the
     * picture's right, down and forward axes.
     */
    fun toPicture(device: DoubleArray, out: DoubleArray) {
        val x = device[0]
        val y = device[1]
        val z = device[2]
        out[0] = right[0] * x + right[1] * y
        out[1] = down[0] * x + down[1] * y
        out[2] = -z
    }

    override fun toString() = "right=${name(right)} down=${name(down)} rows=($readoutRight,$readoutDown)"

    private fun name(v: IntArray) = if (v[0] != 0) (if (v[0] > 0) "+x" else "-x") else (if (v[1] > 0) "+y" else "-y")

    companion object {
        /**
         * [texture] is the 4x4 matrix (column-major) that maps the output's GL coordinates (origin
         * bottom left) to the camera buffer's (origin top left): SurfaceTexture's transform with
         * CameraX's SurfaceOutput.updateTransformMatrix applied. [sensorOrientation] is
         * SENSOR_ORIENTATION of the back camera.
         */
        fun of(texture: FloatArray, sensorOrientation: Int): PictureAxes {
            val right = snap(texture[0], texture[1])
            val down = snap(-texture[4], -texture[5])
            // The camera buffer's axes on the phone: turned clockwise by the sensor orientation,
            // the buffer is upright on a phone held upright.
            val (bufferX, bufferY) = when (((sensorOrientation % 360) + 360) % 360) {
                90 -> intArrayOf(0, -1) to intArrayOf(-1, 0)
                180 -> intArrayOf(-1, 0) to intArrayOf(0, 1)
                270 -> intArrayOf(0, 1) to intArrayOf(1, 0)
                else -> intArrayOf(1, 0) to intArrayOf(0, -1)
            }
            fun device(v: IntArray) = IntArray(2) { v[0] * bufferX[it] + v[1] * bufferY[it] }
            // Rows run down the buffer (+y): that direction as seen in the picture.
            return PictureAxes(device(right), device(down), readoutRight = right[1], readoutDown = down[1])
        }

        /** For the camera's own buffer as the picture: right along its rows, down along its columns. */
        fun ofBuffer(sensorOrientation: Int): PictureAxes =
            of(FloatArray(16).also { it[0] = 1f; it[5] = -1f; it[10] = 1f; it[13] = 1f; it[15] = 1f }, sensorOrientation)

        private fun snap(x: Float, y: Float) =
            if (abs(x) >= abs(y)) intArrayOf(if (x < 0) -1 else 1, 0) else intArrayOf(0, if (y < 0) -1 else 1)
    }
}
