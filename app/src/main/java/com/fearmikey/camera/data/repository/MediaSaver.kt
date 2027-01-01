package com.fearmikey.camera.data.repository

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.location.Location
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.fearmikey.camera.domain.model.CardProblem
import com.fearmikey.camera.domain.model.MediaKind
import com.fearmikey.camera.domain.model.MotionPhoto
import com.fearmikey.camera.domain.model.PhotoMetadata
import com.fearmikey.camera.domain.model.PhotoType
import com.fearmikey.camera.domain.model.SaveFolders
import com.fearmikey.camera.domain.model.SaveStorage
import com.fearmikey.camera.domain.model.SaveTarget
import com.fearmikey.camera.domain.model.SdCard
import com.fearmikey.camera.domain.model.exifOrientation
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single place that writes processed images to MediaStore, in the folder chosen in the settings
 * for the kind of file ([saveFolders], asked as each save starts; DCIM/Camera by default).
 * With the SD card chosen, a file that can't be written there is saved to the phone instead, and
 * [onCardProblem] (any thread) says so.
 * Files are inserted as pending so galleries never see half-written JPEGs, and
 * basic EXIF (date, camera model, optional GPS) is written afterwards.
 */
class MediaSaver(
    private val context: Context,
    private val saveFolders: () -> SaveFolders = { SaveFolders() },
    private val onCardProblem: (CardProblem) -> Unit = {},
) {

    /** RELATIVE_PATH on the [card] or the phone (null) for a new photo or video of this [kind]; another folder when a file sits where the chosen one would go. */
    private fun relativePath(kind: MediaKind, card: SdCard?): String {
        val folders = saveFolders()
        @Suppress("DEPRECATION") // only looked at; saving goes through MediaStore
        val root = if (card != null) SdCards.directory(context, card.volume) else Environment.getExternalStorageDirectory()
        val folder = folders.usableFolder(kind) { File(root, it.relativePath).isFile }
        val chosen = folders.folderFor(kind)
        if (folder != chosen) Log.w(TAG, "${chosen.relativePath} is a file: saving to ${folder.relativePath}")
        return folder.relativePath
    }

    /**
     * [kind]: what the photo is, which decides its folder.
     * [userComment]: optional EXIF user comment (Portrait's capture note).
     * [takenAt]: when the photo was taken (epoch ms), used for the file name, MediaStore's
     * DATE_TAKEN and the EXIF dates. Photos finished in the background should pass their shutter
     * time, or galleries order them by when they were saved.
     * [depth]: Portrait's "Editable blur" (depth map + unblurred photo), written as
     * Dynamic Depth after the EXIF ([PhotoMetadata]); the photo is saved without it if
     * that fails.
     * [type]: Night and Portrait photos are marked as such for gallery apps.
     * [exif]: further EXIF attributes (ExifInterface tag to value), e.g. the exposure.
     */
    fun saveJpeg(
        bitmap: Bitmap,
        kind: MediaKind,
        prefix: String,
        location: Location? = null,
        quality: Int = 95,
        userComment: String? = null,
        takenAt: Long = System.currentTimeMillis(),
        depth: DepthAttachment? = null,
        exif: Map<String, String> = emptyMap(),
        type: PhotoType? = null,
        /** Clockwise turn left to the EXIF orientation: [bitmap] isn't upright (no memory to turn it). */
        rotationDegrees: Int = 0,
        /** Leaves room in the photo for [attachClip] and names it as a motion photo. */
        clipFollows: Boolean = false,
    ): Uri? {
        val now = takenAt
        return saveImage(kind, newPhotoValues(prefix, now, clipFollows)) { uri ->
            output(uri) { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    throw IllegalStateException("JPEG compression failed")
                }
            }
            writeExif(uri, now, location, userComment, rotationDegrees = rotationDegrees, extra = exif)
            if (type != null || depth != null) embedMetadata(uri, type, depth)
            if (clipFollows) reserveClip(uri)
        }
    }

    /** Never throws: a photo that can't get a clip stays as it is. [uri] is still pending, so nobody reads it half-written. */
    private fun reserveClip(uri: Uri) {
        try {
            val photo = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            val roomy = MotionPhoto.reserve(photo) ?: return Unit.also { Log.w(TAG, "The photo has no room for a clip") }
            try {
                output(uri) { it.write(roomy) }
            } catch (e: Throwable) {
                output(uri) { it.write(photo) }
                throw e
            }
        } catch (e: Throwable) { // also OutOfMemoryError
            Log.w(TAG, "No room for a clip made", e)
        }
    }

    /**
     * Makes the finished photo at [uri] a motion photo ([MotionPhoto.attach]): [writeClip] writes
     * the video to a file, [photoAtUs] is when in it the photo was taken. The photo stays as it is
     * when that fails. Returns whether it has a clip now.
     * Never renames the file: Android scans it when it is closed, and a rename at that moment left
     * galleries with a second entry for the old name that can't be opened. So [newPhotoValues] names it.
     */
    fun attachClip(uri: Uri, photoAtUs: Long, writeClip: (File) -> Unit): Boolean {
        var clip: File? = null
        try {
            clip = File.createTempFile("clip", ".mp4", context.cacheDir)
            writeClip(clip)
            val resolver = context.contentResolver
            val file = resolver.openFileDescriptor(uri, "rw") ?: return false
            val attached = android.os.ParcelFileDescriptor.AutoCloseInputStream(file).use { stream ->
                MotionPhoto.attach(stream.channel, java.io.FileOutputStream(stream.fd).channel, clip, photoAtUs)
            }
            if (!attached) {
                Log.w(TAG, "The photo has no room for a clip")
                return false
            }
            Log.i(TAG, "Clip added: ${clip.length() / 1024} KB")
            return true
        } catch (e: Throwable) {
            Log.w(TAG, "No clip added", e)
            return false
        } finally {
            clip?.delete()
        }
    }

    /**
     * Saves a camera's [jpeg] as it is, without decoding it: the photo of a shot whose processing
     * ran out of memory. Its pixels stay as the sensor delivered them; the EXIF orientation turns
     * them by [rotationDegrees] and mirrors them for [mirrored].
     */
    fun saveCameraJpeg(
        jpeg: java.nio.ByteBuffer,
        kind: MediaKind,
        prefix: String,
        location: Location?,
        rotationDegrees: Int,
        mirrored: Boolean = false,
        takenAt: Long = System.currentTimeMillis(),
    ): Uri? {
        return saveImage(kind, newPhotoValues(prefix, takenAt)) { uri ->
            output(uri) { out ->
                val source = jpeg.duplicate()
                val channel = java.nio.channels.Channels.newChannel(out)
                while (source.hasRemaining()) channel.write(source)
            }
            writeExif(uri, takenAt, location, userComment = null, rotationDegrees = rotationDegrees, mirrored = mirrored)
        }
    }

    /**
     * Saves one image in the folder for its [kind]: [write] fills the entry made from [values], which
     * stays pending until then. When the SD card fails, [write] runs once more for an entry on the phone.
     */
    fun saveImage(kind: MediaKind, values: ContentValues, write: (Uri) -> Unit): Uri? =
        saveImage(values, onCardProblem, { relativePath(kind, it) }, write)

    /** Likewise in a [folder] that isn't one of the settings' (Astro's). [quiet]: a problem with the card was already shown. */
    fun saveImage(folder: String, values: ContentValues, quiet: Boolean, onProblem: () -> Unit, write: (Uri) -> Unit): Uri? =
        saveImage(values, { onProblem(); if (!quiet) onCardProblem(it) }, { folder }, write)

    private fun saveImage(
        values: ContentValues, onProblem: (CardProblem) -> Unit, folder: (SdCard?) -> String, write: (Uri) -> Unit,
    ): Uri? = SaveTarget.write(target(), { logged(it); onProblem(it) }) { card ->
        val resolver = context.contentResolver
        var uri: Uri? = null
        try {
            uri = resolver.insert(MediaStore.Images.Media.getContentUri(volumeOf(card)), ContentValues(values).apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder(card))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }) ?: throw IllegalStateException("No MediaStore entry")
            write(uri)
            if (card != null) flushToCard(uri)
            val published = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            // Gone with the card while it was written.
            if (published == 0 && card != null) throw IllegalStateException("The entry is gone")
            uri
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save ${values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)} to ${volumeOf(card)}", e)
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            null
        }
    }

    /** Where a new file goes right now. */
    private fun target(): SaveTarget {
        val storage = saveFolders().storage
        return SaveTarget.choose(storage, if (storage == SaveStorage.SD_CARD) SdCards.current(context) else null)
    }

    private fun logged(problem: CardProblem) {
        Log.w(TAG, "SD card: $problem, saved to the phone")
    }

    /** "external" is the phone's shared storage for new files. */
    private fun volumeOf(card: SdCard?): String = card?.volume ?: MediaStore.VOLUME_EXTERNAL

    /** Photos should be handed to [saveImage] and not written by CameraX itself, which has no second try. */
    val savesToCard: Boolean get() = saveFolders().storage == SaveStorage.SD_CARD

    /** Writes the entry's file. On the SD card this throws when the data didn't get there ([flushToCard]). */
    fun output(uri: Uri, write: (java.io.OutputStream) -> Unit) {
        val file = context.contentResolver.openFileDescriptor(uri, "wt") ?: throw IllegalStateException("Unable to open file")
        android.os.ParcelFileDescriptor.AutoCloseOutputStream(file).use { out ->
            out.buffered().also(write).flush()
            if (onCard(uri)) out.fd.sync()
        }
    }

    /**
     * Android buffers what is written to shared storage: a write to a full or pulled card succeeds,
     * and only fsync tells that the data is lost.
     */
    private fun flushToCard(uri: Uri) {
        val file = context.contentResolver.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("Unable to open file")
        file.use { android.system.Os.fsync(it.fileDescriptor) }
    }

    private fun onCard(uri: Uri): Boolean = MediaStore.getVolumeName(uri).let {
        it != MediaStore.VOLUME_EXTERNAL && it != MediaStore.VOLUME_EXTERNAL_PRIMARY
    }

    /** The extra images of a depth photo: the depth map and (optionally) the unblurred original, both JPEG. */
    class DepthAttachment(val depthJpeg: ByteArray, val originalJpeg: ByteArray?)

    /**
     * Adds to the saved JPEG at [uri] (still pending, so no gallery reads it half-written) what
     * gallery apps look for: the [type] of photo and, for Portrait, the Dynamic Depth images. Never
     * throws, also not when memory runs out: the plain photo then stays ([PhotoMetadata]).
     */
    private fun embedMetadata(uri: Uri, type: PhotoType?, depth: DepthAttachment?) {
        var copy: File? = null
        try {
            copy = File.createTempFile("photo", ".jpg", context.cacheDir)
            val resolver = context.contentResolver
            val photo = PhotoMetadata({ resolver.openInputStream(uri) }, { resolver.openOutputStream(uri, "wt") })
            if (!photo.add(copy, type, depth?.depthJpeg, depth?.originalJpeg)) {
                Log.w(TAG, "Photo type and depth not saved: the photo can't carry more metadata")
                return
            }
            if (depth != null) {
                Log.i(
                    TAG,
                    "Dynamic Depth saved: photo ${copy.length()} B + original ${depth.originalJpeg?.size ?: 0} B " +
                        "+ depth ${depth.depthJpeg.size} B"
                )
            }
            Log.i(TAG, "Photo type: ${type ?: "none"}")
        } catch (e: Throwable) {
            Log.w(TAG, "Photo type and depth not saved", e)
        } finally {
            copy?.delete()
        }
    }

    /** MediaStore values for a new photo written by CameraX itself, on the phone. */
    fun newPhotoValues(kind: MediaKind, prefix: String = "IMG"): ContentValues = newPhotoValues(prefix).apply {
        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(kind, card = null))
    }

    /** MediaStore values of a new photo for [saveImage], which adds the folder. [clipFollows]: it is to become a motion photo. */
    fun newPhotoValues(prefix: String, takenAt: Long? = null, clipFollows: Boolean = false): ContentValues = ContentValues().apply {
        val name = "${prefix}_" + FILE_DATE.format(Date(takenAt ?: System.currentTimeMillis()))
        put(MediaStore.MediaColumns.DISPLAY_NAME, if (clipFollows) MotionPhoto.fileName(name) else name)
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        if (takenAt != null) put(MediaStore.MediaColumns.DATE_TAKEN, takenAt)
    }

    /** A video about to be recorded: where its entry goes and the largest file its storage takes (0 = no limit). */
    class NewVideo(val collection: Uri, val values: ContentValues, val sizeLimit: Long)

    /** For a recorder that makes the entry itself. The card is checked now; pulled later, the video is lost. */
    fun newVideo(kind: MediaKind, prefix: String = "VID"): NewVideo {
        val target = target()
        target.problem?.let { logged(it); onCardProblem(it) }
        return newVideo(kind, prefix, target.card)
    }

    private fun newVideo(kind: MediaKind, prefix: String, card: SdCard?) = NewVideo(
        MediaStore.Video.Media.getContentUri(volumeOf(card)),
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_" + FILE_DATE.format(Date()))
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(kind, card))
        },
        sizeLimit = card?.videoSizeLimit ?: 0,
    )

    /** An open, pending MediaStore entry for a video. */
    class OpenVideo(val uri: Uri, val file: android.os.ParcelFileDescriptor, val sizeLimit: Long)

    /** Makes and opens the entry for a video, on the phone when the card doesn't take it. */
    fun openVideo(kind: MediaKind, prefix: String): OpenVideo? =
        SaveTarget.write(target(), { logged(it); onCardProblem(it) }) { card ->
            val resolver = context.contentResolver
            var uri: Uri? = null
            try {
                val video = newVideo(kind, prefix, card)
                uri = resolver.insert(video.collection, video.values.apply { put(MediaStore.MediaColumns.IS_PENDING, 1) })
                    ?: throw IllegalStateException("No MediaStore entry")
                OpenVideo(uri, resolver.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("Unable to open video file"), video.sizeLimit)
            } catch (e: Exception) {
                Log.e(TAG, "No video file on ${volumeOf(card)}", e)
                uri?.let { runCatching { resolver.delete(it, null, null) } }
                null
            }
        }

    private fun writeExif(
        uri: Uri, timestamp: Long, location: Location?, userComment: String?,
        rotationDegrees: Int = 0, mirrored: Boolean = false,
        extra: Map<String, String> = emptyMap(),
    ) {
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
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(rotationDegrees, mirrored).toString())
                if (userComment != null) exif.setAttribute(ExifInterface.TAG_USER_COMMENT, userComment)
                extra.forEach { (tag, value) -> exif.setAttribute(tag, value) }
                if (location != null) writeGps(exif, location)
                exif.saveAttributes()
            }
        } catch (e: Throwable) { // also OutOfMemoryError: a photo without EXIF beats none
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
        private val FILE_DATE = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        private val EXIF_DATE = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
    }
}
