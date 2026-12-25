package com.fearmikey.camera.domain.model

/**
 * What kind of shot a photo is, for gallery apps. Google Photos reads [specialTypeId] from the
 * XMP property `GCamera:SpecialTypeID` of any photo and can mark its thumbnail with an icon for
 * the type, which it asks the phone's camera app for: without a camera app that supplies one
 * there is no mark. It is written as a list (rdf:Bag): Google Photos also reads a plain
 * attribute, Pixel Camera only the list. Other apps ignore the property. Pure Kotlin,
 * unit-tested in PhotoTypeTest.
 */
enum class PhotoType(val specialTypeId: String) {
    NIGHT("com.google.android.apps.camera.gallery.specialtype.SpecialType-NIGHT"),
    PORTRAIT("com.google.android.apps.camera.gallery.specialtype.SpecialType-PORTRAIT");

    /** The XMP element that carries the type, for inside an rdf:Description. */
    fun xmpElement(): String =
        "<GCamera:SpecialTypeID xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\">" +
            "<rdf:Bag><rdf:li>$specialTypeId</rdf:li></rdf:Bag></GCamera:SpecialTypeID>"

    /** The XMP segment that marks a photo with this type ([PhotoMetadata] puts it behind the EXIF). */
    fun segment(): ByteArray = DynamicDepth.standardXmpSegment(elements = xmpElement())
}
