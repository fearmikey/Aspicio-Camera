package com.fearmikey.camera.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.util.Random
import java.util.zip.ZipFile

class NightTestZipTest {
    @get:Rule val folder = TemporaryFolder()

    private val width = 64
    private val height = 48

    /** A dark frame: noise of [levels] values on a faint gradient. */
    private fun frame(seed: Long, levels: Int = 4): ByteArray {
        val random = Random(seed)
        return ByteArray(NightTestZip.i420Size(width, height)) { i ->
            if (i < width * height) (i / width / 8 + random.nextInt(levels)).toByte() else (126 + random.nextInt(4)).toByte()
        }
    }

    @Test
    fun frames_comeBackExactly() {
        val any = ByteArray(NightTestZip.i420Size(width, height)).also { Random(3).nextBytes(it) }
        for (data in listOf(frame(1), any)) {
            val packed = NightTestZip.encode(data, width, height, Int.MAX_VALUE)!!
            assertArrayEquals(data, NightTestZip.decode(packed, width, height))
        }
        assertTrue(NightTestZip.encode(frame(1), width, height, Int.MAX_VALUE)!!.size < width * height * 3 / 2 / 2)
        assertNull(NightTestZip.encode(any, width, height, 1000))
    }

    @Test
    fun nextShot_keepsFilesStillBeingWritten() {
        val writing = setOf("night_20261225_201124")
        for (end in listOf(".zip.tmp", ".raw.tmp", ".series.raw.tmp")) {
            assertEquals(false, NightTestZip.isLeftover("night_20261225_201124$end", writing))
            assertEquals(true, NightTestZip.isLeftover("night_20261225_190000$end", writing))
        }
        assertEquals(false, NightTestZip.isLeftover("other.zip.tmp", emptySet()))
    }

    @Test
    fun planes_arePackedWithoutPadding_inEveryLayout() {
        val data = frame(2, levels = 200)
        val luma = width * height
        val chroma = luma / 4
        val stride = width + 16
        val y = ByteBuffer.allocateDirect(stride * height)
        for (r in 0 until height) for (c in 0 until width) y.put(r * stride + c, data[r * width + c])
        for (step in 1..2) {
            // Like a camera: with interleaved chroma both planes end right after their last value.
            val size = stride * (height / 2 - 1) + (width / 2 - 1) * step + 1
            val u = ByteBuffer.allocateDirect(size)
            val v = ByteBuffer.allocateDirect(size)
            for (r in 0 until height / 2) for (c in 0 until width / 2) {
                u.put(r * stride + c * step, data[luma + r * width / 2 + c])
                v.put(r * stride + c * step, data[luma + chroma + r * width / 2 + c])
            }
            val out = ByteArray(data.size)
            NightTestZip.pack(y, u, v, stride, stride, step, width, height, out)
            assertArrayEquals("pixel stride $step", data, out)
            val crop = NightTestSeries.Crop(10, 6, 24, 16)
            val part = NightTestZip.packCrop(y, u, v, stride, stride, step, crop)
            assertEquals(NightTestZip.i420Size(24, 16), part.size)
            for (r in 0 until 16) for (c in 0 until 24) assertEquals(data[(r + 6) * width + c + 10], part[r * 24 + c])
            for (r in 0 until 8) for (c in 0 until 12) {
                assertEquals(data[luma + (r + 3) * width / 2 + c + 5], part[24 * 16 + r * 12 + c])
                assertEquals(data[luma + chroma + (r + 3) * width / 2 + c + 5], part[24 * 16 + 96 + r * 12 + c])
            }
        }
    }

    @Test
    fun zip_staysWithinItsSize() {
        val file = folder.newFile("t.zip")
        val asked = mutableListOf<Int>()
        val stored = mutableListOf<String>()
        val limit = 6_000L
        NightTestZip(file, width, height, jpeg = { nv21, quality ->
            assertEquals(NightTestZip.i420Size(width, height), nv21.size)
            asked += quality
            ByteArray(quality * 10)
        }, maxFrameBytes = limit).use { zip ->
            for (i in 0 until 6) stored += zip.addFrame(i, frame(i.toLong(), levels = 250), remaining = 6 - i)
            zip.add("info.txt", "hello".toByteArray())
        }
        // Noise that doesn't compress: JPEGs, at the best quality that fits a sixth of the limit.
        assertTrue(stored.toString(), stored.all { "jpeg 95" in it })
        assertEquals(List(6) { 95 }, asked)
        ZipFile(file).use { zip ->
            assertEquals(7, zip.size())
            assertEquals("hello", zip.getInputStream(zip.getEntry("info.txt")).readBytes().decodeToString())
        }
        assertTrue(file.length() < limit + 2_000)
    }

    @Test
    fun frames_thatDontFitAtAll_areLeftOut() {
        val zip = NightTestZip(folder.newFile("u.zip"), width, height, jpeg = { _, _ -> ByteArray(900) }, maxFrameBytes = 1_000L)
        zip.use {
            assertTrue(it.addFrame(0, frame(0, levels = 250), remaining = 2).startsWith("frame_00.jpg"))
            assertEquals("left out, no room", it.addFrame(1, frame(1, levels = 250), remaining = 1))
        }
    }

    @Test
    fun nv21_hasVFirst() {
        val out = NightTestZip.toNv21(byteArrayOf(1, 2, 3, 4, /* U */ 5, /* V */ 6), 2, 2)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 6, 5), out)
    }
}
