package com.fearmikey.camera.data.repository

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.location.Location
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import com.fearmikey.camera.domain.model.DynamicDepth
import com.fearmikey.camera.domain.model.PhotoType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single place that writes processed images to MediaStore (DCIM/Camera).
 * Files are inserted as pending so galleries never see half-written JPEGs, and
 * basic EXIF (date, camera model, optional GPS) is written afterwards.
 */
class MediaSaver(private val context: Context) {

    /**
     * [userComment]: optional EXIF user comment (Portrait's capture note).
     * [takenAt]: when the photo was taken (epoch ms), used for the file name, MediaStore's
     * DATE_TAKEN and the EXIF dates. Photos finished in the background should pass their shutter
     * time, or galleries order them by when they were saved.
     * [depth]: Portrait's "Editable blur" (depth map + unblurred photo), written as
     * Dynamic Depth after the EXIF ([DynamicDepth.embed]); the photo is saved without it if
     * that fails.
     * [type]: Night and Portrait photos are marked as such for gallery apps.
     * [exif]: further EXIF attributes (ExifInterface tag to value), e.g. the exposure.
     */
    fun saveJpeg(
        bitmap: Bitmap,
        prefix: String,
        location: Location? = null,
        quality: Int = 95,
        userComment: String? = null,
        takenAt: Long = System.currentTimeMillis(),
        depth: DepthAttachment? = null,
        exif: Map<String, String> = emptyMap(),
        type: PhotoType? = null,
    ): Uri? {
        val now = takenAt
        val name = "${prefix}_" + FILE_DATE.format(Date(now))
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.MediaColumns.DATE_TAKEN, now)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri, "wt")?.use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    throw IllegalStateException("JPEG compression failed")
                }
            } ?: throw IllegalStateException("Unable to open output stream")
            writeExif(uri, now, location, userComment, exif)
            if (type != null || depth != null) embedMetadata(uri, type, depth)
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save $name", e)
            resolver.delete(uri, null, null)
            null
        }
    }

    /** The extra images of a depth photo: the depth map and (optionally) the unblurred original, both JPEG. */
    class DepthAttachment(val depthJpeg: ByteArray, val originalJpeg: ByteArray?)

    /**
     * Adds to the saved JPEG at [uri] (still pending, so no gallery reads it half-written) what
     * gallery apps look for: the [type] of photo and, for Portrait, the Dynamic Depth images. The
     * plain photo stays when that fails, and a photo that can't carry [depth] still gets its type.
     */
    private fun embedMetadata(uri: Uri, type: PhotoType?, depth: DepthAttachment?) {
        try {
            val resolver = context.contentResolver
            val primary = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            val withDepth = depth?.let {
                try {
                    DynamicDepth.embed(primary, it.depthJpeg, it.originalJpeg, type)
                } catch (e: OutOfMemoryError) {
                    Log.w(TAG, "Depth not saved: not enough memory")
                    null
                }
            }
            val out = withDepth ?: type?.tag(primary)
            if (out == null) {
                Log.w(TAG, "Photo type and depth not saved: the photo can't carry more metadata")
                return
            }
            try {
                resolver.openOutputStream(uri, "wt")?.use { it.write(out) }
            } catch (e: Exception) {
                // Put the plain photo back rather than leave a cut-off file.
                resolver.openOutputStream(uri, "wt")?.use { it.write(primary) }
                throw e
            }
            if (withDepth != null) {
                Log.i(
                    TAG,
                    "Dynamic Depth saved: photo ${primary.size} B + original ${depth.originalJpeg?.size ?: 0} B " +
                        "+ depth ${depth.depthJpeg.size} B = ${out.size} B"
                )
            }
            Log.i(TAG, "Photo type: ${type ?: "none"}")
        } catch (e: Exception) {
            Log.w(TAG, "Photo type and depth not saved: ${e.message}")
        }
    }

    /** Builds MediaStore values for a new photo written by CameraX itself. */
    fun newPhotoValues(prefix: String = "IMG"): ContentValues = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_" + FILE_DATE.format(Date()))
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_PATH)
    }

    /** Builds MediaStore values for a new video. */
    fun newVideoValues(prefix: String = "VID"): ContentValues = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_" + FILE_DATE.format(Date()))
        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
        put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_PATH)
    }

    private fun writeExif(uri: Uri, timestamp: Long, location: Location?, userComment: String?, extra: Map<String, String>) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                val date = EXIF_DATE.format(Date(timestamp))
                exif.setAttribute(ExifInterface.TAG_DATETIME, date)
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, date)
                exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, date)
                // EXIF dates have whole seconds; galleries use the sub-second tags to order
                // photos taken within the same second (e.g. a Portrait pair and the next shot).
                val subSec = String.format(Locale.US, "%03d", timestamp % 1000)
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME, subSec)
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, subSec)
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, subSec)
                exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                if (userComment != null) exif.setAttribute(ExifInterface.TAG_USER_COMMENT, userComment)
                extra.forEach { (tag, value) -> exif.setAttribute(tag, value) }
                if (location != null) writeGps(exif, location)
                exif.saveAttributes()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to write EXIF: ${e.message}")
        }
    }

    private fun writeGps(exif: ExifInterface, location: Location) {
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, toDms(location.latitude))
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (location.latitude >= 0) "N" else "S")
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, toDms(location.longitude))
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (location.longitude >= 0) "E" else "W")
        if (location.hasAltitude()) {
            val alt = location.altitude
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, "${(kotlin.math.abs(alt) * 100).toLong()}/100")
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, if (alt >= 0) "0" else "1")
        }
        val utc = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = location.time
        }
        exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, GPS_DATE.format(utc.time))
        exif.setAttribute(
            ExifInterface.TAG_GPS_TIMESTAMP,
            "${utc.get(java.util.Calendar.HOUR_OF_DAY)}/1,${utc.get(java.util.Calendar.MINUTE)}/1,${utc.get(java.util.Calendar.SECOND)}/1"
        )
    }

    /** Decimal degrees to the EXIF rational "deg/1,min/1,sec*1000/1000" form. */
    private fun toDms(value: Double): String {
        var v = kotlin.math.abs(value)
        val deg = v.toInt()
        v = (v - deg) * 60
        val min = v.toInt()
        val sec = ((v - min) * 60 * 1000).toLong()
        return "$deg/1,$min/1,$sec/1000"
    }

    companion object {
        private const val TAG = "MediaSaver"
        private val GPS_DATE = SimpleDateFormat("yyyy:MM:dd", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        const val RELATIVE_PATH = "DCIM/Camera"
        private val FILE_DATE = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        private val EXIF_DATE = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
    }
}
