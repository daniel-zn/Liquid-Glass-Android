package com.danielzn.liquidglass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** Properties of the logic without Android types, over random and exhaustive cases. "was:" names a fixed bug. */
class LogicPropertiesTest {

    private fun forAll(cases: Int = 5000, body: Random.() -> Unit) {
        for (seed in 0 until cases) {
            try {
                Random(seed).body()
            } catch (e: AssertionError) {
                throw AssertionError("case $seed: ${e.message}", e)
            }
        }
    }

    private fun Random.float(lo: Float, hi: Float) = lo + nextFloat() * (hi - lo)

    // ---- lens geometry -------------------------------------------------------------------------

    /** Depth in the bevel where the lens samples from depth [t], in px. */
    private fun sampledDepth(t: Float, bevel: Float, refract: Float, falloff: Float, press: Float) =
        t * bevel + refract * (1f + 0.6f * press) * GlassGeometry.bend(t, falloff)

    /** 50b683d, fa20d3c: the edge showed the picture mirrored. */
    @Test
    fun withinTheCapTheBevelNeverMirrorsThePicture() = forAll {
        val bevel = float(2f, 100f)
        val falloff = if (nextInt(4) == 0) 0f else float(0f, 6f)
        val press = float(0f, 1f)
        val cap = GlassGeometry.noFoldCap(bevel, falloff, press)
        var last = sampledDepth(0f, bevel, cap, falloff, press)
        for (i in 1..200) {
            val now = sampledDepth(i / 200f, bevel, cap, falloff, press)
            assertTrue("folds at ${i / 200f}: $last > $now", now >= last - 1e-3f * bevel)
            last = now
        }
        // and the cap isn't smaller than it has to be: a fifth more does fold, right at the edge
        val more = cap * 1.2f
        assertTrue(sampledDepth(0f, bevel, more, falloff, press) > sampledDepth(0.002f, bevel, more, falloff, press))
    }

    /** cae5180: the lens of a big panel on a small control bent all of it. 4ed1b11: a convex lip reaches further in on long shapes. */
    @Test
    fun theLensFitsTheControl() = forAll {
        val density = float(1f, 4f)
        val w = float(1f, 1500f)
        val h = float(1f, 1500f)
        val look = GlassLook(bevel = float(0f, 200f), refraction = float(0f, 400f), convex = nextBoolean())
        val p = GlassGeometry.lensParams(look, w, h, float(0f, 200f), density)
        val short = max(min(w, h), 1f)
        val cap = if (!look.convex) 0.3f else if (max(w, h) > 2f * min(w, h)) 0.46f else 0.34f
        assertEquals(max(min(look.bevel, cap * short), 2f), p.bevel, 1e-3f)
        assertTrue(p.refract <= 0.7f * short + 1e-3f)
        assertTrue(p.radius1TL <= max(short / 2f, 1f))
        // growing the control never shrinks the lens
        val bigger = GlassGeometry.lensParams(look, w * 1.5f, h * 1.5f, 0f, density)
        assertTrue(bigger.bevel >= p.bevel && bigger.refract >= p.refract)
    }

    /** c4fdc94, c73715b: the lip was a hairline, or stopped short of the clear inside with a visible step. */
    @Test
    fun theConvexLipFadesInwardAndEndsWithoutAStep() = forAll {
        val thick = float(0.5f, 120f)
        val bevel = float(2f, 200f)
        var last = GlassGeometry.snellShift(0f, thick, bevel)
        assertTrue(last > 0f && last < 0.35f * thick)
        for (i in 1..100) {
            val now = GlassGeometry.snellShift(i / 100f, thick, bevel)
            assertTrue(now <= last + 1e-4f)
            last = now
        }
        val lip = GlassGeometry.convexLip(thick, bevel)
        assertTrue(lip in 0f..bevel)
        val step = GlassGeometry.snellShift(lip / bevel, thick, bevel)
        assertTrue("a step of $step px at the lip's end", step <= 0.105f)
    }

    /**
     * The margin holds all that the blur or the lip can see, and no more than that: was at least 32 px and up to twice
     * as much, which is most of the pixels of a small control.
     */
    @Test
    fun theRecordingReachesAsFarAsTheLensSamples() = forAll {
        val look = GlassLook(
            blurRadius = float(0f, 120f), bevel = float(0f, 100f), refraction = float(0f, 300f),
            dispersion = float(0f, 1f), convex = nextBoolean(), backdropScale = 1f / (1 shl nextInt(5))
        )
        val p = GlassGeometry.lensParams(look, float(1f, 1500f), float(1f, 1500f), 20f, 3f)
        val reach = GlassGeometry.reach(p)
        val margin = GlassGeometry.lensMargin(p)
        val scale = GlassGeometry.scaleOf(p)
        val seen = maxOf(if (p.blurRadius > 0.01f) 3f * GlassGeometry.effectSigma(p.blurRadius * scale) / scale else 0f, if (p.outward) reach + 8f else 1f)
        assertTrue("$margin for $seen", margin >= seen && margin < seen + 9f && margin % 8 == 0)
        if (!p.outward) assertEquals(0f, reach, 0f)
        // the lens (RimShader samples the whole window's picture, inward): the outermost channel goes offset * (1 + dispersion * offset / refract)
        else if (p.convex) assertTrue(reach >= GlassGeometry.snellShift(0f, p.refract, p.bevel))
    }

    /** Blur at a reduced scale: no wider or narrower, and under enough blur that edges don't flicker. */
    @Test
    fun aBlurAtAReducedScaleIsTheSameBlur() = forAll {
        val radius = float(0f, 300f)
        val sigma = GlassGeometry.effectSigma(radius)
        val scale = GlassGeometry.recordScale(sigma)
        assertTrue(scale == 1f || sigma * scale >= 6f)
        assertTrue(GlassGeometry.blurScale(sigma).let { it == 1f || sigma * it >= 1.5f })
        assertTrue(GlassGeometry.blurScale(sigma) <= scale)
        if (scale < 1f) {
            val there = GlassGeometry.effectSigma(GlassGeometry.scaledBlurRadius(radius, scale) * scale)
            assertEquals(sigma * scale, there, 0.01f)
        } else {
            assertEquals(radius, GlassGeometry.scaledBlurRadius(radius, scale), 0f)
        }
    }

    /** Was: low > high for content of a few pixels, or partly outside, which makes clamp() undefined. */
    @Test
    fun samplesStayInsideTheContentAndTheRecording() = forAll(20000) {
        val out = FloatArray(2)
        val rec = nextInt(1, 400)
        val start = nextInt(-300, 400) + if (nextBoolean()) 0f else nextFloat()
        val size = nextInt(0, 500).toFloat()
        val quantum = if (nextBoolean()) 4 else 1
        GlassGeometry.sampleRange(start, size, rec, out, quantum)
        assertTrue("${out[0]}..${out[1]}", out[0] <= out[1])
        assertTrue(out[0] >= 0f && out[1] <= rec)
        if (out[0] < out[1]) assertTrue(out[0] >= start + 1f - 1e-3f && out[1] <= start + size - 1f + 1e-3f)
    }

    /** 9ff38ea, c73715b: the layer was cropped into its panes. */
    @Test
    fun theCropHoldsEveryPane() = forAll {
        val w = nextInt(1, 2000)
        val h = nextInt(1, 2000)
        val panes = List(nextInt(0, 5)) { floatArrayOf(float(-200f, 2000f), float(-200f, 2000f), float(0f, 900f), float(0f, 900f)) }
        val crop = GlassGeometry.layerCrop(w, h, panes)
        for (p in panes) {
            val l = p[0].coerceIn(0f, w.toFloat())
            val t = p[1].coerceIn(0f, h.toFloat())
            val r = (p[0] + p[2]).coerceIn(0f, w.toFloat())
            val b = (p[1] + p[3]).coerceIn(0f, h.toFloat())
            if (r <= l || b <= t) continue
            assertTrue("a pane is shown, but the layer isn't", crop != null)
            assertTrue(crop!![0] <= l && crop[1] <= t && crop[2] >= r && crop[3] >= b)
        }
        if (crop != null) assertTrue(crop[0] >= 0 && crop[1] >= 0 && crop[2] <= w && crop[3] <= h)
    }

    /** A pressed control (scaled about its pivot) is still where it was. */
    @Test
    fun aViewsOwnScaleDoesNotMoveItsOrigin() = forAll {
        val at = nextInt(-3000, 3000)
        val pivot = float(-100f, 1000f)
        val scale = float(0.3f, 2f)
        val reported = (at + (1f - scale) * pivot).toInt()  // as View.getLocationOnScreen truncates
        assertTrue(abs(GlassGeometry.unscaledOrigin(reported, scale, pivot) - at) <= 1)
        assertEquals(at, GlassGeometry.unscaledOrigin(at, 1f, pivot))
    }

    // ---- luminance -----------------------------------------------------------------------------

    /** Was: the average approached its target for ever, and every step redrew the glass. */
    @Test
    fun aSteadyBackdropSettles() = forAll {
        val level = LuminanceLevel()
        repeat(nextInt(0, 5)) { level.submit(nextFloat()) }
        val target = nextFloat()
        var steps = 0
        while (!level.isSettled(target) || level.smoothed != target) {
            level.submit(target)
            assertTrue("still ${level.smoothed} for $target", ++steps <= 17)
        }
        val tint = LuminanceLevel.tint(level.smoothed)
        level.submit(target)
        assertEquals(tint, LuminanceLevel.tint(level.smoothed))
    }

    @Test
    fun lightAndDarkDoNotFlickerBetweenTheThresholds() = forAll {
        val level = LuminanceLevel()
        repeat(20) { level.submit(nextFloat()) }
        while (level.smoothed !in LuminanceLevel.DARK..LuminanceLevel.LIGHT) level.submit(0.52f)
        val state = level.isOverLight
        repeat(50) {
            level.submit(float(LuminanceLevel.DARK, LuminanceLevel.LIGHT))
            assertEquals(state, level.isOverLight)
        }
    }

    // ---- live video ----------------------------------------------------------------------------

    /**
     * Was: a picture written while it was shown, or two on their way at once. Every order of up to 12 steps of
     * the writer and the main thread, any of which may come late.
     */
    @Test
    fun aPictureIsNeverWrittenWhileItIsShownOrWaitsToBe() {
        fun explore(steps: List<Int>, depth: Int) {
            val swap = DoubleBuffer()
            var writing = -1  // or written and waiting
            var content = intArrayOf(-1, -1)
            var stamp = 0
            for (s in steps) when (s) {
                0 -> {
                    val shown = swap.front
                    val i = swap.begin()
                    assertEquals("a second writer beside the first", writing >= 0, i < 0)
                    if (i >= 0) {
                        assertNotEquals("writes into the shown picture", shown, i)
                        writing = i
                        content[i] = ++stamp
                    }
                }
                1 -> {
                    val before = swap.front
                    swap.publish()
                    assertEquals(if (writing >= 0) writing else before, swap.front)
                    if (swap.front >= 0) assertEquals("shows an older picture", content.max(), content[swap.front])
                    writing = -1
                }
                2 -> {
                    if (writing >= 0) content[writing] = -1
                    val before = swap.front
                    swap.cancel()
                    assertEquals(before, swap.front)
                    writing = -1
                }
                else -> {
                    swap.reset()
                    assertEquals(-1, swap.front)
                    assertFalse(swap.busy)
                    writing = -1
                    content = intArrayOf(-1, -1)
                }
            }
            if (depth > 0) for (s in 0..3) explore(steps + s, depth - 1)
        }
        explore(emptyList(), 7)
        forAll(2000) { explore(List(12) { nextInt(4) }, 0) }
    }

    /** ad9bcd7 and: a position past the end of the clip was never followed. */
    @Test
    fun theLoopClockMeasuresTheShortWayRound() = forAll(20000) {
        val d = nextLong(1, 100_000)
        val a = nextLong(-300_000, 300_000)
        val b = nextLong(-300_000, 300_000)
        val offset = LoopClock.offset(a, b, d)
        assertTrue(offset > -(d + 1) / 2 && offset <= d / 2)
        assertEquals(LoopClock.wrap(a, d), LoopClock.wrap(b + offset, d))
        assertTrue(LoopClock.wrap(a, d) in 0 until d)
        // another round changes nothing, and what drifted hasn't after being set
        assertEquals(LoopClock.drifted(a, b, d), LoopClock.drifted(a + d, b - 3 * d, d))
        assertFalse(LoopClock.drifted(LoopClock.wrap(b, d), b, d))
        if (d > 1000) assertTrue(LoopClock.drifted(b + 201 + nextLong(d / 2 - 201), b, d))
        assertEquals(a - b, LoopClock.offset(a, b, 0))
    }

    /** ad9bcd7: a decoder that started late or was slow had every one of its pictures dropped. */
    @Test
    fun aSlowDecoderStillShowsPicturesAndCatchesUp() = forAll(500) {
        val duration = nextLong(2_000, 60_000)
        val frame = 33L
        val slow = nextLong(1, 200)          // decoding a picture takes this long, sometimes
        val usual = nextLong(1, 25)
        var wall = nextLong(0, 1_000_000)
        val start = wall
        val pacer = FramePacer(wall)
        var pts = LoopClock.wrap(nextLong(duration) , duration)  // anywhere: not where the clock is
        var shown = wall
        var late = 0L
        val busyUntil = wall + 4_000
        while (wall < start + 20_000) {
            wall += if (wall < busyUntil) slow else usual
            var ahead = LoopClock.offset(pts, wall - start, duration)
            if (ahead in 1..1000) { wall += ahead; ahead = 0 }
            pacer.onOutput(wall)
            late = -ahead
            val jump = pacer.jump(late, wall)
            if (pacer.show(late, wall)) shown = wall
            else if (late >= -50) assertTrue("no picture for ${wall - shown} ms, $late late", wall - shown <= 250)
            pts = if (jump) LoopClock.wrap(wall - start + 300, duration) else LoopClock.wrap(pts + frame, duration)
        }
        assertTrue("$late ms late at last", late <= 300)
    }

    /** 9ff38ea, 7d3a131: a decoder that went silent stayed silent. */
    @Test
    fun aSilentDecoderIsRestartedInTimeButNotOverAndOver() = forAll(500) {
        var now = nextLong(0, 1_000_000)
        val pacer = FramePacer(now)
        var lastSign = now
        repeat(2000) {
            now += nextLong(1, 40)
            if (now - lastSign > FramePacer.STALL_MS) {
                assertTrue(pacer.stalled(now))
                lastSign = now
            } else {
                assertFalse("restarted after ${now - lastSign} ms", pacer.stalled(now))
            }
            if (nextInt(200) == 0) { pacer.onOutput(now); lastSign = now }
        }
    }

    /** d50d556 (waiting for its first picture), f9573f1 (frozen): all states of a layer. */
    @Test
    fun aLayerIsDrawnExactlyWhenSomethingInItIsNew() {
        val flags = listOf(false, true)
        for (changed in flags) for (video in flags) for (since in listOf(0L, 99L, 100L, 1000L)) for (interval in listOf(0, 100)) {
            assertTrue("a waiting layer draws", GlassRimRenderer.due(true, changed, video, since, interval))
            assertEquals(changed || (video && since >= interval), GlassRimRenderer.due(false, changed, video, since, interval))
        }
    }

    /** Was: pictures faster than a round of redraws started it over, and the last glass views stood still. */
    @Test
    fun everyGlassGetsItsTurnHoweverFastPicturesCome() = forAll(2000) {
        val turns = LiveRim.Turns()
        val count = nextInt(1, 12)
        val perPicture = nextInt(1, 4)       // display frames between two pictures
        val waits = IntArray(count)
        repeat(200) {
            turns.start(count)
            repeat(perPicture) {
                val i = turns.next(count)
                for (k in waits.indices) waits[k]++
                if (i >= 0) waits[i] = 0
                assertTrue("glass waits ${waits.max()} frames of $count", waits.max() <= 2 * count + perPicture)
            }
        }
    }

    @Test
    fun aRoundRedrawsEveryGlassOnce() = forAll(2000) {
        val turns = LiveRim.Turns()
        repeat(5) {
            val count = nextInt(0, 12)
            turns.start(count)
            val seen = generateSequence { turns.next(count).takeIf { it >= 0 } }.toList()
            assertEquals((0 until count).toList(), seen.sorted())
        }
    }

    /** Was: a copy that failed with fps 0 was tried again at once, for ever. */
    @Test
    fun failedCopiesAreTriedLessAndLessOften() = forAll {
        val at = nextLong(0, 1_000_000)
        val now = at + nextLong(0, 10)
        var last = 0L
        for (failures in 1..40) {
            val delay = GlassGeometry.retryDelay(failures, at, now)
            assertTrue("$delay", delay in 90L..2000L && delay >= last)
            last = delay
        }
        assertEquals(0L, GlassGeometry.retryDelay(0, at, now))
        assertEquals(2000L - (now - at), last)
        val fps = float(0.5f, 60f)
        val delay = GlassGeometry.nextCopyDelay(fps, at, now)
        assertTrue(now + delay - at >= (1000f / fps).toLong())
    }
}
