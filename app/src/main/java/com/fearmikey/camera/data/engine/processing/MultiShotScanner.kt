package com.fearmikey.camera.data.engine.processing

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.graphics.createBitmap
import com.fearmikey.camera.domain.model.MultiShotSession
import com.fearmikey.camera.domain.model.MultiShotSize
import com.fearmikey.camera.domain.model.ShotMatch
import java.io.File
import java.io.IOException

/**
 * Page Scan's multi-shot mode: matches close-ups to the photo of the whole page and merges them
 * (ScanMosaic.cpp). Close-ups wait as JPEGs in the app's private cache, so that only one is in
 * memory at a time. Call from a background thread; nothing here throws.
 */
class MultiShotScanner(private val context: Context) {
    private val root = File(context.cacheDir, "multishot")

    /** Of this camera screen alone: the lock-screen camera may be open next to the normal one. */
    private val folder = File(root, "$PROCESS-${System.identityHashCode(this)}")
    private var nextName = 0

    /** Deletes the kept close-ups. */
    fun clear() {
        folder.deleteRecursively()
    }

    /** Deletes what is left of scans that ended with the app's process. */
    fun clearOld() {
        root.listFiles()?.filterNot { it.name.startsWith("$PROCESS-") }?.forEach { it.deleteRecursively() }
    }

    /** False on phones without the memory for it, where it would gain nothing. */
    val isSupported: Boolean get() = MultiShotSize.worthwhile(memory().totalMem)

    private fun memory() = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }

    /** Where [closeUp] lies on [page]; null when that couldn't be worked out. */
    fun match(page: Bitmap, closeUp: Bitmap): ShotMatch? = try {
        val started = System.currentTimeMillis()
        ShotMatch.fromNative(NativeVisionBridge.nativeMatchScanShot(page, closeUp)).also {
            Log.i(TAG, "Close-up ${it?.verdict}: x${it?.magnification}, agreement ${it?.agreement}, ${System.currentTimeMillis() - started} ms")
        }
    } catch (e: Throwable) {
        Log.w(TAG, "Matching failed", e)
        null
    }

    /** Keeps [closeUp] until the merge; null when there is no room for it. */
    fun keep(closeUp: Bitmap): File? {
        val file = File(folder, "${nextName++}.jpg")
        return try {
            folder.mkdirs()
            file.outputStream().use { if (!closeUp.compress(Bitmap.CompressFormat.JPEG, 96, it)) throw IOException("Compression failed") }
            file
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't keep a close-up", e)
            file.delete()
            null
        }
    }

    /**
     * [session]'s page with its close-ups merged in. Null when memory runs out or nothing could
     * be merged; the page itself is never changed.
     * [onProgress] gets the number of close-ups done.
     */
    fun merge(session: MultiShotSession<Bitmap, File>, onProgress: (Int) -> Unit): Merged? {
        val page = session.page
        val memory = memory()
        val most = MultiShotSize.maxPixels(page.width.toLong() * page.height, memory.totalMem, memory.availMem - memory.threshold)
        val size = MultiShotSize.of(page.width, page.height, session.closeUps.map { it.match.magnification }, most)
        Log.i(TAG, "Merging ${session.closeUps.size} close-ups into $size (at most $most pixels)")
        if (size == null) return null
        val started = System.currentTimeMillis()
        var canvas: Bitmap? = null
        var mosaic = 0L
        var merged = 0
        try {
            val out = createBitmap(size.first, size.second).also { canvas = it }
            mosaic = NativeVisionBridge.nativeScanMosaicStart(page, out)
            if (mosaic != 0L) {
                session.closeUps.forEachIndexed { i, closeUp ->
                    val photo = BitmapFactory.decodeFile(closeUp.photo.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
                    if (photo != null) {
                        if (NativeVisionBridge.nativeScanMosaicAdd(mosaic, page, out, photo, closeUp.match.packed)) merged++
                        photo.recycle()
                    }
                    onProgress(i + 1)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Merging failed", e)
            merged = 0
        } finally {
            if (mosaic != 0L) NativeVisionBridge.nativeScanMosaicEnd(mosaic)
        }
        Log.i(TAG, "Merged $merged of ${session.closeUps.size} in ${System.currentTimeMillis() - started} ms")
        // One that didn't work out leaves the first photo's detail there, so the rest is still good.
        val picture = canvas ?: return null
        if (merged > 0) return Merged(picture, merged)
        picture.recycle()
        return null
    }

    /** The same view as the photo of the page, larger, with the detail of [used] close-ups. */
    class Merged(val picture: Bitmap, val used: Int)

    private companion object {
        const val TAG = "MultiShotScanner"
        val PROCESS = System.currentTimeMillis().toString()
    }
}
