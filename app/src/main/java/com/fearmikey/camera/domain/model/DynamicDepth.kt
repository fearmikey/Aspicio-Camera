package com.fearmikey.camera.domain.model

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * "Editable blur" (once "Save depth for other apps"): Portrait photos written as Android's Dynamic Depth 1.0 depth
 * photos (the format the camera framework's DEPTH_JPEG output uses, read by galleries such as
 * Google Photos to change the blur afterwards). The file stays a normal JPEG: the blurred photo
 * is the primary image every viewer shows; the unblurred photo (Image "Original") and the depth
 * map follow it, appended after the JPEG's end and listed in the XMP container directory.
 *
 * Layout written by [embed], following AOSP's DepthPhotoProcessor / libdynamic_depth:
 * - a standard XMP APP1 segment with the [PhotoType] and `xmpNote:HasExtendedXMP` (the MD5 of the
 *   extended packet, as libdynamic_depth readers look for the Device element only there);
 * - extended XMP APP1 segment(s) with the Device element: Profile DepthPhoto (camera 0),
 *   Container directory (Primary, Original, Depth items), Camera 0 with its Image and DepthMap;
 * - after the primary JPEG's EOI: the original JPEG, then the depth JPEG, tightly packed.
 *
 * The depth is the Depth Anything V2 relative disparity Portrait already computes (no metric
 * distance), so [DEPTH_UNITS] is "None" and [NEAR]/[FAR] are nominal: the map is RangeInverse
 * encoded, which is linear in disparity, so what the encoding keeps is exactly the relative
 * depth order and spacing the network gave.
 *
 * Pure Kotlin (no Android types), unit-tested in DynamicDepthTest.
 */
object DynamicDepth {

    /** The depth map's short side: the depth network's own resolution (518 px input). */
    const val DEPTH_SHORT_SIDE = 518

    /** Nominal range of the RangeInverse encoding (units "None": relative depth only). */
    const val NEAR = 1.0
    const val FAR = 10.0
    const val DEPTH_UNITS = "None"

    const val PRIMARY_URI = "primary_image"
    const val ORIGINAL_URI = "aspicio/original"
    const val DEPTH_URI = "aspicio/depthmap"
    const val SOFTWARE = "Aspicio Camera"

    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/"
    private const val XMP_EXTENSION_HEADER = "http://ns.adobe.com/xmp/extension/"
    /** Max payload of one extended XMP APP1 segment (libdynamic_depth: XmpConst::ExtendedMaxBufferSize). */
    private const val EXTENDED_MAX_SEGMENT = 65458

    /** Depth map size for a [width] x [height] photo: same shape, short side [DEPTH_SHORT_SIDE] (never larger than the photo). */
    fun depthSize(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val short = minOf(width, height)
        if (short <= DEPTH_SHORT_SIDE) return width to height
        val scale = DEPTH_SHORT_SIDE.toDouble() / short
        return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
    }

    /**
     * 8-bit RangeInverse depth from relative disparity (larger = nearer, any scale and offset):
     * the nearest value maps to 0, the farthest to 255, linearly in disparity, as AOSP's
     * DepthPhotoProcessor quantizes floor(dn * 255). The range is taken between the
     * [clipFraction] and 1 - [clipFraction] quantiles so a few stray pixels don't flatten the
     * rest. Null when the map holds no usable range (flat, empty or not finite).
     */
    fun quantize(disparity: FloatArray, clipFraction: Double = 0.005): ByteArray? {
        var n = 0
        val sorted = FloatArray(disparity.size)
        for (v in disparity) if (v.isFinite()) sorted[n++] = v
        if (n < 2) return null
        val finite = sorted.copyOf(n)
        finite.sort()
        val lo = finite[((n - 1) * clipFraction).toInt()]
        val hi = finite[((n - 1) * (1 - clipFraction)).toInt()]
        if (!(hi - lo > 1e-6f * maxOf(1f, kotlin.math.abs(hi)))) return null
        val range = hi - lo
        return ByteArray(disparity.size) { i ->
            val v = disparity[i]
            val d = if (v.isFinite()) v.coerceIn(lo, hi) else lo // unknown -> far
            val dn = (hi - d) / range // 0 = near, 1 = far
            floor(dn * 255.0).toInt().coerceIn(0, 255).toByte()
        }
    }

    /** The Dynamic Depth Device element (the extended XMP packet). */
    fun deviceXmp(depthJpegLength: Int, originalJpegLength: Int?): String {
        val hasOriginal = originalJpegLength != null
        val items = buildString {
            append(item("image/jpeg", 0, PRIMARY_URI))
            if (originalJpegLength != null) append(item("image/jpeg", originalJpegLength, ORIGINAL_URI))
            append(item("image/jpeg", depthJpegLength, DEPTH_URI))
        }
        val imageSemantic = if (hasOriginal) "Original" else "Primary"
        val imageUri = if (hasOriginal) ORIGINAL_URI else PRIMARY_URI
        return """<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP">
  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
    <rdf:Description rdf:about=""
        xmlns:Device="http://ns.google.com/photos/dd/1.0/device/"
        xmlns:Container="http://ns.google.com/photos/dd/1.0/container/"
        xmlns:Item="http://ns.google.com/photos/dd/1.0/item/"
        xmlns:Profile="http://ns.google.com/photos/dd/1.0/profile/"
        xmlns:Camera="http://ns.google.com/photos/dd/1.0/camera/"
        xmlns:Image="http://ns.google.com/photos/dd/1.0/image/"
        xmlns:DepthMap="http://ns.google.com/photos/dd/1.0/depthmap/">
      <Device:Container rdf:parseType="Resource">
        <Container:Directory>
          <rdf:Seq>
$items          </rdf:Seq>
        </Container:Directory>
      </Device:Container>
      <Device:Profiles>
        <rdf:Seq>
          <rdf:li>
            <Device:Profile Profile:Type="DepthPhoto">
              <Profile:CameraIndices>
                <rdf:Seq>
                  <rdf:li>0</rdf:li>
                </rdf:Seq>
              </Profile:CameraIndices>
            </Device:Profile>
          </rdf:li>
        </rdf:Seq>
      </Device:Profiles>
      <Device:Cameras>
        <rdf:Seq>
          <rdf:li>
            <Device:Camera Camera:Trait="Physical">
              <Camera:Image Image:ItemSemantic="$imageSemantic" Image:ItemURI="$imageUri"/>
              <Camera:DepthMap DepthMap:ItemSemantic="Depth" DepthMap:Format="RangeInverse" DepthMap:Units="$DEPTH_UNITS" DepthMap:Near="${num(NEAR)}" DepthMap:Far="${num(FAR)}" DepthMap:DepthURI="$DEPTH_URI" DepthMap:MeasureType="OpticalAxis" DepthMap:Software="$SOFTWARE"/>
            </Device:Camera>
          </rdf:li>
        </rdf:Seq>
      </Device:Cameras>
    </rdf:Description>
  </rdf:RDF>
</x:xmpmeta>
"""
    }

    /** A standard XMP packet whose only content is [attributes] (with their namespaces). */
    internal fun standardXmp(attributes: String): String = """<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP">
  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
    <rdf:Description rdf:about="" $attributes/>
  </rdf:RDF>
</x:xmpmeta>
"""

    /** 32 uppercase hex digits of the MD5 of [packet], the XMP extension GUID. */
    fun guid(packet: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(packet).joinToString("") { String.format(Locale.US, "%02X", it) }

    /**
     * [primaryJpeg] (the blurred photo, EXIF already written) with the Dynamic Depth metadata
     * inserted after its leading APP0/APP1 segments and [originalJpeg] (optional) and
     * [depthJpeg] appended after its end. Null when [primaryJpeg] isn't a JPEG this can extend
     * safely: not starting with SOI, truncated segments, or already carrying XMP (another
     * feature's metadata would need merging). The standard packet points at the extended one and
     * names the [type] of photo.
     */
    fun embed(primaryJpeg: ByteArray, depthJpeg: ByteArray, originalJpeg: ByteArray?, type: PhotoType? = null): ByteArray? {
        val insertAt = metadataInsertOffset(primaryJpeg) ?: return null
        val extended = deviceXmp(depthJpeg.size, originalJpeg?.size).toByteArray(Charsets.UTF_8)
        val guid = guid(extended)
        val link = "xmlns:xmpNote=\"http://ns.adobe.com/xmp/note/\" xmpNote:HasExtendedXMP=\"$guid\""
        val standard = standardXmp(listOfNotNull(link, type?.xmpAttributes()).joinToString(" "))
        val out = ByteArrayOutputStream(primaryJpeg.size + extended.size + depthJpeg.size + (originalJpeg?.size ?: 0) + 1024)
        out.write(primaryJpeg, 0, insertAt)
        writeStandardXmp(out, standard)
        val extHeader = XMP_EXTENSION_HEADER.toByteArray(Charsets.US_ASCII) + byteArrayOf(0) + guid.toByteArray(Charsets.US_ASCII)
        val chunk = EXTENDED_MAX_SEGMENT - extHeader.size - 8
        var offset = 0
        while (offset < extended.size) {
            val n = minOf(chunk, extended.size - offset)
            val payload = ByteArrayOutputStream(n + 8)
            writeInt(payload, extended.size)
            writeInt(payload, offset)
            payload.write(extended, offset, n)
            writeSegment(out, 0xE1, extHeader, payload.toByteArray())
            offset += n
        }
        out.write(primaryJpeg, insertAt, primaryJpeg.size - insertAt)
        if (originalJpeg != null) out.write(originalJpeg)
        out.write(depthJpeg)
        return out.toByteArray()
    }

    /**
     * Where new APPn segments go: after SOI and any APP0 (JFIF) / APP1 (EXIF) segments at the
     * start, as XMP readers expect it next to the EXIF block. Null if [jpeg] isn't a JPEG or
     * already has a standard XMP segment.
     */
    internal fun metadataInsertOffset(jpeg: ByteArray): Int? {
        if (jpeg.size < 4 || u8(jpeg, 0) != 0xFF || u8(jpeg, 1) != 0xD8) return null
        var pos = 2
        var insertAt = 2
        while (pos + 4 <= jpeg.size && u8(jpeg, pos) == 0xFF) {
            val marker = u8(jpeg, pos + 1)
            if (marker == 0xDA || marker == 0xD9) break // start of scan / end: stop
            val length = (u8(jpeg, pos + 2) shl 8) or u8(jpeg, pos + 3)
            if (length < 2 || pos + 2 + length > jpeg.size) return null
            if (marker == 0xE1 && startsWith(jpeg, pos + 4, XMP_HEADER.toByteArray(Charsets.US_ASCII))) return null
            pos += 2 + length
            if (marker == 0xE0 || marker == 0xE1) insertAt = pos
        }
        return insertAt
    }

    private fun item(mime: String, length: Int, uri: String) =
        "            <rdf:li>\n              <Container:Item Item:Mime=\"$mime\" Item:Length=\"$length\" Item:DataURI=\"$uri\"/>\n            </rdf:li>\n"

    private fun num(v: Double) = String.format(Locale.US, "%.6f", v)

    internal fun writeStandardXmp(out: ByteArrayOutputStream, packet: String) =
        writeSegment(out, 0xE1, XMP_HEADER.toByteArray(Charsets.US_ASCII) + byteArrayOf(0), packet.toByteArray(Charsets.UTF_8))

    private fun writeSegment(out: ByteArrayOutputStream, marker: Int, header: ByteArray, payload: ByteArray) {
        val length = 2 + header.size + payload.size
        require(length <= 0xFFFF) { "APP segment too large: $length" }
        out.write(0xFF)
        out.write(marker)
        out.write(length shr 8)
        out.write(length and 0xFF)
        out.write(header)
        out.write(payload)
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Int) {
        out.write(v ushr 24 and 0xFF)
        out.write(v ushr 16 and 0xFF)
        out.write(v ushr 8 and 0xFF)
        out.write(v and 0xFF)
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun startsWith(b: ByteArray, at: Int, prefix: ByteArray): Boolean =
        at + prefix.size <= b.size && prefix.indices.all { b[at + it] == prefix[it] }
}
