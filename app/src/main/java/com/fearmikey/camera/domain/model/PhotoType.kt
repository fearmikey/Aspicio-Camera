package com.fearmikey.camera.domain.model

import java.io.ByteArrayOutputStream

/**
 * What kind of shot a photo is, for gallery apps. Google Photos reads [specialTypeId] from the
 * XMP property `GCamera:SpecialTypeID` of any photo and marks its thumbnail with the icon the
 * phone's camera app has for that type (on a Pixel a moon for [NIGHT]); phones whose camera app
 * doesn't know the type show no mark. Other apps ignore it. Pure Kotlin, unit-tested in PhotoTypeTest.
 */
enum class PhotoType(val specialTypeId: String) {
    NIGHT("com.google.android.apps.camera.gallery.specialtype.SpecialType-NIGHT"),
    PORTRAIT("com.google.android.apps.camera.gallery.specialtype.SpecialType-PORTRAIT");

    /** The XMP attributes that carry the type, for an rdf:Description element. */
    fun xmpAttributes(): String =
        "xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" GCamera:SpecialTypeID=\"$specialTypeId\""

    /**
     * [jpeg] with this type in a standard XMP segment after its EXIF; nothing else changes. Null
     * when it isn't a JPEG that can be extended safely (see [DynamicDepth.metadataInsertOffset]).
     */
    fun tag(jpeg: ByteArray): ByteArray? {
        val insertAt = DynamicDepth.metadataInsertOffset(jpeg) ?: return null
        val out = ByteArrayOutputStream(jpeg.size + 1024)
        out.write(jpeg, 0, insertAt)
        DynamicDepth.writeStandardXmp(out, DynamicDepth.standardXmp(xmpAttributes()))
        out.write(jpeg, insertAt, jpeg.size - insertAt)
        return out.toByteArray()
    }
}
