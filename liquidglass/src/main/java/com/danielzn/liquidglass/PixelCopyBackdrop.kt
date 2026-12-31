package com.danielzn.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.View
import androidx.annotation.RequiresApi

/**
 * A small, periodically refreshed [PixelCopy] of something outside the view tree, drawn under the
 * backdrop of the glass views attached to it: a SurfaceView's picture ([SurfaceBackdrop]), whose
 * frames SurfaceFlinger composites where the window can't record them, or another window's last
 * frame ([WindowBackdrop]).
 *
 * The copy is downscaled (the glass blurs and refracts it anyway), made on a thread of its own into
 * one of two reused bitmaps at [framesPerSecond], and the attached glass is invalidated after each
 * one. Only while [running] and at least one attached glass is shown; otherwise there is no timer at
 * all. [framesPerSecond] = 0 copies once per [refresh] (a still per clip).
 */
@RequiresApi(Build.VERSION_CODES.N)
abstract class PixelCopyBackdrop(
    val copyWidth: Int,
    val copyHeight: Int
) : BackdropUnderlay, GlassAttachable {

    /** True when a copy can be made now (the source exists and has a size). */
    protected abstract fun canCopy(): Boolean

    /** Starts the copy into [dest] (on the copy thread); the result goes to [listener] on [handler]. */
    protected abstract fun request(dest: Bitmap, listener: PixelCopy.OnPixelCopyFinishedListener, handler: Handler)

    /** The source's rectangle on screen. */
    protected abstract fun sourceRect(out: Rect)

    /**
     * Whether the source may have changed since the last copy. A video always may; a window only
     * after it drew a frame ([WindowBackdrop]). False: no copy is scheduled until it changes.
     */
    protected open fun sourceChanged(): Boolean = true

    /** The copy is being made now: the change it reflects is taken. */
    protected open fun onCopyStarted() {}

    /** The copy that was being made failed: the change it was to reflect is still to be copied. */
    protected open fun onCopyFailed() {}

    /** Copies per second while running and shown; 0 = only on [refresh]. */
    var framesPerSecond: Float = 10f
        set(value) {
            field = value.coerceIn(0f, 60f)
            schedule()
        }

    /** Copy only while true (the caller knows when the video plays). */
    var running: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) refresh() else { main.removeCallbacks(tick); scheduled = false }
        }

    /** Copy statistics (for measuring): copies done, failures, mean and worst ms per copy. */
    var copies = 0; private set
    var failures = 0; private set
    var lastCopyMs = 0f; private set
    var worstCopyMs = 0f; private set
    private var totalCopyMs = 0.0
    val meanCopyMs: Float get() = if (copies == 0) 0f else (totalCopyMs / copies).toFloat()

    /** Called on the main thread after each new picture (e.g. to measure), may be null. */
    var onFrame: Runnable? = null

    protected val panes = ArrayList<View>()
    private val main = Handler(Looper.getMainLooper())
    private var worker: Worker? = null
    private val buffers = arrayOfNulls<Bitmap>(2)
    private val swap = DoubleBuffer()
    /** [refresh] was called and its copy hasn't started yet. */
    private var asked = false
    private var requestedAt = 0L
    private var failuresInRow = 0
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()

    private var scheduled = false
    private val tick = Runnable { scheduled = false; copyNow() }

    /** The copy thread. One that was released delivers nothing any more, however late its copy ends. */
    private inner class Worker {
        val thread = HandlerThread("glass-backdrop").apply { start() }
        val handler = Handler(thread.looper)
        @Volatile var target: Bitmap? = null
        @Volatile private var result = PixelCopy.SUCCESS
        private val delivered = Runnable { if (worker === this) onCopied(result) }
        private val listener = PixelCopy.OnPixelCopyFinishedListener { finish(it) }
        val copy = Runnable {
            val bmp = target ?: return@Runnable
            try {
                request(bmp, listener, handler)
            } catch (e: IllegalArgumentException) {
                // The surface went away between the check and the request.
                finish(PixelCopy.ERROR_SOURCE_INVALID)
            }
        }

        private fun finish(code: Int) {
            result = code
            main.post(delivered)
        }
    }

    /** Glass that shows this backdrop (a [LiquidGlassDrawable]'s host attaches itself when it is the underlay). */
    override fun attach(glass: View) {
        if (!panes.contains(glass)) panes.add(glass)
        schedule()
    }

    override fun detach(glass: View) {
        panes.remove(glass)
    }

    /** An attached glass drew (it may have just been shown again): keep copying if idle. */
    override fun onGlassDrawn() {
        if (!scheduled) schedule()
    }

    /** Copy once now (a new clip, a seek), then continue at [framesPerSecond]. */
    fun refresh() {
        asked = true
        main.removeCallbacks(tick)
        scheduled = true
        main.post(tick)
    }

    @Volatile private var version = 0
    override val underlayVersion: Int get() = version

    /**
     * The picture to draw, or null before the first copy. Another thread that remembers which picture it
     * has reads [underlayVersion] first: the picture it then gets is at least as new as that.
     */
    val frame: Bitmap?
        get() = swap.front.let { if (it < 0) null else buffers[it] }

    /** Frees the thread and the bitmaps. */
    open fun release() {
        running = false
        main.removeCallbacksAndMessages(null)
        scheduled = false
        worker?.thread?.quitSafely()
        worker = null
        swap.reset()
        buffers.fill(null)
        version++
    }

    override fun drawUnderlay(canvas: Canvas) {
        val bmp = frame ?: return
        sourceRect(dst)
        canvas.drawBitmap(bmp, null, dst, paint)
    }

    private fun anyShown(): Boolean {
        for (i in panes.indices) if (panes[i].isShown) return true
        return false
    }

    /** Nothing new to copy: the shown picture is the source's, or a still that nobody asked to renew. */
    private fun upToDate(): Boolean =
        swap.front >= 0 && (!sourceChanged() || (framesPerSecond <= 0f && !asked))

    protected fun schedule() {
        main.removeCallbacks(tick)
        scheduled = false
        if (!running || swap.busy || !anyShown() || upToDate()) return
        scheduled = true
        val now = SystemClock.uptimeMillis()
        main.postDelayed(tick, maxOf(
            GlassGeometry.nextCopyDelay(framesPerSecond, requestedAt, now),
            GlassGeometry.retryDelay(failuresInRow, requestedAt, now)
        ))
    }

    private fun copyNow() {
        if (!running || swap.busy || !anyShown() || upToDate()) return
        requestedAt = SystemClock.uptimeMillis()
        if (!canCopy()) {
            // The source isn't there yet, and it won't say when it is: look again, less and less often.
            failuresInRow++
            schedule()
            return
        }
        asked = false
        onCopyStarted()
        val w = worker ?: Worker().also { worker = it }
        val back = swap.begin()
        w.target = buffers[back] ?: Bitmap.createBitmap(copyWidth, copyHeight, Bitmap.Config.ARGB_8888)
            .also { buffers[back] = it }
        // Before API 34 PixelCopy blocks the calling thread until the copy is done: not the UI thread.
        w.handler.post(w.copy)
    }

    private fun onCopied(result: Int) {
        val ms = (SystemClock.uptimeMillis() - requestedAt).toFloat()
        if (result == PixelCopy.SUCCESS) {
            failuresInRow = 0
            swap.publish()
            version++
            copies++
            lastCopyMs = ms
            totalCopyMs += ms
            if (ms > worstCopyMs) worstCopyMs = ms
            for (i in panes.indices) {
                val p = panes[i]
                if (p.isShown) p.invalidate()
            }
            onFrame?.run()
        } else {
            swap.cancel()
            failures++
            failuresInRow++
            asked = true
            onCopyFailed()
            if (failures <= 3) Log.w(TAG, "PixelCopy failed: $result")
        }
        schedule()
    }

    private companion object {
        const val TAG = "PixelCopyBackdrop"
    }
}
