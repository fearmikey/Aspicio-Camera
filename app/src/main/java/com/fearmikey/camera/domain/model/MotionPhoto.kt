package com.fearmikey.camera.domain.model

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Motion photos: a JPEG with a short MP4 at its end, in Google's Motion Photo format 1.0
 * (developer.android.com/media/platform/motion-photo-format). The XMP says that there is a video
 * (`GCamera:MotionPhoto`), where in it the photo was taken and, in the `Container:Directory`, how
 * long the items behind the picture are. An Ultra HDR photo has such a directory already: the
 * video's item goes behind its gain map's.
 *
 * The photo is saved first and the clip ends later, so this works in two steps: [reserve] gives
 * the photo an XMP segment with free room while it is saved, and [attach] later puts the video
 * behind the finished file and fills that room in. Nothing in the file moves or is rewritten, so
 * an app killed halfway leaves a photo that opens like any other. Pure Kotlin, unit-tested in
 * MotionPhotoTest.
 */
object MotionPhoto {

    /** Free room for what [attach] adds to the XMP. */
    private const val ROOM = 1536
    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val CAMERA_NS = "http://ns.google.com/photos/1.0/camera/"
    private const val CONTAINER_NS = "http://ns.google.com/photos/1.0/container/"
    private const val ITEM_NS = "http://ns.google.com/photos/1.0/container/item/"

    /**
     * Whether the viewfinder is recorded for clips: the setting is on, in Photo mode, and the
     * shutter takes one plain photo. HDR, RAW + JPEG and Auto Night use the camera for themselves.
     */
    fun records(prefs: UserPreferences, mode: CameraMode, isFrontCamera: Boolean): Boolean =
        prefs.motionPhoto && mode == CameraMode.PHOTO &&
            ModeCapabilities.pipelineFor(mode, isFrontCamera, prefs) == CapturePipeline.PHOTO

    /** The file name of a motion photo ends in MP: galleries look for that before they read the file. */
    fun fileName(name: String): String {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        return if (base.endsWith(".MP")) name else "$base.MP" + name.substring(dot)
    }

    /** [jpeg] with room for [attach], or null when it can't become a motion photo; the picture, its EXIF and its gain map stay as they are. */
    fun reserve(jpeg: ByteArray): ByteArray? {
        val segments = JpegSplice.headerSegments(jpeg) ?: return null
        val old = segments.firstOrNull { isXmp(jpeg, it) }
        val packet = old?.let { xmpText(jpeg, it) } ?: EMPTY_PACKET
        withVideo(packet, Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong()) ?: return null
        val at = old?.start ?: DynamicDepth.metadataInsertOffset(jpeg) ?: return null
        // The index of a gain map counts from its own place: nothing may grow between the two.
        if (segments.any { it.start < at && it.marker == 0xE2 && startsWith(jpeg, it.start + 4, "MPF\u0000") }) return null
        val text = packet.toByteArray(Charsets.UTF_8)
        val segment = segment(text, text.size + ROOM) ?: return null
        val rest = old?.end ?: at
        val out = ByteArray(at + segment.size + jpeg.size - rest)
        jpeg.copyInto(out, 0, 0, at)
        segment.copyInto(out, at)
        jpeg.copyInto(out, at + segment.size, rest, jpeg.size)
        return out
    }

    /**
     * Puts [clip] behind the photo (saved with [reserve]) that [read] and [file] are open on.
     * [photoAtUs]: when in the clip the photo was taken. False, with the photo as it was, when it
     * has no room for it; also as it was when this throws.
     */
    fun attach(read: FileChannel, file: FileChannel, clip: File, photoAtUs: Long): Boolean {
        val length = clip.length()
        read.position(0)
        val header = JpegSplice.readHeader(java.nio.channels.Channels.newInputStream(read).buffered()) ?: return false
        // readHeader stops at the picture, where headerSegments wants to see it start.
        val segments = JpegSplice.headerSegments(header + byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 0)) ?: return false
        val old = segments.firstOrNull { isXmp(header, it) } ?: return false
        val text = withVideo(xmpText(header, old), length, photoAtUs)?.toByteArray(Charsets.UTF_8) ?: return false
        val segment = segment(text, old.end - old.start - 4 - XMP_HEADER.length) ?: return false
        val size = read.size()
        try {
            clip.inputStream().channel.use { video ->
                var done = 0L
                while (done < length) {
                    val n = file.transferFrom(video, size + done, length - done)
                    if (n <= 0) throw IOException("Clip not written")
                    done += n
                }
            }
            // The video is on storage before the photo says that it has one.
            file.force(true)
            write(file, segment, old.start)
            file.force(true)
        } catch (e: Throwable) {
            runCatching {
                write(file, header.copyOfRange(old.start, old.end), old.start)
                file.truncate(size)
            }
            throw e
        }
        return true
    }

    private fun write(file: FileChannel, bytes: ByteArray, at: Int) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) file.write(buffer, at.toLong() + buffer.position())
    }

    /** The XMP [packet] of a motion photo with a [length] bytes long video at its end; null when it is one already or isn't understood. */
    internal fun withVideo(packet: String, length: Long, photoAtUs: Long): String? {
        if ("MotionPhoto" in packet || "MicroVideo" in packet) return null
        val tag = Regex("<rdf:Description\\b[^>]*>").find(packet) ?: return null
        val attributes = buildString {
            if ("xmlns:GCamera=" !in packet) append(" xmlns:GCamera=\"$CAMERA_NS\"")
            append(" GCamera:MotionPhoto=\"1\" GCamera:MotionPhotoVersion=\"1\"")
            append(" GCamera:MotionPhotoPresentationTimestampUs=\"$photoAtUs\"")
        }
        val container = prefix(packet, CONTAINER_NS)
        val item = prefix(packet, ITEM_NS)
        val closed = tag.value.endsWith("/>")
        val open = tag.value.removeSuffix("/>").removeSuffix(">").trimEnd()
        val before = packet.substring(0, tag.range.first)
        val after = packet.substring(tag.range.last + 1)
        if (container != null && "<$container:Directory" in packet) {
            if (item == null || closed) return null
            val list = after.indexOf("<$container:Directory")
            val end = after.indexOf("</rdf:Seq>", list.coerceAtLeast(0))
            if (list < 0 || end < 0) return null
            return before + open + attributes + ">" + after.substring(0, end) + videoItem(container, item, length) + after.substring(end)
        }
        // A prefix that means something else in this packet can't be used.
        if ((container ?: CONTAINER) != CONTAINER || (item ?: ITEM) != ITEM) return null
        if (container == null && "xmlns:$CONTAINER=" in packet || item == null && "xmlns:$ITEM=" in packet) return null
        val spaces = (if (container == null) " xmlns:$CONTAINER=\"$CONTAINER_NS\"" else "") + (if (item == null) " xmlns:$ITEM=\"$ITEM_NS\"" else "")
        val directory = "<$CONTAINER:Directory><rdf:Seq><rdf:li rdf:parseType=\"Resource\">" +
            "<$CONTAINER:Item $ITEM:Mime=\"image/jpeg\" $ITEM:Semantic=\"Primary\" $ITEM:Length=\"0\" $ITEM:Padding=\"0\"/></rdf:li>" +
            videoItem(CONTAINER, ITEM, length) + "</rdf:Seq></$CONTAINER:Directory>"
        return before + open + attributes + spaces + ">" + directory + (if (closed) "</rdf:Description>" else "") + after
    }

    private const val CONTAINER = "Container"
    private const val ITEM = "Item"

    private val EMPTY_PACKET = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Adobe XMP\">" +
        "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"><rdf:Description rdf:about=\"\"></rdf:Description></rdf:RDF></x:xmpmeta>"

    private fun videoItem(container: String, item: String, length: Long) =
        "<rdf:li rdf:parseType=\"Resource\"><$container:Item $item:Mime=\"video/mp4\" $item:Semantic=\"MotionPhoto\" " +
            "$item:Length=\"$length\" $item:Padding=\"0\"/></rdf:li>"

    private fun prefix(packet: String, namespace: String): String? =
        Regex("xmlns:([\\w.-]+)\\s*=\\s*[\"']" + Regex.escape(namespace) + "[\"']").find(packet)?.groupValues?.get(1)

    /** The APP1 segment with [text], filled up with spaces to [size] bytes; null when it is longer. */
    private fun segment(text: ByteArray, size: Int): ByteArray? {
        val length = 2 + XMP_HEADER.length + size
        if (text.size > size || length > 0xFFFF) return null
        return ByteArray(2 + length) { ' '.code.toByte() }.also { out ->
            out[0] = 0xFF.toByte()
            out[1] = 0xE1.toByte()
            out[2] = (length shr 8).toByte()
            out[3] = length.toByte()
            XMP_HEADER.toByteArray(Charsets.US_ASCII).copyInto(out, 4)
            text.copyInto(out, 4 + XMP_HEADER.length)
        }
    }

    private fun isXmp(jpeg: ByteArray, s: JpegSplice.Segment) = s.marker == 0xE1 && startsWith(jpeg, s.start + 4, XMP_HEADER)

    private fun xmpText(jpeg: ByteArray, s: JpegSplice.Segment) =
        String(jpeg, s.start + 4 + XMP_HEADER.length, s.end - s.start - 4 - XMP_HEADER.length, Charsets.UTF_8).trimEnd(' ', '\u0000')

    private fun startsWith(b: ByteArray, at: Int, prefix: String): Boolean =
        at + prefix.length <= b.size && prefix.indices.all { b[at + it] == prefix[it].code.toByte() }
}
