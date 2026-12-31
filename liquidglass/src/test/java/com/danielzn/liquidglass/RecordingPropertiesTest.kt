package com.danielzn.liquidglass

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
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
            s.shot()
            val paths = recordings(s).map { it.paths }
            assertTrue("$kind: ${paths.size}", paths.size >= 60)
            assertTrue("$kind: $paths", paths.all { it <= 2 * Contents.most })
            assertEquals("$kind: and then it rests", 0, records { s.shot(); s.shot() })
        }
    }

    /**
     * Was: HWUI ran the lens or blur of a pane again for every pane in front that cuts it off elsewhere. As a layer it
     * is rendered once. Glass that nothing shows has none, unless it samples outward: a layer takes memory. (Hidden
     * glass still counts, and views with a translation count as being everywhere, as they do for the framework.)
     */
    @Test
    fun glassIsALayerWhileOtherGlassShowsIt() {
        var alone = 0
        for (seed in 0 until 12) {
            val random = Random(seed)
            val s = Stage(300, 300)
            val panes = MutableList(7) {
                s.add(glassOf(s, random.nextInt(3), s.root), random.nextInt(240), random.nextInt(240), 20 + random.nextInt(60), 20 + random.nextInt(60))
                    .also { if (it is LiquidGlassView && random.nextInt(4) == 0) it.refractionOutward = true }
            }
            repeat(8) { step ->
                when (random.nextInt(4)) {
                    0 -> panes[random.nextInt(panes.size)].apply { translationX = random.nextInt(-60, 60).toFloat() }
                    3 -> panes[random.nextInt(panes.size)].apply {
                        layoutParams = (layoutParams as FrameLayout.LayoutParams).apply { leftMargin = random.nextInt(240); topMargin = random.nextInt(240) }
                    }
                    1 -> panes[random.nextInt(panes.size)].apply { visibility = if (isShown) View.GONE else View.VISIBLE }
                    else -> if (panes.size > 2) s.root.removeView(panes.removeAt(random.nextInt(panes.size)))
                }
                repeat(4) { s.shot() }
                panes.forEachIndexed { i, pane ->
                    if (!pane.isShown) return@forEachIndexed
                    val at = Rect().also { pane.getHitRect(it) }
                    val surface = if (pane is LiquidGlassView) pane else pane.background
                    val backdrop = ReflectionHelpers.getField<BackdropNode>(surface, "behind")
                    val isLayer = ReflectionHelpers.getField<RenderNode>(backdrop, "layer").useCompositingLayer
                    val samplesOutward = pane is LiquidGlassView && pane.refractionOutward && pane.debugApiLevelCap > 32
                    fun isNear(by: Int, hidden: Boolean) = panes.drop(i + 1).any { front -> (hidden || front.isShown) &&
                        Rect().also { front.getHitRect(it); it.inset(-by, -by) }.let { Rect.intersects(it, at) }
                    }
                    val what = "seed $seed step $step pane $i of ${panes.map { it.isShown }}"
                    if (samplesOutward || isNear(0, hidden = false)) assertTrue("$what: a layer", isLayer)
                    else if (pane.matrix.isIdentity && !isNear(100, hidden = true)) {
                        assertTrue("$what: no layer", !isLayer)
                        alone++
                    }
                }
            }
        }
        assertTrue("$alone", alone > 25)
    }

    /** A source that doesn't contain the glass can't tell where the glass goes with its containers. */
    @Test
    fun glassFollowsWhereItsContainersGo() {
        for (kind in 0..2) for (way in 0..2) {
            val s = Stage()
            val outer = s.add(FrameLayout(s.activity), 0, 0, 300, 400)
            val box = s.add(FrameLayout(s.activity), 20, 20, 200, 200, outer)
            val glass = s.add(glassOf(s, kind, s.backdrop), 20, 20, 120, 90, box)
            (glass.background as? LiquidGlassDrawable)?.tracksPosition = true
            repeat(2) { s.shot() }
            when (way) {
                0 -> box.offsetTopAndBottom(130)
                1 -> box.translationX = 37f
                else -> outer.scrollBy(0, -60)
            }
            repeat(2) { s.shot() }
            val shown = s.shot()
            box.invalidate()
            glass.invalidate()
            glass.background?.invalidateSelf()
            assertEquals("kind $kind, way $way", 0, shown.difference(s.shot()))
        }
    }

    /** Was: a drawable that shouldn't be recorded again when its host moves was. */
    @Test
    fun glassThatDoesNotTrackItsPositionKeepsItsRecording() {
        for (follows in listOf(false, true)) {
            val s = Stage()
            val host = s.add(FrameLayout(s.activity), 20, 20, 120, 90)
            host.background = LiquidGlassDrawable(10f).apply { backdropSource = s.root; tracksPosition = follows }
            repeat(3) { s.shot() }
            listOf({ host.translationX = 30f }, { host.offsetTopAndBottom(40) }).forEachIndexed { i, move ->
                assertEquals("follows $follows, move $i", follows, records { move(); s.shot(); s.shot() } > 0)
            }
        }
    }

    /** All other glass counts again what is behind it when a count changed, and only then. */
    @Test
    fun glassRecordedAgainAsItWasIsNotCountedAgain() {
        for (kind in 0..3) {
            val s = Stage()
            val source = s.add(FrameLayout(s.activity).apply { setBackgroundColor(Color.RED) }, 0, 0, 300, 400)
            s.add(glassOf(s, 0, source), 0, 0, 80, 80, source)
            s.add(glassOf(s, kind, source), 20, 20, 120, 90, source)
            repeat(4) { s.shot() }
            val counts = Contents.counts
            assertTrue("kind $kind", records { source.background = ColorDrawable(Color.GREEN); s.shot(); s.shot() } > 0)
            assertEquals("kind $kind", counts, Contents.counts)
        }
    }

    /** The picture that the controls on a panel share has the panel's material in it, as it is and as large as it is. */
    @Test
    fun aControlShowsTheNewMaterialOfItsPanel() {
        for (kind in 0..2) for (lens in listOf(true, false)) {
            fun shot(replaced: Boolean, grown: Boolean): Picture {
                val s = Stage()
                fun material(look: GlassLook) = LiquidGlassDrawable(10f, look).apply { backdropSource = s.root; lensEnabled = lens }
                val panel = s.add(FrameLayout(s.activity), 30, 30, if (grown) 90 else 240, 240)
                val look = GlassLook(blurRadius = 30f, tint = 0x8000ff00.toInt())
                panel.background = material(if (replaced) GlassLook(blurRadius = 2f, tint = 0x40ff0000) else look)
                s.add(glassOf(s, kind, s.root), 10, 60, 120, 90, panel)
                if (replaced || grown) repeat(3) { s.shot() }
                if (replaced) panel.background = material(look)
                if (grown) panel.layoutParams = panel.layoutParams.apply { width = 240 }
                repeat(3) { s.shot() }
                return s.shot()
            }
            val expected = shot(replaced = false, grown = false)
            assertEquals("kind $kind, lens $lens, replaced", 0, expected.difference(shot(replaced = true, grown = false)))
            assertEquals("kind $kind, lens $lens, grown", 0, expected.difference(shot(replaced = false, grown = true)))
        }
    }

    /** The same, however the glass gets there: behind what is already recorded, one by one or all at once. */
    @Test(timeout = 60_000)
    fun glassThatComesLaterCountsAsWell() {
        for (kind in listOf("lens", "edge", "drawable", "panel")) for (how in 0..3) {
            val s = Stage(120, 120)
            val boxes = List(28) { s.add(FrameLayout(s.activity), 0, 0, 100, 100) }
            if (how == 3) boxes.forEachIndexed { i, box -> addGlass(s, kind, i, box); box.visibility = View.INVISIBLE }
            s.shot()
            for (i in 27 downTo 0) {  // from the front to the back
                when (how) {
                    0, 1 -> addGlass(s, kind, i, boxes[i])
                    2 -> if (i % 2 == 0) { addGlass(s, kind, i, boxes[i + 1]); addGlass(s, kind, i, boxes[i]) }
                    else -> boxes[i].visibility = View.VISIBLE
                }
                if (how != 1) s.shot()  // no frame may take for ever, also not the first one with new glass
            }
            repeat(3) { s.shot() }
            val paths = recordings(s).map { it.paths }
            assertTrue("$kind, way $how: $paths", paths.size >= 28 && paths.all { it <= 2 * Contents.most })
            assertEquals("$kind, way $how: and then it rests", 0, records { s.shot(); s.shot() })
        }
    }

    private fun drawWindow(window: Window) {
        val b = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(window, b, { }, Handler(Looper.getMainLooper()))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun records(body: () -> Unit): Int { val n = GlassStats.lensRecords; body(); return (GlassStats.lensRecords - n).toInt() }

    private fun glassOf(s: Stage, kind: Int, source: View): View = when (kind) {
        0 -> LiquidGlassView(s.activity).apply { backdropSource = source }
        1 -> LiquidGlassView(s.activity).apply { backdropSource = source; debugApiLevelCap = 31; enableChromaticAberration = false }
        2 -> FrameLayout(s.activity).apply { background = LiquidGlassDrawable(10f, GlassLook(blurRadius = 4f)).apply { backdropSource = source } }
        else -> ScrollEdgeBlurView(s.activity)
    }

    /**
     * Was: a recording leaves out what doesn't touch it, and a view that came there later (a list's row, scrolled
     * under a bar) stayed out until some view was added, removed or hidden.
     */
    @Test
    fun glassShowsWhatEntersItsArea() {
        for (inside in listOf(false, true)) for (kind in 0..3) for (way in 0..3) {
            if (kind == 3 && !inside) continue
            val s = Stage()
            val source = s.add(FrameLayout(s.activity).apply { setBackgroundColor(Color.RED) }, 0, 0, 300, 500)
            val row = s.add(View(s.activity).apply { setBackgroundColor(Color.GREEN) }, 0, 360, 300, 130, source)
            s.add(glassOf(s, kind, source), 50, 50, 150, 100, if (inside) source else s.root)
            fun isGreen() = s.shot()[125, 60].let { Color.green(it) > 150 && Color.red(it) < 100 }
            assertTrue(!isGreen())
            for (there in listOf(true, false)) {
                val by = if (there) -320 else 320
                when (way) {
                    0 -> row.offsetTopAndBottom(by)
                    1 -> row.translationY += by
                    2 -> { row.layoutParams = (row.layoutParams as FrameLayout.LayoutParams).apply { topMargin += by } }
                    else -> { row.top += by; row.bottom += by }
                }
                repeat(2) { s.shot() }
                assertEquals("kind $kind, way $way, inside $inside", there, isGreen())
            }
            Stage.closeLast()
        }
    }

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
            val glass = glassOf(s, kind, source)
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

    /**
     * The shared picture of a panel that slides isn't made anew in every frame, but it is when what is in it changed.
     * Was: the panel's material stayed in it where the panel was at first, also when that came to rest there.
     */
    @Test
    fun controlsOfASlidingPanelShowWhatIsThere() {
        for (kind in 0..2) for (painted in listOf(false, true)) {
            fun stage(x: Float): Pair<Stage, FrameLayout> {
                val s = Stage()
                val source = if (painted) Painted(s, Color.RED, true) else FrameLayout(s.activity)
                s.add(source, 0, 0, 300, 300)
                val panel = FrameLayout(s.activity)
                // Glass over tiles; and round, so that the control lies half over the panel and half over its source
                panel.background = LiquidGlassDrawable(90f, GlassLook(blurRadius = 2f)).apply { backdropSource = if (painted) source else s.root }
                panel.translationX = x
                s.add(panel, 20, 20, 240, 240, source)
                s.add(glassOf(s, kind, if (painted) source else s.root), 0, 0, 120, 120, panel)
                repeat(3) { s.shot() }
                return s to panel
            }
            val expected = stage(45f).first.shot()
            val (s, panel) = stage(5f)
            val n = sharedRecords { for (x in 10..45 step 5) { panel.translationX = x.toFloat(); s.shot() } }
            if (!painted) assertEquals("kind $kind", 0, n)
            assertEquals("kind $kind, painted $painted", 0, expected.difference(s.shot()))
            val source = panel.parent as? Painted ?: continue
            source.color = Color.GREEN
            source.invalidate()
            repeat(3) { s.shot() }
            val c = s.shot()[82, 37]
            assertTrue("kind $kind: %08x".format(c), Color.green(c) > 150 && Color.red(c) < 100)
        }
    }

    private fun sharedRecords(body: () -> Unit): Int { val n = GlassStats.sharedRecords; body(); return GlassStats.sharedRecords - n }

    /**
     * Was: HWUI empties the nodes of what isn't in the picture for one frame, but the recording was thought to be
     * still there: glass whose drawable was taken away and given back (a selector: every loss of focus) was empty.
     */
    @Test
    fun glassLooksTheSameWhenItIsBack() {
        for (kind in 0..7) for (way in 0..5) {
            val s = Stage()
            fun drawable() = LiquidGlassDrawable(10f, GlassLook(blurRadius = 4f)).apply { backdropSource = s.root; tracksPosition = kind == 2 }
            val focused = intArrayOf(android.R.attr.state_selected)
            val group = s.add(FrameLayout(s.activity), 20, 20, 260, 260)
            if (kind > 5) group.background = drawable()  // the glass is a control on this panel, and goes without it
            val glass = when (kind) {
                0, 1, 2, 3 -> glassOf(s, kind, s.root)
                6, 7 -> glassOf(s, if (kind == 6) 0 else 2, s.root)
                4 -> FrameLayout(s.activity).apply { background = drawable().also { it.setLook(GlassLook(blurRadius = 4f, convex = true)) } }
                else -> FrameLayout(s.activity).apply {  // controls that share the backdrop of a panel
                    background = drawable()
                    addView(LiquidGlassView(s.activity).apply { backdropSource = s.root }, FrameLayout.LayoutParams(60, 60))
                }
            }
            s.add(glass, 30, 30, 150, 150, group)
            if (way == 5 && glass.background is LiquidGlassDrawable) glass.background = StateListDrawable().apply {
                addState(focused, ColorDrawable(Color.RED))
                addState(intArrayOf(), drawable())
            }
            s.shot()
            val before = s.shot()
            val drawn = glass.background
            fun away(yes: Boolean) = when (way) {
                0 -> glass.visibility = if (yes) View.INVISIBLE else View.VISIBLE
                1 -> group.visibility = if (yes) View.GONE else View.VISIBLE
                2 -> if (yes) group.removeView(glass) else group.addView(glass)
                3 -> glass.background = if (yes) null else drawn
                4 -> glass.offsetLeftAndRight(if (yes) 400 else -400).also { group.invalidate() }
                else -> glass.isSelected = yes
            }
            if (kind in listOf(0, 1, 3, 6) && (way == 3 || way == 5)) continue  // has no background
            for (frames in 1..2) {
                away(true)
                repeat(frames) { s.shot() }
                away(false)
                s.shot()
                assertEquals("kind $kind, way $way", 0, before.difference(s.shot()))
            }
            Stage.closeLast()
        }
    }

    /**
     * Was: with enableDynamicBackground, which every screen is told to set, the window drew all glass again at every
     * frame of the display for ever. Now it draws when something changes, and that has to be everything.
     */
    @Test
    fun glassFollowsEveryChangeAndLetsTheWindowRest() {
        for (cap in listOf(Int.MAX_VALUE, 31, 28, null)) for (elsewhere in listOf(false, true)) {
            if (cap == null && elsewhere) continue  // a drawable has no enableDynamicBackground
            val s = Stage()
            val source = s.add(FrameLayout(s.activity), 0, 0, 300, 400)
            val content = s.add(Painted(s, Color.RED, false), 0, 0, 600, 800, source)
            val glass = if (cap == null) FrameLayout(s.activity).apply {
                background = LiquidGlassDrawable(10f, GlassLook(blurRadius = 0f)).apply { backdropSource = source }
            } else LiquidGlassView(s.activity).apply {
                debugApiLevelCap = cap; enableChromaticAberration = false; blurAmount = 0f
                enableDynamicBackground = true
                backdropSource = source
            }
            var drawsChildren = true
            val box = object : FrameLayout(s.activity) {
                override fun dispatchDraw(canvas: Canvas) { if (drawsChildren) super.dispatchDraw(canvas) }
            }
            box.addView(glass, FrameLayout.LayoutParams(100, 100))
            val dialog = if (elsewhere) Dialog(s.activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen).apply {
                setContentView(FrameLayout(context).apply { addView(box, FrameLayout.LayoutParams(200, 200)) }); show()
            } else null
            if (dialog == null) s.add(box, 20, 20, 200, 200)
            // Nothing draws by itself here: what is scheduled is drawn, and what that schedules is drawn in the next frame
            val scheduled = BooleanArray(2)
            s.root.viewTreeObserver.addOnPreDrawListener { scheduled[0] = true; true }
            box.viewTreeObserver.addOnPreDrawListener { scheduled[1] = true; true }
            fun draws(frames: Int): Int {
                var n = 0
                repeat(frames) {
                    scheduled.fill(false)
                    s.frame()
                    if (scheduled[0]) s.shot()
                    if (scheduled[1]) { n++; if (dialog != null) drawWindow(dialog.window!!) }
                }
                return n
            }
            s.shot()
            if (dialog != null) drawWindow(dialog.window!!)
            val what = "cap $cap, in another window $elsewhere"
            fun settles(change: String) {
                draws(5)
                assertEquals("$what, after $change: frames drawn in a second at rest", 0, draws(60))
            }
            settles("nothing")
            fun follows(change: String, body: () -> Unit) {
                body()
                assertTrue("$what: $change was not noticed", draws(3) > 0)
                settles(change)
            }
            follows("new content") { content.color = Color.GREEN; content.invalidate() }
            follows("a scrolled source") { source.scrollBy(0, 30) }
            follows("a view moved in the source") { content.translationX = -20f }
            follows("the glass moved") { box.translationY = 40f }
            follows("the glass laid out elsewhere") { glass.offsetLeftAndRight(10) }
            // It isn't drawn there, and asking for that at every frame would never end
            follows("the glass outside of its container") { glass.offsetLeftAndRight(500) }
            follows("the glass moved there") { glass.offsetLeftAndRight(10); box.invalidate() }
            follows("the glass inside again") { glass.offsetLeftAndRight(-510) }
            follows("the glass not drawn by its container") { drawsChildren = false; glass.offsetLeftAndRight(10); box.invalidate() }
            follows("the glass drawn again") { drawsChildren = true; glass.offsetLeftAndRight(-10); box.invalidate() }
            follows("the glass without a width") { glass.right = glass.left; box.translationY = 30f }
            follows("the glass with a width") { glass.right = glass.left + 100; box.translationY = 40f }
            if (dialog == null) {
                assertTrue("$what: " + "%08x".format(s.shot()[70, 110]), s.shot()[70, 110].let { Color.green(it) > 150 && Color.red(it) < 100 })
                Painted(s, Color.RED, false).let { s.add(it, 0, 0, 600, 800, source) }
                draws(3)
                assertTrue("$what: a new view", s.shot()[70, 110].let { Color.red(it) > 150 && Color.green(it) < 100 })
            }
            dialog?.dismiss()
            Stage.closeLast()
        }
    }

    /** What isn't drawn stays changed. */
    @Test
    fun aChangeIsAskedForOnceUntilItIsDrawn() {
        val s = Stage()
        var redraws = 0
        val watch = RedrawWatch({ true }, { redraws++ })
        watch.start(s.add(View(s.activity), 0, 0, 100, 100))
        for (n in 1..3) {
            repeat(5) { watch.onPreDraw() }
            assertEquals(n, redraws)
            watch.onDrawn()
        }
        watch.stop()
    }

    /** The source's own background, which the recording refers to by its node, may come, go and be replaced. */
    @Test
    fun glassFollowsTheSourcesBackground() {
        for (inside in listOf(false, true)) for (kind in 0..2) {
            val s = Stage()
            val under = s.add(View(s.activity).apply { setBackgroundColor(Color.BLUE) }, 0, 0, 300, 300)
            val source = s.add(FrameLayout(s.activity), 0, 0, 300, 300)
            s.add(glassOf(s, kind, if (inside) s.root else source), 50, 50, 150, 150, if (inside) source else s.root)
            for (color in listOf(Color.RED, Color.GREEN, null, Color.RED, null, Color.GREEN)) {
                source.background = color?.let { ColorDrawable(it) }
                s.shot()
                val seen = s.shot()[125, 125]
                val shown = color ?: if (inside) Color.BLUE else continue
                fun main(c: Int) = listOf(Color.red(c), Color.green(c), Color.blue(c)).let { it.indexOf(it.max()) }
                assertEquals("inside $inside, kind $kind, %08x instead of %08x".format(seen, shown), main(shown), main(seen))
            }
            assertTrue(under.isShown)
            Stage.closeLast()
        }
    }

    /**
     * Glass without any effect is invisible, wherever it is: what it shows is what lies there, at its place. Was
     * (3476336): shifted by as much as a container on the way was scrolled.
     */
    @Test
    fun glassWithoutEffectIsInvisible() {
        for (seed in 0 until 40) {
            val place = Rect()
            val shots = listOf(false, true).map { withGlass ->
                val random = Random(seed)
                val s = Stage()
                val path = arrayListOf<ViewGroup>(s.root)
                fun scroll(v: View) { if (random.nextBoolean()) v.scrollTo(random.nextInt(-20, 20), random.nextInt(-20, 20)) }
                repeat(1 + random.nextInt(4)) {
                    val to = path.last()
                    // What lies behind on this level, itself scrolled or moved, and then the container with the glass
                    repeat(random.nextInt(3)) {
                        val v = s.add(FrameLayout(s.activity), random.nextInt(60), random.nextInt(60), 200, 220, to)
                        s.add(Tiles(s.activity, 9 + random.nextInt(9)), 0, 0, 150, 260, v)
                        scroll(v)
                        if (random.nextInt(3) == 0) v.translationX = random.nextInt(-30, 30).toFloat()
                    }
                    path += s.add(FrameLayout(s.activity), random.nextInt(40), random.nextInt(40), 260, 300, to)
                    if (random.nextBoolean()) path.last().translationY = random.nextInt(30).toFloat()
                    scroll(path.last())
                }
                val at = List(2) { 20 + random.nextInt(60) }
                val source = path[random.nextInt(path.size)]
                val look = GlassLook(blurRadius = 0f, refraction = 0f, dispersion = 0f, specular = 0f, saturation = 100f)
                if (withGlass) s.add(FrameLayout(s.activity).apply { background = LiquidGlassDrawable(0f, look).apply { backdropSource = source } }, at[0], at[1], 120, 130, path.last())
                // What a source draws is all that its glass can show
                if (source !== s.root) s.backdrop.visibility = View.INVISIBLE
                if (source !== s.root) for (g in path.subList(0, path.indexOf(source))) for (i in 0 until g.childCount) if (g.getChildAt(i) !in path) g.getChildAt(i).visibility = View.INVISIBLE
                if (withGlass) {
                    val here = IntArray(2)
                    val root = IntArray(2)
                    path.last().getChildAt(path.last().childCount - 1).getLocationOnScreen(here)
                    s.root.getLocationOnScreen(root)
                    place.set(0, 0, 120, 130)
                    place.offset(here[0] - root[0], here[1] - root[1])
                }
                s.shot()
                s.shot()
            }
            // But for its outline, where half of a pixel is glass
            val inner = Rect(place).apply { inset(1, 1) }
            for (y in 0 until shots[0].height) for (x in 0 until shots[0].width) {
                if (place.contains(x, y) && !inner.contains(x, y)) continue
                assertTrue("seed $seed: wrong at $x, $y", shots[0][x, y] == shots[1][x, y])
            }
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
