package com.danielzn.liquidglass

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RenderNode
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
import org.robolectric.util.ReflectionHelpers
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
        for (cap in listOf(0, 31)) for (later in listOf(false, true)) for (ofDrawable in listOf(false, true)) {
            val s = Stage(240, 300)
            val box = s.add(FrameLayout(s.activity), 90, 60, 140, 200)
            val outside = s.add(FrameLayout(s.activity).apply { setBackgroundColor(Color.RED) }, if (later) 5 else -75, 0, 70, 200, box)
            fun glass() = LiquidGlassView(s.activity).apply {
                backdropSource = box
                if (cap > 0) { debugApiLevelCap = cap; enableChromaticAberration = false }
            }
            val moving = s.add(glass(), 0, 20, 60, 60, outside)
            val panel = s.add(
                // Its backdrop isn't made anew when a view comes onto it
                if (ofDrawable) FrameLayout(s.activity).apply { background = LiquidGlassDrawable(10f).apply { backdropSource = box; tracksPosition = true } }
                else glass(), -30, 10, 140, 140, box
            )
            s.shot()
            if (later) { outside.offsetLeftAndRight(-80); s.shot() }
            outside.removeView(moving)
            s.add(moving, 40, 20, 60, 60, panel)
            repeat(2) { s.shot() }
            val shown = s.shot()
            repeat(2) { all(s.root).forEach { it.invalidate() }; s.shot() }
            val off = shown.difference(s.shot())
            assertTrue("cap $cap, later $later, drawable $ofDrawable: off by $off", off <= 2)
            Stage.closeLast()
        }
    }

    /** Controls on a panel share its backdrop: what changes in it far away from one of them concerns that one, too. */
    @Test
    fun aControlNoticesWhatChangesAnywhereInTheSharedBackdrop() {
        for (paints in listOf(true, false)) {  // a source that draws nothing itself isn't followed for its own sake
            val s = Stage(240, 300)
            val source = s.add(FrameLayout(s.activity), 0, 0, 240, 300)
            if (paints) source.setBackgroundColor(Color.RED)
            val far = s.add(LiquidGlassView(s.activity).apply { backdropSource = source }, 10, 10, 100, 60, source)
            val panel = s.add(FrameLayout(s.activity).apply { background = LiquidGlassDrawable(10f).apply { backdropSource = source } }, 10, 40, 200, 240, source)
            s.add(LiquidGlassView(s.activity).apply { backdropSource = source }, 100, 170, 60, 40, panel)
            repeat(3) { s.shot() }
            far.bringToFront()
            far.offsetTopAndBottom(20)
            repeat(3) { s.shot() }
        }
    }

    /** Was: a view that only touches its parent's edge was taken for one that isn't drawn. */
    @Test
    fun whatIsLeftOutIsWhatTheFrameworkLeavesOut() {
        val s = Stage()
        var drawn = false
        val parent = s.add(FrameLayout(s.activity), 0, 0, 100, 80)
        val child = s.add(object : View(s.activity) { override fun onDraw(canvas: Canvas) { drawn = true } }, 0, 0, 30, 20, parent)
        s.shot()
        val node = RenderNode("parent")
        var left = 0
        for (padding in 0..1) for (clips in 0..3) for (scroll in listOf(0, 7)) for (moved in listOf(false, true)) for (size in listOf(0, 1, 30)) {
            parent.setPadding(padding * 5, padding * 6, padding * 7, padding * 8)
            parent.clipToPadding = clips and 1 == 0
            parent.clipChildren = clips and 2 == 0
            parent.scrollX = scroll
            child.translationX = if (moved) 3f else 0f
            for (x in (-size - 3..12) + (85..112)) for (y in listOf(-23, -20, 10, 71, 74, 80, 82)) {
                child.layout(x, y, x + size, y + 20)
                child.invalidate()
                drawn = false
                node.record(100, 80) { it.translate(-scroll.toFloat(), 0f); parent.draw(it) }
                val what = "$size wide at $x, $y, padding $padding, clips $clips, scroll $scroll, moved $moved"
                assertEquals(what, !drawn, BackdropCapture.isLeftOut(parent, child))
                if (!drawn) left++
            }
        }
        assertTrue("$left", left > 500)
    }

    /** Was: a container's display list still referred to glass that had been moved out of it and wasn't followed there. */
    @Test
    fun glassMovedOutOfItsContainerFormsNoCircle() {
        val s = Stage(240, 300)
        val source = s.add(FrameLayout(s.activity), 0, 0, 240, 300)
        val far = s.add(LiquidGlassView(s.activity).apply { backdropSource = source }, 0, 20, 240, 100, source)
        var fixed = false
        val box = s.add(object : FrameLayout(s.activity) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) { if (!fixed) super.onLayout(changed, l, t, r, b) }
        }, 0, 0, 100, 200, source)
        val pane = s.add(LiquidGlassView(s.activity).apply { backdropSource = source }, 30, 30, 60, 60, box)
        repeat(3) { s.shot() }
        fixed = true
        pane.offsetLeftAndRight(80)  // still over the other pane
        repeat(3) { s.shot() }
        far.bringToFront()
        repeat(3) { s.shot() }
        assertTrue(BackdropCapture.isLeftOut(box, pane))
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
                // Nothing or the root alone is redrawn: the glass has to notice by itself, and to ask for its frames
                repeat(4) { if (seed % 4 < 2) s.root.invalidate(); s.shot() }
                val shown = s.shot()
                repeat(3) { all(s.root).forEach { v -> v.invalidate() }; s.shot() }
                val off = shown.difference(s.shot())
                assertTrue("seed $seed: off by $off after $log", off <= 2)
            }
        }
    }

    /** How often a frame goes through this glass, by going all these ways as they are now and not by what it noted. */
    private fun ways(c: Contents): Int {
        val glass = ArrayList(ReflectionHelpers.getField<List<Contents>>(c, "own"))
        for (view in ReflectionHelpers.getField<List<View>>(c, "views")) BackdropCapture.collect(view, glass)
        return 1 + glass.sumOf { ways(it) }
    }

    private fun pane(s: Stage) = LiquidGlassView(s.activity).apply { backdropSource = s.root }

    /** What goes on further behind may be too much for glass, or no longer, although nothing it touches moved. */
    @Test
    fun whatMovesFarBehindCountsAsWell() {
        val s = Stage(300, 300)
        Contents.most = 4
        val far = List(3) { s.add(pane(s), 200, 0, 60, 20) }
        s.add(pane(s), 0, 0, 100, 100)
        val front = s.add(pane(s), 0, 70, 100, 100)
        repeat(4) { s.shot() }
        assertEquals("shows the one behind it", 2, ways(front.recording!!))
        val before = s.shot()
        for (by in listOf(-200, 200)) for (pane in far) {
            pane.offsetLeftAndRight(by)
            repeat(8) { s.shot() }
            val n = ways(front.recording!!)
            assertTrue("$n ways", n <= Contents.most)
            if (by < 0 && pane === far.last()) assertEquals("four behind it are too much", 1, n)
        }
        assertEquals("shows it again", 2, ways(front.recording!!))
        assertEquals(0, before.difference(s.shot()))

        // The same with glass that comes and goes within a container, which moves nothing at all
        val box = FrameLayout(s.activity)
        s.root.addView(box, 1, FrameLayout.LayoutParams(300, 20))
        val more = List(3) { s.add(pane(s), 40 * it, 0, 10, 20, box) }  // not over each other
        fun check(change: String, expected: Int) {
            repeat(8) { s.shot() }
            assertEquals(change, expected, ways(front.recording!!))
        }
        check("there", 1)
        more.forEach { it.visibility = View.INVISIBLE }
        check("hidden", 2)
        more.forEach { it.visibility = View.VISIBLE }
        check("shown", 1)
        more.forEach { it.offsetTopAndBottom(50) }
        check("outside of the container", 2)
        more.forEach { it.offsetTopAndBottom(-50) }
        check("inside again", 1)
        box.visibility = View.INVISIBLE
        check("all hidden", 2)
        assertEquals(0, before.difference(s.shot()))
    }

    /** Was: hidden views were noted, too, and one of them that moved onto the glass made the count go round in circles. */
    @Test
    fun whatIsHiddenIsNotCounted() {
        for (kind in 0..1) {
            val s = Stage(300, 300)
            val source = s.root
            val hidden = s.add(FrameLayout(s.activity).apply { background = LiquidGlassDrawable(10f).apply { backdropSource = source } }, 20, 20, 80, 80)
            val panel = if (kind == 0) pane(s) else FrameLayout(s.activity).apply { background = LiquidGlassDrawable(10f).apply { backdropSource = source } }
            s.add(panel, 10, 10, 200, 200)
            fun ways() = ways((panel as? GlassSurface ?: panel.background as GlassSurface).recording!!)
            repeat(3) { s.shot() }
            assertEquals(2, ways())
            hidden.visibility = View.INVISIBLE
            repeat(3) { s.shot() }
            assertEquals(1, ways())
            s.root.removeView(hidden)
            panel.addView(hidden)
            repeat(3) { s.shot() }
            hidden.visibility = View.VISIBLE
            repeat(3) { s.shot(); assertEquals(1, ways()) }
        }
    }

    /** Much glass that comes at once behind other glass is counted in the very frame it comes in. */
    @Test
    fun newGlassIsCountedBeforeItIsShown() {
        val s = Stage(300, 300)
        Contents.most = 3
        val box = s.add(FrameLayout(s.activity), 0, 0, 200, 200)
        val front = s.add(pane(s), 20, 20, 150, 150)
        repeat(3) { s.shot() }
        repeat(20) { box.addView(pane(s), FrameLayout.LayoutParams(150, 150)) }
        repeat(4) {
            s.shot()
            val n = ways(front.recording!!)
            assertTrue("frame $it: $n ways", n <= Contents.most * Contents.most)
        }
    }

    /**
     * Was: exponentially many. Counted here by going all the ways a frame goes, not from what [Contents] has noted.
     * The bounds are those of verify/proofs/paths.cpp for one recording. Two kinds of glass show more than one: a
     * [ScrollEdgeBlurView] a weakly and a strongly blurred one, a control on a glass panel that of the panel, too.
     */
    @Test
    fun aFrameNeverGoesTooOftenThroughTheSameGlass() {
        val found = listOf(50219, 50347, 60109, 60227, 60261, 60451, 70105, 70251, 70440)  // each of these went wrong once
        for (seed in (300 until 312) + found) {
            val random = Random(seed)
            val s = Stage(240, 300)
            val most = 2 + seed / 2 % 4
            Contents.most = most
            val containers = tree(s, random, sourcesAnywhere = false)
            fun surface(v: View) = if (v is ScrollEdgeBlurView) v.surface else v as? GlassSurface ?: v.background as? GlassSurface
            fun recordings(v: View): Int {
                val panel = surface(v)?.glassBackdropSource?.let { SharedBackdrop.anchorFor(v, it) }
                return (1 + (panel?.let { recordings(it) } ?: 0)) * if (v is ScrollEdgeBlurView) 2 else 1
            }
            fun check(what: String, limit: (Int) -> Int) = all(s.root).filter(BackdropCapture::isDrawn).forEach { v ->
                val n = ways(surface(v)?.recording ?: return@forEach)
                val most = limit(recordings(v))
                assertTrue("seed $seed, $what: $n ways to ${v.javaClass.simpleName}, most $most", n <= most)
            }
            repeat(8) {
                val what = List(1 + random.nextInt(3)) { change(s, random, containers, fades = true) }
                repeat(6) { n ->
                    if (seed % 2 == 0) s.root.invalidate()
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
