package com.danielzn.liquidglass

import android.graphics.Color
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
        Contents.most = 128
        Stage.closeLast()
    }

    /** Whether all glass has to follow what moves, itself included. */
    private var followed = false

    private fun drawable(random: Random, source: View?) =
        LiquidGlassDrawable(10f, GlassLook(blurRadius = random.nextInt(12).toFloat())).apply { backdropSource = source; tracksPosition = random.nextInt(4) > 0 || followed }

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
        return name + when (random.nextInt(if (fades) 10 else 8)) {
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
            7 -> { v.offsetLeftAndRight(if (v.left > 100) -200 else 200); v.invalidate(); " laid out at ${v.left}" }
            8 -> { v.alpha = if (v.alpha < 1f) 1f else random.nextFloat(); " fades" }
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

    /**
     * Was: the window doesn't draw what lies outside of its parent, but glass near it recorded it. When a view then
     * moved from there onto that glass, the old node still held it, and the process crashed.
     */
    @Test
    fun whatTheWindowDoesNotDrawIsNotRecorded() {
        for (cap in listOf(0, 31)) for (later in listOf(false, true)) {
            val s = Stage(240, 300)
            val box = s.add(FrameLayout(s.activity), 90, 60, 140, 200)
            val outside = s.add(FrameLayout(s.activity).apply { setBackgroundColor(Color.RED) }, if (later) 5 else -75, 0, 70, 200, box)
            fun glass() = LiquidGlassView(s.activity).apply {
                backdropSource = box
                if (cap > 0) { debugApiLevelCap = cap; enableChromaticAberration = false }
            }
            val moving = s.add(glass(), 0, 20, 60, 60, outside)
            val panel = s.add(glass(), -30, 10, 140, 140, box)
            s.shot()
            if (later) { outside.offsetLeftAndRight(-80); s.shot() }
            outside.removeView(moving)
            s.add(moving, 40, 20, 60, 60, panel)
            repeat(2) { s.shot() }
            val shown = s.shot()
            repeat(2) { all(s.root).forEach { it.invalidate() }; s.shot() }
            val off = shown.difference(s.shot())
            assertTrue("cap $cap, later $later: off by $off", off <= 2)
            Stage.closeLast()
        }
    }

    /** Controls on a panel share its backdrop: what changes in it far away from one of them concerns that one, too. */
    @Test
    fun aControlNoticesWhatChangesAnywhereInTheSharedBackdrop() {
        val s = Stage(240, 300)
        val far = s.add(LiquidGlassView(s.activity).apply { backdropSource = s.root }, 10, 10, 100, 60)
        val panel = s.add(FrameLayout(s.activity).apply { background = LiquidGlassDrawable(10f).apply { backdropSource = s.root } }, 10, 40, 200, 240)
        s.add(LiquidGlassView(s.activity).apply { backdropSource = s.root }, 100, 170, 60, 40, panel)
        s.shot()
        far.bringToFront()
        far.offsetTopAndBottom(20)
        repeat(3) { s.shot() }
    }

    /** Was: two glass views, the one behind brought to the front and pressed: the process crashed. */
    @Test
    fun noChangeOfTheTreeMakesRecordingsFormACircle() {
        for (seed in 0 until 40) {
            val random = Random(seed)
            val s = Stage(240, 300)
            Contents.most = if (seed % 2 == 0) 3 else 128  // little enough for much to be copied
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
            Contents.most = if (seed % 2 == 0) 1 else 128  // all of it copied, or none
            followed = true
            val containers = tree(s, random, sourcesAnywhere = false)
            s.shot()
            val log = ArrayList<String>()
            repeat(6) {
                log += change(s, random, containers, fades = false)
                repeat(4) { s.root.invalidate(); s.shot() }  // the root alone: the glass has to notice by itself
                val shown = s.shot()
                repeat(3) { all(s.root).forEach { v -> v.invalidate() }; s.shot() }
                val off = shown.difference(s.shot())
                assertTrue("seed $seed: off by $off after $log", off <= 2)
            }
        }
    }

    /**
     * Was: exponentially many. Counted here by going all the ways a frame goes, not from what [Contents] has noted.
     * The bounds are those of verify/proofs/paths.cpp for one recording. Two kinds of glass show more than one: a
     * [ScrollEdgeBlurView] a weakly and a strongly blurred one, a control on a glass panel that of the panel, too.
     */
    @Test
    fun aFrameNeverGoesTooOftenThroughTheSameGlass() {
        val lists = listOf("own", "glass").map { name -> Contents::class.java.getDeclaredField(name).apply { isAccessible = true } }
        fun ways(c: Contents): Int = 1 + lists.sumOf { list -> (list.get(c) as List<*>).sumOf { ways(it as Contents) } }
        for (seed in 300 until 315) {
            val random = Random(seed)
            val s = Stage(240, 300)
            val most = 2 + seed % 4
            Contents.most = most
            val containers = tree(s, random, sourcesAnywhere = false)
            fun surface(v: View) = if (v is ScrollEdgeBlurView) v.surface else v as? GlassSurface ?: v.background as? GlassSurface
            fun recordings(v: View): Int {
                val panel = surface(v)?.glassBackdropSource?.let { SharedBackdrop.anchorFor(v, it) }
                return (1 + (panel?.let { recordings(it) } ?: 0)) * if (v is ScrollEdgeBlurView) 2 else 1
            }
            fun check(what: String, limit: (Int) -> Int) = all(s.root).filter { it.isShown }.forEach { v ->
                val n = ways(surface(v)?.recording ?: return@forEach)
                val most = limit(recordings(v))
                assertTrue("seed $seed, $what: $n ways to ${v.javaClass.simpleName}, most $most", n <= most)
            }
            repeat(8) {
                val what = List(1 + random.nextInt(3)) { change(s, random, containers, fades = true) }
                repeat(6) { n ->
                    s.root.invalidate()
                    s.shot()
                    val deepest = all(s.root).maxOf { recordings(it) }
                    check("frame $n after $what") { it * most * deepest * most }
                }
                check("at rest after $what") { it * most }
            }
        }
    }

    @Test
    fun recordingsEndAfterAChange() {
        for (seed in 200 until 215) {
            val random = Random(seed)
            val s = Stage(240, 300)
            Contents.most = if (seed % 2 == 0) 3 else 128  // little enough for much to be copied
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
