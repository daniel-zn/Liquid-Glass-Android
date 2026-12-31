package com.danielzn.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.random.Random

/** What the glass shows and when it records, on real views drawn by HWUI. "was:" and commit ids name fixed bugs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h600dp-hdpi")
class GlassPropertiesTest {

    @Before fun nativeCode() = HostNative.require()
    @After fun close() = Stage.closeLast()

    private fun Stage.glass(x: Int, y: Int, w: Int, h: Int, to: ViewGroup = root, look: GlassLook = GlassLook(blurRadius = 6f)): View {
        val v = View(activity)
        v.background = LiquidGlassDrawable(24f, look).apply { backdropSource = root }
        return add(v, x, y, w, h, to)
    }

    private val View.drawable get() = background as LiquidGlassDrawable

    private inline fun records(body: () -> Unit): Int {
        val before = GlassStats.lensRecords
        body()
        return GlassStats.lensRecords - before
    }

    // ---- when it records ------------------------------------------------------------------------

    /** 1ec5648: a redraw of the host for any reason re-rendered blur and lens. */
    @Test
    fun recordsOnlyWhenTheBackdropChanged() {
        val s = Stage()
        val v = s.glass(40, 60, 160, 90)
        val g = s.add(LiquidGlassView(s.activity), 40, 200, 160, 90)
        val other = s.add(View(s.activity), 0, 0, 30, 30)
        s.root.removeView(other)
        s.root.addView(other, 1, FrameLayout.LayoutParams(30, 30))
        repeat(2) { s.shot() }  // new glass is drawn twice, as other glass may have to count it
        val random = Random(1)
        repeat(60) { i ->
            val quiet: Pair<String, () -> Unit>? = when (random.nextInt(7)) {
                0 -> "host redraws" to { v.invalidate(); g.redraw() }
                1 -> "a press" to { g.scaleX = random.nextFloat() * 0.2f + 0.9f; g.scaleY = g.scaleX; g.redraw() }
                2 -> "the look" to { v.drawable.setLook(GlassLook(blurRadius = 6f, dim = random.nextFloat())) }
                3 -> "the light" to { g.edgeHighlightOpacity = random.nextInt(100).toFloat() }
                4 -> "what is in front" to { (s.root.getChildAt(s.root.childCount - 1)).alpha = random.nextFloat() }
                5 -> "nothing" to {}
                else -> null
            }
            if (quiet != null) {
                val n = records { quiet.second(); s.shot() }
                assertEquals("step $i: ${quiet.first}", 0, n)
                return@repeat
            }
            val change: Pair<String, () -> Unit> = when (random.nextInt(4)) {
                0 -> "moved" to { v.translationX += 3f; v.invalidate(); g.translationY += 2f; g.redraw() }
                1 -> "asked" to { v.drawable.invalidateBackdrop(); g.invalidate() }
                2 -> "a view behind appears or goes" to {
                    other.visibility = if (other.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
                    v.invalidate(); g.redraw()
                }
                else -> "a view behind is resized and scrolled" to {
                    s.root.scrollTo(0, (s.root.scrollY + 1) % 5); v.invalidate(); g.redraw()
                }
            }
            val n = records { change.second(); s.shot() }
            assertEquals("step $i: ${change.first}", 2, n)
        }
    }

    /**
     * Was: glass that isn't drawn (scrolled out of its container) asked for a redraw at every frame, for ever.
     * Traversals here never draw, which is just that case.
     */
    @Test
    fun glassOutOfSightLetsTheWindowRest() {
        val s = Stage()
        val glass = List(5) { s.glass(10, 10 + 70 * it, 100, 60) }
        s.shot()
        var frames = 0
        s.root.viewTreeObserver.addOnPreDrawListener { frames++; true }
        val random = Random(8)
        repeat(20) {
            glass[random.nextInt(5)].translationX += 1f + random.nextInt(9)
            if (random.nextBoolean()) s.backdrop.visibility = if (random.nextBoolean()) View.VISIBLE else View.INVISIBLE
            val before = frames
            s.frame(30)
            assertTrue("${frames - before} frames after one change", frames - before <= 3)
        }
        assertEquals("and is right once it is seen again", 5, records { s.shot() })
    }

    /** aa7d46a (glass in containers froze), 3476336 (stale caches): the glass follows its backdrop. */
    @Test
    fun followsWhatIsBehindItInEveryContainer() {
        val random = Random(2)
        val colors = List(12) { Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) }
        // what glass shows that was made over that colour
        val newDrawable = colors.map { freshPicture(it, false) }
        val newView = colors.map { freshPicture(it, true) }
        val s = Stage()
        val behind = s.add(View(s.activity), 0, 0, 320, 420)
        val box = FrameLayout(s.activity)
        s.add(box, 20, 200, 280, 120)
        val glass = listOf(
            s.glass(20, 20, 100, 60), s.glass(130, 20, 100, 60),       // neighbours, within each other's margin
            s.glass(0, 0, 90, 60, box), s.glass(100, 0, 90, 60, box),
            s.add(LiquidGlassView(s.activity).apply { backdropSource = s.root; enableEdgeHighlight = false }, 200, 0, 80, 60, box)
        )
        val chips = LiquidGlassChipGroup(s.activity)
        s.add(chips, 20, 330, 280, 80)
        repeat(3) { chips.addView(LiquidGlassChip(s.activity).apply { text = "$it"; backdropSource = s.root }) }
        repeat(colors.size) {
            val color = colors[it]
            behind.setBackgroundColor(color)
            val picture = s.shot()
            for (v in glass) {
                val at = IntArray(2)
                v.getLocationInWindow(at)
                val seen = picture[at[0] + v.width / 2, at[1] + v.height / 2]
                val fresh = (if (v is LiquidGlassView) newView else newDrawable)[it]
                assertTrue("$it: shows ${Integer.toHexString(seen)} over ${Integer.toHexString(color)}, new glass ${Integer.toHexString(fresh)}",
                    Picture.distance(seen, fresh) <= 2)
            }
        }
    }

    private fun freshPicture(color: Int, view: Boolean): Int {
        val s = Stage()
        s.backdrop.visibility = View.INVISIBLE
        s.root.setBackgroundColor(color)
        val v = if (view) {
            s.add(LiquidGlassView(s.activity).apply { backdropSource = s.root; enableEdgeHighlight = false }, 60, 60, 90, 60)
        } else s.glass(60, 60, 90, 60)
        return s.shot()[60 + v.width / 2, 60 + v.height / 2]
    }

    /** a6abdc8, 49ebca8 (issue 12), 308eb76, 5a0d03c: glass recorded glass, without end or exponentially often. */
    @Test
    fun anyTreeOfGlassDrawsWithoutCyclesInLinearTime() {
        val random = Random(3)
        repeat(12) { round ->
            val s = Stage()
            val containers = arrayListOf<ViewGroup>(s.root)
            val count = 4 + random.nextInt(9)
            repeat(count) { i ->
                val to = containers[random.nextInt(containers.size)]
                val source = if (random.nextBoolean()) s.root else null
                val v: View = when (random.nextInt(3)) {
                    0 -> LiquidGlassView(s.activity).apply { backdropSource = source }
                    1 -> FrameLayout(s.activity).apply { background = LiquidGlassDrawable(10f, GlassLook(blurRadius = 4f)).apply { backdropSource = source } }
                    else -> FrameLayout(s.activity)
                }
                s.add(v, random.nextInt(120), random.nextInt(160), 60 + random.nextInt(120), 60 + random.nextInt(120), to)
                if (v is ViewGroup) containers.add(v)
                if (i % 3 == 0) v.scrollTo(random.nextInt(8), random.nextInt(8))
            }
            val first = records { s.shot() }
            assertTrue("round $round: $first recordings for $count glass views", first <= 6 * count)
            // Glass first drawn within another's recording is recorded once more, on its own
            val more = records { repeat(3) { s.shot() } }
            assertTrue("round $round: $more more", more <= count)
            assertEquals("round $round: and then it rests", 0, records { s.shot(); s.shot() })
        }
    }

    /** 901baba: a panel that slid or faded in recorded its shared backdrop on every frame. */
    @Test
    fun aMovingPanelIsRecordedWhenItSettles() {
        val s = Stage()
        val panel = FrameLayout(s.activity)
        panel.background = LiquidGlassDrawable(20f).apply { backdropSource = s.root }
        s.add(panel, 20, 20, 280, 300)
        val controls = List(6) { s.glass(10 + it % 3 * 90, 20 + it / 3 * 100, 80, 80, panel) }
        s.shot()
        fun shared(body: () -> Unit): Int { val n = GlassStats.sharedRecords; body(); return GlassStats.sharedRecords - n }
        assertEquals(0, shared { s.shot() })
        assertEquals("while it moves", 0, shared {
            for (i in 1..10) { panel.translationY = 40f - i * 3; panel.alpha = i / 11f; controls.forEach { it.invalidate() }; s.shot() }
        })
        assertEquals("one for the panel, not one for each control", 1, shared {
            panel.translationY = 0f; panel.alpha = 1f
            controls.forEach { it.drawable.invalidateBackdrop() }
            s.shot()
        })
    }

    /** 44ad72c: scrolling an item rebuilt its lens parameters. */
    @Test
    fun movingTheBoundsKeepsTheLens() {
        val s = Stage()
        val v = s.glass(40, 60, 200, 200)
        val field = LiquidGlassDrawable::class.java.getDeclaredField("params").apply { isAccessible = true }
        s.shot()
        v.drawable.setBounds(0, 0, 100, 50)
        s.shot()
        val params = field.get(v.drawable)
        for (i in 1..20) {
            v.drawable.setBounds(i, 2 * i, i + 100, 2 * i + 50)
            s.shot()
            assertSame(params, field.get(v.drawable))
        }
        v.drawable.setBounds(0, 0, 101, 50)
        s.shot()
        assertFalse(params === field.get(v.drawable))
    }

    // ---- what it shows ---------------------------------------------------------------------------

    /** 49ebca8 (issue 12): with a source above its parent, glass crashed or showed the wrong place. */
    @Test
    fun showsTheSamePictureHoweverDeepItIsNested() {
        val random = Random(4)
        val flat = Stage().let { s -> s.glass(60, 80, 160, 100); s.shot() }
        repeat(10) { round ->
            val s = Stage()
            var to: ViewGroup = s.root
            var x = 60
            var y = 80
            repeat(1 + random.nextInt(4)) {
                val dx = random.nextInt(-10, 20)
                val dy = random.nextInt(-10, 20)
                val sx = random.nextInt(0, 15)
                val sy = random.nextInt(0, 15)
                val box = FrameLayout(s.activity).apply { clipChildren = false }
                s.add(box, dx, dy, 320, 420, to)
                box.scrollTo(sx, sy)
                x -= dx - sx
                y -= dy - sy
                to = box
            }
            val v = View(s.activity)
            v.background = LiquidGlassDrawable(24f, GlassLook(blurRadius = 6f)).apply { backdropSource = s.root }
            to.addView(v, FrameLayout.LayoutParams(160, 100).apply { leftMargin = 0 })
            v.translationX = x.toFloat()
            v.translationY = y.toFloat()
            s.frame()
            assertTrue("round $round: ${s.shot().difference(flat)}", s.shot().difference(flat) <= 1)
        }
    }

    /** af32ed2: inside a container drawable the glass didn't find its view. */
    @Test
    fun showsTheSamePictureInsideContainerDrawables() {
        val wraps = listOf<(Drawable) -> Drawable>(
            { StateListDrawable().apply { addState(intArrayOf(), it) } },
            { LayerDrawable(arrayOf(ColorDrawable(0), it)) },
            { InsetDrawable(it, 0) }
        )
        val plain = Stage().let { s -> s.glass(60, 80, 160, 100); s.shot() }
        val random = Random(5)
        repeat(8) {
            val s = Stage()
            var d: Drawable = LiquidGlassDrawable(24f, GlassLook(blurRadius = 6f)).apply { backdropSource = s.root }
            repeat(1 + random.nextInt(4)) { d = wraps[random.nextInt(wraps.size)](d) }
            s.add(View(s.activity).apply { background = d }, 60, 80, 160, 100)
            assertEquals(0, s.shot().difference(plain))
        }
    }

    /** c6f2d18: a fading glass jumped from nothing to all. */
    @Test
    fun alphaBlendsTheGlassWithWhatIsBehindIt() {
        val s = Stage()
        val without = s.shot()
        val v = s.glass(60, 80, 160, 100)
        val whole = s.shot()
        for (alpha in 0..255 step 15) {
            v.drawable.alpha = alpha
            val p = s.shot()
            for (y in 80 until 180 step 7) for (x in 60 until 220 step 7) for (c in 0..16 step 8) {
                fun of(q: Picture) = q[x, y] shr c and 255
                val want = of(without) + (of(whole) - of(without)) * alpha / 255f
                assertTrue("alpha $alpha at $x, $y: ${of(p)} for $want", abs(of(p) - want) <= 3f)
            }
        }
    }

    /** Glass over a picture that moved shows the moved glass: nothing flickers while it scrolls. */
    @Test
    fun scrollingContentDoesNotFlicker() {
        for (blur in listOf(6f, 22f, 60f)) {
            fun at(scale: Float, shift: Int): Picture {
                val s = Stage()
                s.root.clipChildren = false
                s.backdrop.translationY = shift.toFloat()
                s.root.setBackgroundColor(Color.GRAY)
                val radius = GlassGeometry.scaledBlurRadius(blur, scale)
                s.glass(40, 60, 240, 300, look = GlassLook(blurRadius = radius, backdropScale = scale, refraction = 0f, specular = 0f))
                return s.shot()
            }
            val auto = GlassGeometry.recordScale(GlassGeometry.effectSigma(blur))
            for (shift in 1..3) {
                val now = at(auto, shift)
                val full = at(1f, shift)
                assertTrue("blur $blur at $auto: ${now.difference(full, 90, 110, 140, 200)}", now.difference(full, 90, 110, 140, 200) <= 24)
            }
        }
    }

    private fun rim(lightX: Float, lightY: Float, specular: Float = 1f): Picture {
        val s = Stage()
        s.backdrop.visibility = View.INVISIBLE
        s.root.setBackgroundColor(0xFF707070.toInt())
        s.glass(60, 80, 160, 160, look = GlassLook(blurRadius = 0f, dispersion = 0f, tint = 0, dim = 0f, lightX = lightX, lightY = lightY, specular = specular))
        s.root.getChildAt(1).drawable.cornerRadius = 80f
        return s.shot()
    }

    /** 3de3a8b (issue 13): a constant term drew an even outline all around. Across the light there is none. */
    @Test
    fun theRimIsLitOnlyWhereItFacesTheLight() {
        for (angle in 0 until 360 step 45) {
            val lx = Math.cos(Math.toRadians(angle.toDouble())).toFloat()
            val ly = Math.sin(Math.toRadians(angle.toDouble())).toFloat()
            val p = rim(lx, ly)
            val dark = rim(lx, ly, specular = 0f)
            fun lit(dx: Float, dy: Float): Int {
                var most = 0
                for (r in 60..81) {
                    val x = (140 + dx * r).toInt()
                    val y = (160 + dy * r).toInt()
                    most = maxOf(most, (p[x, y] and 255) - (dark[x, y] and 255))
                }
                return most
            }
            assertTrue("towards the light: ${lit(lx, ly)}", lit(lx, ly) >= 40 || lit(-lx, -ly) >= 40)
            assertTrue("across, at $angle: ${lit(-ly, lx)}, ${lit(ly, -lx)}", lit(-ly, lx) <= 3 && lit(ly, -lx) <= 3)
        }
    }

    /** 0e6a327: turning the light by half a turn turns the picture of a round glass with it. */
    @Test
    fun theHighlightTurnsWithTheLight() {
        for ((lx, ly) in listOf(0.866f to 0.5f, 0f to 1f, -0.6f to 0.8f)) {
            val a = rim(lx, ly)
            val b = rim(-lx, -ly)
            for (y in 80 until 240 step 3) for (x in 60 until 220 step 3) {
                assertTrue(Picture.distance(a[x, y], b[279 - x, 319 - y]) <= 6)
            }
        }
    }

    /** e228efe: glass moved into another parent fell back to the CPU, or lost its aberration. */
    @Test
    fun movingToAnotherParentChangesNothing() {
        val random = Random(6)
        for (cap in listOf(30, 33, 35)) {
            val s = Stage()
            val g = LiquidGlassView(s.activity).apply { debugApiLevelCap = cap; useShaderPipeline = cap == 35; backdropSource = s.root }
            s.add(g, 60, 80, 160, 100)
            val picture = s.shot()
            val name = g.lastFrameStats!!.effectName
            repeat(4) {
                (g.parent as ViewGroup).removeView(g)
                if (random.nextBoolean()) s.shot()
                val to = if (random.nextBoolean()) s.root else s.add(FrameLayout(s.activity), 0, 0, 320, 420)
                s.add(g, 60, 80, 160, 100, to)
                val now = s.shot()
                assertEquals("cap $cap, step $it, in ${to === s.root}", 0, now.difference(picture))
                assertEquals(name, g.lastFrameStats!!.effectName)
            }
        }
    }

    /** a380d7a: effectName is API, not something to translate. */
    @Test
    @Config(qualifiers = "zh-rCN-w400dp-h600dp-hdpi")
    fun effectNamesAreTheSameInEveryLanguage() {
        val s = Stage()
        val names = HashSet<String>()
        for (cap in listOf(30, 31, 33, 35)) for (mode in 0..2) {
            val g = LiquidGlassView(s.activity).apply {
                debugApiLevelCap = cap
                useShaderPipeline = cap == 35
                enableChromaticAberration = mode == 1
                enableChromaticDispersion = mode == 2
            }
            s.add(g, 60, 80, 160, 100)
            s.shot()
            names += g.lastFrameStats!!.effectName
            s.root.removeView(g)
        }
        assertEquals(setOf("None", "Aberration", "Dispersion", "GPU Blur", "GPU Blur+CA", "GPU Lens"), names)
    }

    /** The GPU's aberration and the CPU's are one effect (137a813 had three versions, all along the diagonal). */
    @Test
    fun theFallbacksAgree() {
        fun shot(cap: Int, mode: DisplacementMode): Picture {
            val s = Stage()
            s.add(LiquidGlassView(s.activity).apply {
                debugApiLevelCap = cap; useShaderPipeline = false; enableEdgeHighlight = false; saturation = 100f
                enableAdaptiveTint = false; material = GlassMaterial.CLEAR; enableBackdropBlur = false; displacementMode = mode; aberrationDownsample = 1f
                cornerRadius = 30f; aberrationRedOffset = 4f; aberrationBlueOffset = -4f; aberrationIntensity = 1f; blurAmount = 0f
            }, 60, 80, 160, 160)
            return s.shot()
        }
        for (mode in DisplacementMode.entries) {
            val gpu = shot(33, mode)
            val cpu = shot(30, mode)
            val far = gpu.meanDifference(cpu, 64, 84, 152, 152)
            assertTrue("$mode: $far", far <= 1.5)
        }
    }

    // ---- the classic pipeline ----------------------------------------------------------------------

    /** 3476336: caches keyed by identity never hit, then by samples of the pixels missed changes. */
    @Test
    fun theClassicPipelineNeverShowsAnOldResultAndNeverRepeatsWork() {
        val random = Random(7)
        val kept = CpuGlass()
        var size = 90 to 70
        var color = Color.RED
        var dot = 0
        var look = CpuGlass.Look(4f, false, null, 0.5f, 0.5f)
        var last: Bitmap? = null
        repeat(400) { step ->
            val before = listOf(size, color, dot, look)
            when (random.nextInt(8)) {
                0 -> size = 40 + random.nextInt(60) to 40 + random.nextInt(60)
                1 -> color = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
                2 -> dot = random.nextInt(40)  // a single pixel
                3 -> look = look.copy(sigma = random.nextFloat() * 20f, linear = random.nextBoolean())
                4 -> look = look.copy(effect = listOf(null, CpuGlass.Aberration(DisplacementMode.entries[random.nextInt(3)], 30f, 1f, 0f, -1f),
                    CpuGlass.Dispersion(100f, 1.5f, 7f))[random.nextInt(3)])
                5 -> { val c = listOf(1f, 0.5f, 0.25f)[random.nextInt(3)]; look = look.copy(captureScale = c, scale = c * GlassGeometry.blurScale(look.sigma * c)) }
                else -> {}
            }
            look = look.copy(scale = look.captureScale * GlassGeometry.blurScale(look.sigma * look.captureScale))
            val same = before == listOf(size, color, dot, look)
            val capture = { c: Canvas ->
                c.drawColor(color)
                c.scale(1f / look.captureScale, 1f / look.captureScale)
                c.drawPoint(dot + 0.5f, 5.5f, android.graphics.Paint().apply { this.color = Color.WHITE })
            }
            val changed = kept.render(size.first, size.second, look, fresh = same && random.nextBoolean(), capture)
            assertFalse("step $step: worked again for nothing", same && step > 0 && changed)
            if (same && last != null) assertSame(last, kept.result)
            last = kept.result
            val fresh = CpuGlass()
            fresh.render(size.first, size.second, look, false, capture)
            assertTrue("step $step: an old result for $look", kept.result!!.sameAs(fresh.result!!))
        }
    }

    /** Was: white came out as 183, 163 or 154 depending on the blur, and see-through. */
    @Test
    fun anEvenBackdropStaysAsItIs() {
        for (cap in listOf(30, 31, 33)) for (blur in listOf(0f, 0.1f, 0.5f, 1f)) for (color in listOf(-1, 0xFF808080.toInt(), Color.BLACK)) {
            val s = Stage()
            s.backdrop.visibility = View.INVISIBLE
            s.root.setBackgroundColor(color)
            s.add(LiquidGlassView(s.activity).apply {
                debugApiLevelCap = cap; enableEdgeHighlight = false; saturation = 100f; enableAdaptiveTint = false
                material = GlassMaterial.CLEAR; glassTint = 0; blurAmount = blur; enableShadow = false
            }, 60, 80, 160, 100)
            val p = s.shot()
            // GlassMaterial.CLEAR: a little white over it, then dimmed, on every pipeline
            val white = (GlassMaterial.CLEAR.baseTint ushr 24) / 255f
            val want = ((color and 255) * (1f - white) + 255f * white) * (1f - GlassMaterial.CLEAR.dimAmount)
            for (y in 100 until 160 step 5) for (x in 100 until 180 step 5) for (c in 0..16 step 8) {
                assertEquals("cap $cap blur $blur over ${Integer.toHexString(color)}", want, (p[x, y] shr c and 255).toFloat(), 1.5f)
            }
        }
    }
}
