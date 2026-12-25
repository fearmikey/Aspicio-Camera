package com.fearmikey.camera.domain.model

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Adds the [PhotoType] and the depth images ([DynamicDepth]) to a finished JPEG without risking
 * it: the photo is copied to a file first and streamed back from there with the new segments, so
 * its size doesn't matter for memory, and whatever goes wrong while it is rewritten (also an
 * [OutOfMemoryError]), the copy is put back. [read] and [write] open the photo; [write] empties
 * it. Pure Kotlin, unit-tested in PhotoMetadataTest.
 */
class PhotoMetadata(
    private val read: () -> InputStream?,
    private val write: () -> OutputStream?,
) {

    /**
     * Writes [type] and, with a [depthJpeg], the depth photo's items ([originalJpeg]: the photo
     * without blur) into the photo. [copy] is a scratch file the caller deletes. False when the
     * photo can't carry them ([DynamicDepth.metadataInsertOffset]); it is then left alone, as it
     * is when this throws.
     */
    fun add(copy: File, type: PhotoType?, depthJpeg: ByteArray? = null, originalJpeg: ByteArray? = null): Boolean {
        val segments = when {
            depthJpeg != null -> DynamicDepth.segments(depthJpeg.size, originalJpeg?.size, type)
            type != null -> type.segment()
            else -> return false
        }
        val buffer = ByteArray(BUFFER_SIZE) // one for everything, so putting the photo back needs no new one
        open(read).use { photo -> copy.outputStream().use { photo.copyTo(it, buffer) } }
        val header = copy.inputStream().buffered().use { JpegSplice.readHeader(it) } ?: return false
        val insertAt = DynamicDepth.metadataInsertOffset(header) ?: return false
        try {
            open(write).use { out ->
                out.write(header, 0, insertAt)
                out.write(segments)
                copy.inputStream().use { rest ->
                    rest.channel.position(insertAt.toLong())
                    rest.copyTo(out, buffer)
                }
                if (depthJpeg != null) {
                    originalJpeg?.let { out.write(it) }
                    out.write(depthJpeg)
                }
            }
        } catch (e: Throwable) {
            putBack(copy, buffer, e)
            throw e
        }
        return true
    }

    /** Several tries: what broke the rewrite (memory, most likely) may pass in a moment. */
    private fun putBack(copy: File, buffer: ByteArray, cause: Throwable) {
        repeat(RESTORE_TRIES) {
            try {
                open(write).use { out -> copy.inputStream().use { it.copyTo(out, buffer) } }
                return
            } catch (e: Throwable) {
                if (e !== cause) cause.addSuppressed(e)
            }
        }
    }

    private fun <T> open(stream: () -> T?): T = stream() ?: throw IOException("Can't open the photo")

    private fun InputStream.copyTo(out: OutputStream, buffer: ByteArray) {
        while (true) {
            val n = read(buffer)
            if (n < 0) return
            out.write(buffer, 0, n)
        }
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
        const val RESTORE_TRIES = 3
    }
}
