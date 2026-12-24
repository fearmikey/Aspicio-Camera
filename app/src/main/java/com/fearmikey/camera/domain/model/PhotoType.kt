package com.fearmikey.camera.domain.model

/**
 * What kind of shot a photo is, for gallery apps. Google Photos reads [specialTypeId] from the
 * XMP property `GCamera:SpecialTypeID` of any photo and can mark its thumbnail with an icon for
 * the type, which it asks the phone's camera app for: without a camera app that supplies one
 * there is no mark. The icon itself hasn't been seen on a phone yet. Other apps ignore the
 * property. Pure Kotlin, unit-tested in PhotoTypeTest.
 */
enum class PhotoType(val specialTypeId: String) {
    NIGHT("com.google.android.apps.camera.gallery.specialtype.SpecialType-NIGHT"),
    PORTRAIT("com.google.android.apps.camera.gallery.specialtype.SpecialType-PORTRAIT");

    /** The XMP attributes that carry the type, for an rdf:Description element. */
    fun xmpAttributes(): String =
        "xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" GCamera:SpecialTypeID=\"$specialTypeId\""

    /** The XMP segment that marks a photo with this type ([PhotoMetadata] puts it behind the EXIF). */
    fun segment(): ByteArray = DynamicDepth.standardXmpSegment(xmpAttributes())
}
