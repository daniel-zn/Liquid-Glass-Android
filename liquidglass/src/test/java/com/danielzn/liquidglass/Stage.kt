package com.danielzn.liquidglass

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

/** An activity with a colourful backdrop, and what a window on it really shows (drawn by HWUI). One at a time. */
internal class Stage(val width: Int = 320, val height: Int = 420) {
    init {
        current?.close()
        // One frame every 16 ms, not one after the other without any time between them
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    val controller = Robolectric.buildActivity(Activity::class.java).also {
        it.get().setTheme(android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    }.setup()
    val activity: Activity = controller.get()
    val root = FrameLayout(activity)
    val backdrop = Tiles(activity)

    init {
        root.addView(backdrop, FrameLayout.LayoutParams(MATCH, MATCH))
        activity.setContentView(root, ViewGroup.LayoutParams(width, height))
        frame()
    }

    fun <V : View> add(view: V, x: Int, y: Int, w: Int, h: Int, to: ViewGroup = root): V {
        to.addView(view, FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
        frame()
        return view
    }

    /** Lets [count] display frames pass. */
    fun frame(count: Int = 1) = repeat(count) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private var now = 0L

    /** Draws the window; its pixels. */
    fun shot(): Picture {
        frame()
        now += 16  // the frame's time, which only a display would set
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(root, "mAttachInfo"), "mDrawingTime", now)
        val decor = activity.window.decorView
        val b = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        var code = -1
        PixelCopy.request(activity.window, b, { code = it }, Handler(Looper.getMainLooper()))
        shadowOf(Looper.getMainLooper()).idle()
        check(code == PixelCopy.SUCCESS) { "PixelCopy: $code" }
        val at = IntArray(2)
        root.getLocationInWindow(at)
        return Picture(Bitmap.createBitmap(b, at[0], at[1], root.width, root.height))
    }

    private fun close() {
        controller.pause().stop().destroy()
    }

    init { current = this }

    companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private var current: Stage? = null

        /** To be called after every test: the next one runs in another Android. */
        fun closeLast() {
            current?.let { runCatching { it.close() } }
            current = null
        }
    }
}

/** Squares of many colours: every offset, mirror and blur of them looks different. */
internal open class Tiles(activity: Activity, private val step: Int = 20) : View(activity) {
    private val paint = Paint().apply { isAntiAlias = false }  // or the seams between the squares are see-through
    var draws = 0

    override fun onDraw(canvas: Canvas) {
        draws++
        for (y in 0 until height step step) for (x in 0 until width step step) {
            val i = x / step
            val j = y / step
            paint.color = Color.HSVToColor(floatArrayOf((i * 137 + j * 71) % 360f, .7f, if ((i + j) % 2 == 0) 1f else .45f))
            canvas.drawRect(x.toFloat(), y.toFloat(), (x + step).toFloat(), (y + step).toFloat(), paint)
        }
    }
}

internal class Picture(val bitmap: Bitmap) {
    val width = bitmap.width
    val height = bitmap.height
    private val px = IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }

    operator fun get(x: Int, y: Int): Int = px[y * width + x]

    /** The largest difference of any channel within x, y, w, h (all of the picture by default). */
    fun difference(o: Picture, x: Int = 0, y: Int = 0, w: Int = width, h: Int = height): Int {
        var worst = 0
        for (j in y until y + h) for (i in x until x + w) worst = maxOf(worst, distance(this[i, j], o[i, j]))
        return worst
    }

    /** Mean difference of the channels within x, y, w, h. */
    fun meanDifference(o: Picture, x: Int = 0, y: Int = 0, w: Int = width, h: Int = height): Double {
        var sum = 0L
        for (j in y until y + h) for (i in x until x + w) for (s in 0..16 step 8) {
            sum += Math.abs((this[i, j] shr s and 255) - (o[i, j] shr s and 255))
        }
        return sum / (3.0 * w * h)
    }

    companion object {
        fun distance(a: Int, b: Int): Int = (0..24 step 8).maxOf { Math.abs((a ushr it and 255) - (b ushr it and 255)) }
    }
}

/** The native code for this machine, from verify/host/build.sh; tests that draw with it are skipped without. */
internal object HostNative {
    private val loaded = runCatching { com.danielzn.liquidglass.blur.NativeGauss }.isSuccess
    fun require() = org.junit.Assume.assumeTrue("run verify/host/build.sh and pass -PhostNative=verify/build", loaded)
}
