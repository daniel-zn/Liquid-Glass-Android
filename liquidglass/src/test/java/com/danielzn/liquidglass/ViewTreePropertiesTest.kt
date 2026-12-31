package com.danielzn.liquidglass

import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

/**
 * Glass in view trees that change in every way. A circle of recordings overflows the RenderThread's stack, which
 * ends the process and so this whole test class: "Process finished with exit value 139" is a failure of these.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h600dp-hdpi")
class ViewTreePropertiesTest {

    @Before fun nativeCode() = HostNative.require()
    @After fun close() {
        Contents.most = 32
        Stage.closeLast()
    }

    private fun drawable(random: Random, source: View?) =
        LiquidGlassDrawable(10f, GlassLook(blurRadius = random.nextInt(12).toFloat())).apply { backdropSource = source; tracksPosition = random.nextInt(4) > 0 }

    private fun glass(s: Stage, random: Random, source: View?): View = when (random.nextInt(8)) {
        0, 1 -> LiquidGlassView(s.activity).apply { backdropSource = source }
        2 -> LiquidGlassView(s.activity).apply { backdropSource = source; debugApiLevelCap = 31; enableChromaticAberration = false }
        3, 4 -> FrameLayout(s.activity).apply { background = drawable(random, source) }
        5 -> FrameLayout(s.activity).apply { background = LayerDrawable(arrayOf(drawable(random, source))) }
        6 -> FrameLayout(s.activity).apply { background = StateListDrawable().apply { addState(intArrayOf(), drawable(random, source)) } }
        else -> ScrollEdgeBlurView(s.activity)
    }

    private fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()

    private fun change(s: Stage, random: Random, containers: List<ViewGroup>, fades: Boolean): String {
        val views = all(s.root).filter { it !== s.root && it !== s.backdrop }
        val v = views[random.nextInt(views.size)]
        val name = "${v.javaClass.simpleName}#${views.indexOf(v)}"
        return name + when (random.nextInt(if (fades) 9 else 7)) {
            0, 1 -> { v.bringToFront(); v.invalidate(); " to front" }
            2 -> {
                val to = containers[random.nextInt(containers.size)]
                if (all(v).contains(to)) return ""
                (v.parent as ViewGroup).removeView(v)
                to.addView(v, random.nextInt(to.childCount + 1))
                " into ${containers.indexOf(to)}"
            }
            3 -> { v.visibility = if (v.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE; " seen ${v.isShown}" }
            4 -> { val b = v.background; v.background = null; s.shot(); v.background = b; " background again" }
            5 -> { v.translationX = random.nextInt(-30, 30).toFloat(); " moved" }
            6 -> { v.invalidate(); " redrawn" }
            7 -> { v.alpha = if (v.alpha < 1f) 1f else random.nextFloat(); " fades" }
            else -> { v.elevation = random.nextInt(3).toFloat(); " raised" }
        }
    }

    private fun tree(s: Stage, random: Random, sourcesAnywhere: Boolean): List<ViewGroup> {
        val containers = arrayListOf<ViewGroup>(s.root)
        repeat(3 + random.nextInt(6)) {
            val to = containers[random.nextInt(containers.size)]
            val source = if (random.nextInt(3) == 0) null else if (sourcesAnywhere) containers[random.nextInt(containers.size)] else s.root
            val v = if (random.nextInt(4) == 0) FrameLayout(s.activity) else glass(s, random, source)
            s.add(v, random.nextInt(100), random.nextInt(140), 60 + random.nextInt(140), 60 + random.nextInt(140), to)
            if (v is FrameLayout && v !is LiquidGlassView) containers += v
        }
        return containers
    }

    /** Was: a drawable whose source is its own host crashed ("Recording currently in progress"). */
    @Test
    fun glassMayNameItsOwnViewOrOneInsideItAsItsSource() {
        for (inside in listOf(false, true)) for (cap in listOf(0, 31)) {
            val s = Stage(240, 300)
            val pane = FrameLayout(s.activity)
            val child = FrameLayout(s.activity)
            pane.background = LiquidGlassDrawable(10f, GlassLook(blurRadius = 4f)).apply { backdropSource = if (inside) child else pane }
            s.add(pane, 40, 40, 150, 150)
            s.add(child, 10, 10, 110, 110, pane)
            s.add(LiquidGlassView(s.activity).apply { if (cap > 0) debugApiLevelCap = cap }, 10, 10, 60, 60, child)
            val first = s.shot()
            if (!inside) {
                (pane.background as LiquidGlassDrawable).backdropSource = null
                assertEquals("as if there were none", 0, first.difference(s.shot()))
            }
            Stage.closeLast()
        }
    }

    /** Was: two glass views, the one behind brought to the front and pressed: the process crashed. */
    @Test
    fun noChangeOfTheTreeMakesRecordingsFormACircle() {
        for (seed in 0 until 40) {
            val random = Random(seed)
            val s = Stage(240, 300)
            Contents.most = if (seed % 2 == 0) 3 else 32  // little enough for much to be copied
            val containers = tree(s, random, sourcesAnywhere = true)
            s.shot()
            repeat(12) {
                repeat(1 + random.nextInt(2)) { change(s, random, containers, fades = true) }
                s.shot()
            }
        }
    }

    /** Was: a [LiquidGlassView] kept showing views that were gone, hidden or moved until something redrew it. */
    @Test
    fun whatIsShownIsWhatACompleteRedrawWouldShow() {
        for (seed in 100 until 125) {
            val random = Random(seed)
            val s = Stage(240, 300)
            Contents.most = if (seed % 2 == 0) 3 else 32  // little enough for much to be copied
            val containers = tree(s, random, sourcesAnywhere = false)
            s.shot()
            val log = ArrayList<String>()
            repeat(6) {
                log += change(s, random, containers, fades = false)
                repeat(3) { s.shot() }
                val shown = s.shot()
                repeat(3) { all(s.root).forEach { v -> v.invalidate() }; s.shot() }
                val off = shown.difference(s.shot())
                assertTrue("seed $seed: off by $off after $log", off <= 2)
            }
        }
    }

    @Test
    fun recordingsEndAfterAChange() {
        for (seed in 200 until 215) {
            val random = Random(seed)
            val s = Stage(240, 300)
            Contents.most = if (seed % 2 == 0) 3 else 32  // little enough for much to be copied
            val containers = tree(s, random, sourcesAnywhere = true)
            repeat(4) {
                val what = change(s, random, containers, fades = true)
                repeat(4) { s.shot() }
                val before = GlassStats.lensRecords + GlassStats.sharedRecords
                repeat(4) { s.shot() }
                assertEquals("seed $seed after $what", before, GlassStats.lensRecords + GlassStats.sharedRecords)
            }
        }
    }
}
