package com.danielzn.liquidglass

import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

/** What backdrop recordings refer to, what they copy, and what that costs. "Was:" names a fixed bug. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h600dp-hdpi")
class RecordingPropertiesTest {

    @Before fun nativeCode() = HostNative.require()
    @After fun close() = Stage.closeLast()

    private fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()

    private fun recordings(s: Stage) = all(s.root).mapNotNull {
        (it as? LiquidGlassView)?.recording ?: (it.background as? LiquidGlassDrawable)?.recording ?: (it as? ScrollEdgeBlurView)?.surface?.recording
    }

    /** One glass view of some kind at some place, touching those before it. */
    private fun addGlass(s: Stage, kind: String, i: Int, to: ViewGroup = s.root) {
        val a = s.activity
        val at = FrameLayout.LayoutParams(50, 50).apply { leftMargin = i % 20 * 2; topMargin = i % 20 * 2 }
        when (kind) {
            "lens" -> to.addView(LiquidGlassView(a).apply { backdropSource = s.root }, at)
            "blur" -> to.addView(LiquidGlassView(a).apply { backdropSource = s.root; debugApiLevelCap = 31; enableChromaticAberration = false }, at)
            "edge" -> to.addView(ScrollEdgeBlurView(a), at)
            "drawable" -> to.addView(FrameLayout(a).apply { background = LiquidGlassDrawable(10f, GlassLook(blurRadius = 4f)).apply { backdropSource = s.root } }, at)
            "in a container" -> to.addView(FrameLayout(a).apply { addGlass(s, "lens", i, this) }, FrameLayout.LayoutParams(100, 100))
            else -> to.addView(FrameLayout(a).apply {  // a panel with controls that share its backdrop
                background = LiquidGlassDrawable(10f).apply { backdropSource = s.root }
                addView(LiquidGlassView(a).apply { backdropSource = s.root }, FrameLayout.LayoutParams(30, 30))
            }, at)
        }
    }

    /**
     * Was: a frame went through every glass once for each way that leads there from the others, which doubles with
     * every pane: 24 overlapping ones took 3 seconds a frame. These would take longer than the universe has.
     */
    @Test(timeout = 60_000)
    fun aFrameIsAffordableHoweverMuchGlassLiesOverGlass() {
        for (kind in listOf("lens", "blur", "edge", "drawable", "in a container", "panel")) {
            val s = Stage(120, 120)
            repeat(60) { addGlass(s, kind, it) }
            s.shot()
            // And glass that comes later, at the back or within what is already there
            val places = all(s.root).filter { it is FrameLayout && it !is LiquidGlassView }
            repeat(6) { addGlass(s, kind, it * 5, places[it * 7 % places.size] as ViewGroup); s.shot() }
            repeat(4) { s.shot() }
            val paths = recordings(s).map { it.paths }
            assertTrue("$kind: ${paths.size}", paths.size >= 60)
            assertTrue("$kind: $paths", paths.all { it <= 2 * Contents.most })
            assertEquals("$kind: and then it rests", 0, records { s.shot(); s.shot() })
        }
    }

    private fun records(body: () -> Unit): Int { val n = GlassStats.lensRecords; body(); return (GlassStats.lensRecords - n).toInt() }

    private class Painted(s: Stage, var color: Int, val children: Boolean) : FrameLayout(s.activity) {
        init { setWillNotDraw(false) }
        override fun onDraw(canvas: Canvas) = canvas.drawColor(color)
    }

    /** Was: glass over a source that draws itself (a picture, a list's dividers) kept its first picture for ever. */
    @Test
    fun glassFollowsASourceThatDrawsItself() {
        for (inside in listOf(false, true)) for (kind in 0..3) {
            val s = Stage()
            val source = Painted(s, Color.RED, inside)
            s.add(source, 0, 0, 300, 300)
            if (inside) s.add(View(s.activity), 0, 0, 10, 10, source)
            val glass: View = when (kind) {
                0 -> LiquidGlassView(s.activity).apply { backdropSource = source }
                1 -> LiquidGlassView(s.activity).apply { backdropSource = source; debugApiLevelCap = 31; enableChromaticAberration = false }
                2 -> FrameLayout(s.activity).apply { background = LiquidGlassDrawable(10f, GlassLook(blurRadius = 4f)).apply { backdropSource = source } }
                else -> ScrollEdgeBlurView(s.activity)
            }
            s.add(glass, 50, 50, 150, 150, if (kind == 3 || inside) source else s.root)
            fun isGreen(c: Int) = Color.green(c) > 150 && Color.red(c) < 100
            val y = if (kind == 3) 55 else 125
            assertTrue("$kind", !isGreen(s.shot()[125, y]))
            glass.visibility = View.INVISIBLE  // it hears of the change also while it is hidden
            s.shot()
            source.color = Color.GREEN
            source.invalidate()
            s.shot()
            glass.visibility = View.VISIBLE
            s.shot()
            assertTrue("kind $kind, inside $inside: %08x".format(s.shot()[125, y]), isGreen(s.shot()[125, y]))
            source.color = Color.RED
            source.invalidate()
            s.shot()
            assertTrue("kind $kind, inside $inside: and back", !isGreen(s.shot()[125, y]))
            assertEquals("kind $kind, inside $inside: and then it rests", 0, records { s.shot(); s.shot() })
        }
    }

    /** The source's own background, which the recording refers to by its node, may be replaced by another. */
    @Test
    fun glassFollowsTheSourcesBackground() {
        for (inside in listOf(false, true)) {
            val s = Stage()
            val source = s.add(FrameLayout(s.activity).apply { setBackgroundColor(Color.RED) }, 0, 0, 300, 300)
            s.add(LiquidGlassView(s.activity).apply { backdropSource = source }, 50, 50, 150, 150, if (inside) source else s.root)
            s.shot()
            source.background = android.graphics.drawable.ColorDrawable(Color.GREEN)
            s.shot()
            assertTrue("inside $inside", Color.green(s.shot()[125, 125]) > 150)
        }
    }

    /**
     * What has to be drawn without its glass is copied view by view. That must look as if the framework had drawn
     * it: scrolled, moved, turned, see-through, clipped, in the same order. (Was: left out with all it held.)
     */
    @Test
    fun aCopyLooksLikeTheOriginal() {
        for (seed in 0 until 24) {
            val shots = listOf(false, true).map { copied ->
                val random = Random(seed)
                val s = Stage()
                // The glass comes first but is drawn above the source: that has to do without any glass
                val glass = LiquidGlassView(s.activity).apply { enableEdgeHighlight = false; blurAmount = 0f; elevation = 9f; stateListAnimator = null }
                s.add(glass, 30, 40, 220, 260)
                val source = s.add(FrameLayout(s.activity).apply { setBackgroundColor(Color.DKGRAY) }, 10, 20, 280, 320)
                glass.backdropSource = source
                val groups = arrayListOf<ViewGroup>(source)
                repeat(9) {
                    val to = groups[random.nextInt(groups.size)]
                    val v = when (random.nextInt(4)) {
                        0 -> Tiles(s.activity, 8 + random.nextInt(20))
                        1 -> LinearLayout(s.activity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(random.nextInt() or (0x60 shl 24)) }
                        else -> FrameLayout(s.activity).apply { setBackgroundColor(random.nextInt() or (0x90 shl 24)) }
                    }
                    if (random.nextBoolean()) { v.translationX = random.nextInt(-40, 40).toFloat(); v.translationY = random.nextInt(-40, 40).toFloat() }
                    if (random.nextInt(4) == 0) v.rotation = random.nextInt(360).toFloat()
                    if (random.nextInt(4) == 0) v.scaleX = 0.5f + random.nextFloat()
                    if (random.nextInt(4) == 0) v.alpha = random.nextFloat()
                    if (random.nextInt(8) == 0) v.visibility = View.INVISIBLE
                    if (v is ViewGroup && random.nextInt(3) == 0) v.clipChildren = false
                    s.add(v, random.nextInt(120), random.nextInt(140), 60 + random.nextInt(160), 60 + random.nextInt(160), to)
                    if (v is ViewGroup) groups += v
                    // Glass that shows nothing, only to have its container copied
                    val holder = groups[random.nextInt(groups.size)]
                    if (random.nextBoolean() && copied) s.add(LiquidGlassView(s.activity).apply { visibility = View.INVISIBLE }, 0, 0, 9, 9, holder)
                }
                if (random.nextBoolean()) source.scrollTo(random.nextInt(30), random.nextInt(30))
                s.shot()
                s.shot()
            }
            val off = shots[0].meanDifference(shots[1])
            val worst = shots[0].difference(shots[1])  // see-through layers round differently
            assertTrue("seed $seed: $off apart, worst $worst", off < 0.4 && worst <= 16)
        }
    }
}
