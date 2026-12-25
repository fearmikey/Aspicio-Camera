package com.fearmikey.camera.data.engine.processing

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fearmikey.camera.domain.model.PortraitKeep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Which of Portrait's networks are loaded, and freeing them when [PortraitKeep] says so. One for
 * the whole process, like the native networks themselves: a camera screen that is going away must
 * not free what the next one uses. Thread-safe; nothing here waits on the main thread except
 * [makeRoom], briefly.
 */
object PortraitNetworks {
    private const val TAG = "PortraitNetworks"
    private const val MAKE_ROOM_MS = 250L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Lock order: loadLock (held while loading and freeing, seconds), then this object's (never for long).
    private val loadLock = Any()
    private var keep = PortraitKeep()
    private var timer: Job? = null
    private var memory: ActivityManager? = null

    @Volatile private var segmentation = false
    @Volatile private var photoDepth = false
    @Volatile private var previewDepth = false

    private val loaded: Boolean get() = segmentation || photoDepth || previewDepth

    private fun now() = SystemClock.elapsedRealtime()

    /** Once, when the app starts. */
    fun attach(context: Context) {
        memory = context.getSystemService(ActivityManager::class.java)
    }

    private fun change(step: (PortraitKeep) -> PortraitKeep) {
        synchronized(this) { keep = step(keep) }
        schedule()
    }

    /** Portrait became the current mode, or no longer is; [keepMs] = DeviceLimits.portraitKeepMs. */
    fun setOpen(open: Boolean, keepMs: Long) = change { it.opened(open, keepMs, now()) }

    /** The app came to the screen, or left it. */
    fun setForeground(foreground: Boolean) = change { it.shown(foreground, now()) }

    /** A Portrait photo waits to be finished: nothing is freed until [shotDone]. */
    fun shotStarted() = change { it.shotStarted() }

    fun shotDone() = change { it.shotDone() }

    /** Application.onTrimMemory. */
    fun onTrimMemory(level: Int) {
        if (!PortraitKeep.isShort(level) || !loaded) return
        Log.i(TAG, "Memory is short (trim level $level)")
        change { it.short() }
    }

    /**
     * Main thread, before something else that takes a lot of memory (Video, with Smooth pan's
     * stored frames): frees kept networks first if they leave too little, and waits a moment for it.
     */
    fun makeRoom() {
        if (!loaded || synchronized(this) { keep.needed } || !memoryShort()) return
        change { it.short() }
        val done = runBlocking { withTimeoutOrNull(MAKE_ROOM_MS) { scope.launch { freeIfDue() }.join() } } != null
        Log.i(TAG, "Made room for Video${if (done) "" else ": still freeing"}")
    }

    private fun memoryShort(): Boolean {
        val info = ActivityManager.MemoryInfo().also { (memory ?: return false).getMemoryInfo(it) }
        val short = PortraitKeep.isShort(info.availMem, info.threshold, info.lowMemory)
        if (short) Log.i(TAG, "Memory is short: ${info.availMem shr 20} MB free, Android's limit ${info.threshold shr 20} MB")
        return short
    }

    /** Waits until the networks are due, and looks at the free memory meanwhile. */
    private fun schedule() = synchronized(this) {
        timer?.cancel()
        if (!loaded || keep.freeInMs(now()) == null) return@synchronized
        timer = scope.launch {
            while (true) {
                val wait = synchronized(this@PortraitNetworks) { keep.freeInMs(now()) } ?: return@launch
                if (wait == 0L) break
                if (memoryShort()) {
                    synchronized(this@PortraitNetworks) { keep = keep.short() }
                    continue
                }
                delay(minOf(wait, PortraitKeep.CHECK_MS))
            }
            freeIfDue()
        }
    }

    private fun freeIfDue() = synchronized(loadLock) {
        val state = synchronized(this) { keep.takeIf { it.freeInMs(now()) == 0L } }
        if (state == null || !loaded) return@synchronized
        NativeVisionBridge.nativeUnloadPortraitModels()
        segmentation = false
        photoDepth = false
        previewDepth = false
        synchronized(this) { keep = keep.copy(pressure = false) }
        val why = when {
            state.pressure -> "memory is short"
            !state.foreground -> "the app is in the background"
            else -> "Portrait was left ${(now() - state.leftAtMs) / 1000} s ago"
        }
        Log.i(TAG, "Portrait's networks freed: $why")
    }

    // Each is tried once until the networks are freed. Cheap when it was: called before every use.

    fun loadSegmentation(load: () -> Unit) {
        if (segmentation) return
        synchronized(loadLock) {
            if (segmentation || !mayLoad()) return
            segmentation = true
            load()
        }
    }

    fun loadPhotoDepth(load: () -> Unit) {
        if (photoDepth) return
        synchronized(loadLock) {
            if (photoDepth || !mayLoad()) return
            photoDepth = true
            load()
        }
    }

    fun loadPreviewDepth(load: () -> Unit) {
        if (previewDepth) return
        synchronized(loadLock) {
            if (previewDepth || !mayLoad()) return
            previewDepth = true
            load()
        }
    }

    /** Not for a viewfinder frame that was still being worked on when Portrait or the app was left. */
    private fun mayLoad() = synchronized(this) { keep.needed }

    /** The photo's depth network was freed by itself (DeviceLimits.portraitDepth LIGHT). */
    fun photoDepthFreed() {
        photoDepth = false
    }
}
