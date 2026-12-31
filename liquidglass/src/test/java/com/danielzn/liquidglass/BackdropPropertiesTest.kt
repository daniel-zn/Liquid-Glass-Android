package com.danielzn.liquidglass

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Surface
import android.view.View
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSensor
import org.robolectric.util.ReflectionHelpers
import java.nio.Buffer
import java.util.concurrent.LinkedBlockingQueue
import kotlin.random.Random

/** What lies outside the view tree: copies of surfaces and windows, and the layers drawn for it. "was:" and commit ids name fixed bugs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h600dp-hdpi")
class BackdropPropertiesTest {

    @After fun close() = Stage.closeLast()

    // ---- copies ----------------------------------------------------------------------------------------

    /** A picture that changes ([value]); the test decides when and how each copy of it ends. */
    private class Source : PixelCopyBackdrop(4, 4) {
        class Request(val dest: Bitmap, val listener: PixelCopy.OnPixelCopyFinishedListener, val value: Int, val at: Long)

        var value = 1
        var there = true
        val requests = LinkedBlockingQueue<Request>()

        override fun canCopy() = there
        override fun sourceRect(out: Rect) = out.set(0, 0, 4, 4)
        override fun request(dest: Bitmap, listener: PixelCopy.OnPixelCopyFinishedListener, handler: Handler) {
            requests += Request(dest, listener, value, SystemClock.uptimeMillis())
        }

        /** Lets [ms] pass, on the copy thread too. */
        fun pass(s: Stage, ms: Int) {
            repeat((ms + 15) / 16) {
                s.frame()
                val worker: Any = ReflectionHelpers.getField<Any?>(this, "worker") ?: return@repeat
                shadowOf(ReflectionHelpers.getField<Handler>(worker, "handler").looper).idle()
            }
        }

        fun end(r: Request, ok: Boolean) {
            r.dest.eraseColor(if (ok) 0xFF000000.toInt() or r.value else Color.RED)
            r.listener.onPixelCopyFinished(if (ok) PixelCopy.SUCCESS else PixelCopy.ERROR_TIMEOUT)
        }

        fun shownValue(): Int = frame?.getPixel(0, 0)?.and(0xFFFFFF) ?: 0
    }

    /**
     * Was: a refresh during a copy was lost (at 0 frames a second for good), a failing source was asked again
     * at once and for ever, and a copy that ended after release brought its picture back.
     */
    @Test
    fun aCopierUnderAnyUseShowsTheLatestPictureAndNeverDisturbsTheShownOne() {
        for (seed in 0 until 60) {
            val random = Random(seed)
            val s = Stage()
            val c = Source()
            c.framesPerSecond = listOf(0f, 0f, 5f, 30f)[random.nextInt(4)]
            val glass = List(3) { s.add(View(s.activity), 10 * it, 0, 10, 10) }
            val attached = HashSet<View>()
            var flying: Source.Request? = null
            var wanted = 0   // the value that a refresh asked for
            val log = ArrayList<String>()
            fun why() = "seed $seed fps ${c.framesPerSecond} $log"

            fun look() {
                c.pass(s, 16)
                val new = c.requests.poll() ?: return
                assertNull("two copies at once: ${why()}", flying)
                assertTrue("copied for nobody: ${why()}", c.running && attached.any { it.isShown })
                assertTrue("written while it is shown: ${why()}", new.dest !== c.frame)
                flying = new
            }
            repeat(60) {
                val shown = c.frame
                val picture = c.shownValue()
                val version = c.underlayVersion
                when (random.nextInt(10)) {
                    0 -> { val g = glass[random.nextInt(3)]; if (attached.add(g)) c.attach(g) else { attached.remove(g); c.detach(g) }; log += "attach" }
                    1 -> { val g = glass[random.nextInt(3)]; g.visibility = if (g.visibility == View.VISIBLE) View.GONE else View.VISIBLE; if (g.isShown && g in attached) c.onGlassDrawn(); log += "show" }
                    2 -> { c.running = !c.running; log += "run ${c.running}"; if (c.running) wanted = c.value }
                    3 -> { c.value++; c.refresh(); wanted = c.value; log += "refresh" }
                    4 -> c.value++
                    5 -> { c.there = !c.there; log += "there ${c.there}" }
                    6, 7 -> flying?.let { f -> val ok = random.nextInt(3) > 0; c.end(f, ok); flying = null; log += "end $ok" }
                    else -> { val ms = random.nextInt(400); c.pass(s, ms); log += "wait $ms" }
                }
                look()
                if (c.underlayVersion == version) {
                    assertTrue("another picture, same version: ${why()}", shown === c.frame && picture == c.shownValue())
                }
            }
            // From any state: once it is there, shown and running, the picture asked for arrives, however it was asked
            c.there = true
            glass.forEach { it.visibility = View.VISIBLE; if (attached.add(it)) c.attach(it) }
            c.running = true
            glass.forEach { _ -> c.onGlassDrawn() }
            repeat(500) { flying?.let { f -> c.end(f, true); flying = null }; look() }
            assertTrue("shows ${c.shownValue()}, wanted $wanted: ${why()}", c.shownValue() >= wanted && c.frame != null)
            if (c.framesPerSecond == 0f) {
                flying = null
                val copies = c.copies
                repeat(60) { look() }
                assertEquals("a still is copied once: ${why()}", copies, c.copies)
                assertNull(flying)
            }
            // A copy that ends after the release changes nothing
            c.refresh()
            while (flying == null) look()
            val late = flying!!
            c.release()
            c.end(late, true)
            c.pass(s, 500)
            assertNull(c.frame)
            assertTrue(c.requests.isEmpty())
        }
    }

    /** Was: a source that isn't there was asked again in every turn of the main thread. */
    @Test
    fun aSourceThatNeverWorksIsAskedLessAndLess() {
        for (fps in listOf(0f, 10f, 60f)) for (there in listOf(true, false)) {
            val s = Stage()
            val c = Source()
            c.framesPerSecond = fps
            c.there = there
            c.attach(s.root)
            c.running = true
            var asked = 0
            repeat(60 * 60) {
                c.pass(s, 16)
                c.requests.poll()?.let { asked++; c.end(it, false) }
            }
            assertTrue("$fps/s, there $there: asked $asked times in a minute", asked <= 60)
            if (there) assertTrue("still tries: $asked", asked >= 5)
            c.release()
        }
    }

    // ---- another window ----------------------------------------------------------------------------------

    /** 00e59ea: a window that didn't draw isn't copied. */
    @Test
    fun aWindowIsCopiedOnlyAfterItDrew() {
        val s = Stage()
        val menu = Dialog(s.activity).apply { setContentView(View(context)); show() }
        s.frame(3)
        val glass = menu.window!!.decorView
        val w = WindowBackdrop(s.activity.window)
        w.attach(glass)
        w.running = true
        val random = Random(3)
        fun wait(ms: Int) = repeat(ms / 16) {
            s.frame()
            val worker: Any = ReflectionHelpers.getField<Any?>(w, "worker") ?: return@repeat
            shadowOf(ReflectionHelpers.getField<Handler>(worker, "handler").looper).idle()
        }
        wait(1000)
        assertTrue("the first picture", w.copies >= 1)
        repeat(20) {
            val before = w.copies
            val draws = random.nextInt(4)
            repeat(draws) { s.activity.window.decorView.viewTreeObserver.dispatchOnDraw(); wait(random.nextInt(50)) }
            wait(1000)
            val copied = w.copies - before
            assertTrue("$copied copies for $draws draws", copied <= draws && (draws == 0 || copied >= 1))
        }
        w.release()
        menu.dismiss()
    }

    @Test
    fun aWindowThatWasClosedAndShownAgainIsStillFollowed() {
        val s = Stage()
        val below = Dialog(s.activity).apply { setContentView(View(context)); show() }
        s.frame(3)
        val w = WindowBackdrop(below.window!!)
        w.attach(s.root)
        w.running = true
        fun wait() = repeat(60) {
            s.frame()
            val worker: Any = ReflectionHelpers.getField<Any?>(w, "worker") ?: return@repeat
            shadowOf(ReflectionHelpers.getField<Handler>(worker, "handler").looper).idle()
        }
        wait()
        repeat(3) {
            below.dismiss()
            wait()
            below.show()
            wait()
            val before = w.copies
            below.window!!.decorView.viewTreeObserver.dispatchOnDraw()
            wait()
            assertEquals("round $it", before + 1, w.copies)
        }
        w.release()
        below.dismiss()
    }

    // ---- attaching -----------------------------------------------------------------------------------------

    private class Under : BackdropUnderlay, GlassAttachable {
        val glass = ArrayList<View>()
        override fun drawUnderlay(canvas: Canvas) {}
        override val underlayVersion = 0
        override fun attach(glass: View) { this.glass += glass }
        override fun detach(glass: View) { this.glass -= glass }
        override fun onGlassDrawn() {}
    }

    /**
     * Was: LiquidGlassView never told its underlay that it is there, so a video behind it stood still; a drawable
     * removed before its first draw, or replaced on its view, stayed known (and was copied for) for ever.
     */
    @Test
    fun anUnderlayKnowsExactlyTheGlassInItsWindow() {
        val random = Random(4)
        val s = Stage()
        val under = List(2) { Under() }
        val views = List(2) { LiquidGlassView(s.activity) }
        val drawables = List(2) { LiquidGlassDrawable() }
        val hosts = drawables.map { d -> View(s.activity).apply { background = d } }
        val all: List<View> = views + hosts
        val of = HashMap<View, Under?>()
        val log = ArrayList<String>()
        repeat(200) {
            val i = random.nextInt(4)
            val v = all[i]
            if (i >= 2 && random.nextInt(3) == 0) {
                v.background = if (v.background == null) drawables[i - 2] else null
                if (v.parent == null) s.add(v, 10, 10, 50, 50)
                s.shot()
                log += "$i background ${v.background != null}"
            } else if (random.nextBoolean()) {
                if (v.parent == null) s.add(v, 10, 10, 50, 50) else s.root.removeView(v)
                log += "$i ${if (v.parent == null) "removed" else "added"}"
            } else {
                val u = listOf(null, under[0], under[1])[random.nextInt(3)]
                if (i < 2) views[i].backdropUnderlay = u else drawables[i - 2].backdropUnderlay = u
                of[v] = u
                log += "$i -> ${under.indexOf(u)}"
            }
            for (u in under) {
                val want = all.filter { it.isAttachedToWindow && of[it] === u && (it is LiquidGlassView || it.background != null) }.toSet()
                assertEquals("$it ${log.takeLast(8)}", want, u.glass.toSet())
                assertEquals("once each ${log.takeLast(8)}", want.size, u.glass.size)
            }
        }
    }

    /** The sensor costs power: it runs only for glass that is seen and uses it. */
    @Test
    fun theSensorRunsOnlyForVisibleGlassThatUsesIt() {
        val s = Stage()
        val manager = s.activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        for (type in listOf(Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR)) {
            shadowOf(manager).addSensor(ShadowSensor.newInstance(type))
        }
        val random = Random(5)
        val group = s.add(FrameLayout(s.activity), 0, 0, 320, 420)
        val g = LiquidGlassView(s.activity)
        fun on(): Boolean = (ReflectionHelpers.callInstanceMethod<Any>(ReflectionHelpers.getField<Any>(shadowOf(manager), "listeners"), "keySet") as Set<*>).isNotEmpty()
        repeat(150) {
            when (random.nextInt(4)) {
                0 -> if (g.parent == null) s.add(g, 10, 10, 100, 60, group) else group.removeView(g)
                1 -> g.visibility = if (g.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
                2 -> group.visibility = if (group.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                else -> g.enableSensorHighlight = !g.enableSensorHighlight
            }
            s.frame()
            assertEquals("attached ${g.isAttachedToWindow} shown ${g.isShown} uses ${g.enableSensorHighlight}",
                g.isAttachedToWindow && g.isShown && g.enableSensorHighlight, on())
        }
    }

    // ---- the rim layer -------------------------------------------------------------------------------------

    /** c88c4f8: the layer's glass is where the views are, as opaque as they are, and gone when they are. */
    @Test
    fun theLayersPanesAreTheGlassOnTheScreen() {
        val s = Stage()
        val overlay = GlassRimOverlay("test")
        overlay.attachToSurface(Surface(android.graphics.SurfaceTexture(0)), s.root.width, s.root.height)
        val random = Random(6)
        val groups = List(2) { s.add(FrameLayout(s.activity), 0, 0, 320, 420) }
        val drawables = List(4) { LiquidGlassDrawable().apply { backdropUnderlay = overlay } }
        val glass = List(4) { i -> s.add(View(s.activity).apply { background = drawables[i] }, 10 + 70 * i, 10, 60, 40, groups[i % 2]) }
        s.shot()
        assertEquals(4, overlay.panes.size)
        val at = IntArray(2)
        repeat(80) { step ->
            val g = glass[random.nextInt(4)]
            val p = groups[random.nextInt(2)]
            when (random.nextInt(7)) {
                0 -> g.translationX = random.nextInt(100).toFloat()
                1 -> p.translationY = random.nextInt(100).toFloat()
                2 -> g.alpha = random.nextFloat()
                3 -> p.alpha = random.nextFloat()
                4 -> g.visibility = if (g.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
                5 -> p.visibility = if (p.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                else -> g.background = if (g.background == null) drawables[glass.indexOf(g)] else null
            }
            val before = overlay.panes
            val version = overlay.version
            s.shot()
            val want = glass.filter { it.isShown && it.background != null }.map {
                it.getLocationInWindow(at)
                listOf(at[0].toFloat(), at[1].toFloat(), 60f, 40f, it.alpha * (it.parent as View).alpha)
            }.sortedBy { it.joinToString() }
            val have = overlay.panes.map { listOf(it.x, it.y, it.w, it.h, it.alpha) }.sortedBy { it.joinToString() }
            assertEquals("step $step: number", want.size, have.size)
            for ((a, b) in want.zip(have)) for (k in a.indices) assertEquals("step $step", a[k], b[k], 0.01f)
            assertEquals("a new version exactly for new panes", overlay.panes !== before, overlay.version != version)
        }
    }

    /** GL calls that matter: the framebuffer that is drawn into, textures made and freed, and the uniforms asked for. */
    @Implements(GLES20::class)
    class RecordingGl {
        companion object {
            var framebuffer = 0
            var drawnElsewhere = 0
            var draws = 0
            val textures = HashSet<Int>()
            private var next = 1

            private fun drawn() { draws++; if (framebuffer != 0) drawnElsewhere++ }
            @JvmStatic @Implementation fun glBindFramebuffer(target: Int, id: Int) { framebuffer = id }
            @JvmStatic @Implementation fun glClear(mask: Int) = drawn()
            @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) = drawn()
            @JvmStatic @Implementation fun glGenTextures(n: Int, out: IntArray, at: Int) { repeat(n) { out[at + it] = next++; textures += out[at + it] } }
            @JvmStatic @Implementation fun glDeleteTextures(n: Int, ids: IntArray, at: Int) { repeat(n) { check(textures.remove(ids[at + it])) { "freed twice" } } }
            @JvmStatic @Implementation fun glCreateProgram() = next++
            @JvmStatic @Implementation fun glCreateShader(type: Int) = next++
            @JvmStatic @Implementation fun glGetShaderiv(shader: Int, name: Int, out: IntArray, at: Int) { out[at] = 1 }
            val uniforms = HashSet<String>()
            @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int { uniforms += name; return 1 }
            @JvmStatic @Implementation fun glGetAttribLocation(program: Int, name: String) = 0
            @JvmStatic @Implementation fun glVertexAttribPointer(i: Int, size: Int, type: Int, normalized: Boolean, stride: Int, p: Buffer) {}
        }
    }

    @Implements(EGL14::class)
    class QuietEgl {
        companion object {
            var surfaces = 0
            @JvmStatic @Implementation fun eglCreateWindowSurface(d: EGLDisplay?, c: EGLConfig?, w: Any?, a: IntArray?, at: Int): EGLSurface {
                surfaces++
                return ReflectionHelpers.callConstructor(EGLSurface::class.java, ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, surfaces.toLong()))
            }
            @JvmStatic @Implementation fun eglDestroySurface(d: EGLDisplay?, s: EGLSurface?): Boolean { surfaces--; return true }
            @JvmStatic @Implementation fun eglMakeCurrent(d: EGLDisplay?, a: EGLSurface?, b: EGLSurface?, c: EGLContext?) = true
            @JvmStatic @Implementation fun eglSwapBuffers(d: EGLDisplay?, s: EGLSurface?) = true
        }
    }

    private fun <T> handle(c: Class<T>): T = ReflectionHelpers.callConstructor(c, ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 1L))

    /** A uniform that is forgotten is 0, without a word (LiveRim's AGSL throws). */
    @Test
    @Config(shadows = [RecordingGl::class, QuietEgl::class])
    fun theLayerSetsEveryUniformOfItsShader() {
        val s = Stage()
        val overlay = GlassRimOverlay("uniforms")
        s.add(View(s.activity).apply { background = LiquidGlassDrawable().also { it.backdropUnderlay = overlay } }, 0, 0, 60, 40)
        s.shot()
        val reader = android.media.ImageReader.newInstance(100, 100, android.graphics.PixelFormat.RGBA_8888, 2)
        overlay.attachToSurface(reader.surface, 100, 100)
        val renderer = GlassRimRenderer(handle(EGLDisplay::class.java), handle(EGLConfig::class.java), handle(EGLContext::class.java))
        renderer.render(overlay, 1, FloatArray(16), true)
        renderer.forget(overlay)
        renderer.release()
        reader.close()
        val declared = Regex("uniform \\w+ (\\w+);").findAll(RimShader.CORE).map { it.groupValues[1] }.toSet()
        assertTrue("$declared", "frost" in declared && "size" in declared)
        assertEquals("never set", emptySet<String>(), declared - RecordingGl.uniforms)
    }

    /**
     * 4d62cb1, 33a051b: the lip was darker than the picture, and over a night sky frosted glass was a dark well.
     * Over a plain picture live glass is one lighter surface (but the light it is lifted to is 96 % white, 244.8 of 255).
     */
    @Test
    fun liveGlassIsOnePieceAndNeverDarkerThanWhatIsBehindIt() {
        val s = Stage(300, 300)
        s.backdrop.visibility = View.INVISIBLE
        val random = Random(9)
        val v = s.add(View(s.activity), 0, 0, 100, 100)
        fun light(c: Int) = intArrayOf(Color.red(c), Color.green(c), Color.blue(c))
        repeat(80) {
            val dark = random.nextBoolean()
            val color = Color.rgb(random.nextInt(if (dark) 40 else 256), random.nextInt(if (dark) 40 else 256), random.nextInt(if (dark) 40 else 256))
            s.root.setBackgroundColor(color)
            val veil = if (random.nextBoolean()) random.nextFloat() * 0.5f else 0f
            val frost = if (veil > 0f) 0f else random.nextFloat()
            val look = GlassLook(
                bevel = 4f + random.nextFloat() * 80f, refraction = random.nextFloat() * 80f, falloff = random.nextInt(3).toFloat(),
                dispersion = random.nextFloat() * 0.5f, specular = random.nextFloat() * 1.5f, saturation = 100f,
                clearInterior = random.nextInt(4) > 0, clearVeil = veil, convex = random.nextInt(4) > 0, frost = frost
            )
            val w = random.nextInt(30, 280)
            val h = random.nextInt(30, 280)
            v.layoutParams = FrameLayout.LayoutParams(w, h).apply { leftMargin = 10; topMargin = 10 }
            v.background = LiquidGlassDrawable(random.nextFloat() * 150f, look).apply {
                backdropUnderlay = LiveRim("live").apply {
                    videoW = 300f
                    videoH = 300f
                    setFrame(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(color) })
                }
            }
            val shot = s.shot()
            val what = "case $it: $w x $h over ${light(color).toList()}, bevel ${look.bevel} refraction ${look.refraction} veil $veil frost $frost convex ${look.convex} clear ${look.clearInterior}"
            val behind = light(color)
            for (y in 10 until 10 + h) for (x in 10 until 10 + w) {
                val c = light(shot[x, y])
                for (k in 0..2) assertTrue("$what: ${c.toList()} at $x, $y", c[k] >= minOf(behind[k], 244) - 1)
            }
            // Inwards from the middle of the upper and the left edge, past the rim light (6 + 3 px)
            val centre = light(shot[10 + w / 2, 10 + h / 2])
            if (frost > 0.1f) assertTrue("$what: no frost, ${centre.toList()}", (0..2).sumOf { k -> centre[k] - behind[k] } > 0 || behind.min() > 240)
            for (line in listOf((10..h / 2).map { shot[10 + w / 2, 10 + it] }, (10..w / 2).map { shot[10 + it, 10 + h / 2] })) {
                line.map(::light).zipWithNext { a, b ->
                    for (k in 0..2) assertTrue("$what: a step from ${a.toList()} to ${b.toList()}", Math.abs(a[k] - b[k]) <= 4)
                    // the lip may be up to 6 % lighter
                    for (k in 0..2) assertTrue("$what: ${a.toList()} but ${centre.toList()} inside", Math.abs(a[k] - centre[k]) <= 17)
                }
            }
        }
    }

    /** 768160b: a ring showed where the lip and its bent picture ended. Over a smooth picture nothing jumps. */
    @Test
    fun theLipOfLiveGlassEndsWithoutARing() {
        val s = Stage(300, 300)
        s.backdrop.visibility = View.INVISIBLE
        val slope = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        for (y in 0 until 300) for (x in 0 until 300) slope.setPixel(x, y, Color.rgb(x * 255 / 300, y * 255 / 300, 128))
        s.root.background = android.graphics.drawable.BitmapDrawable(s.activity.resources, slope)
        val random = Random(10)
        val v = s.add(View(s.activity), 0, 0, 100, 100)
        repeat(60) {
            val look = GlassLook(
                bevel = 20f + random.nextFloat() * 80f, refraction = 20f + random.nextFloat() * 60f, dispersion = 0f, specular = 0f,
                saturation = 100f, clearInterior = true, convex = true, frost = random.nextInt(2).toFloat()
            )
            val w = random.nextInt(100, 280)
            val h = random.nextInt(100, 280)
            v.layoutParams = FrameLayout.LayoutParams(w, h).apply { leftMargin = 10; topMargin = 10 }
            v.background = LiquidGlassDrawable(0f, look).apply {
                backdropUnderlay = LiveRim("live").apply { videoW = 300f; videoH = 300f; setFrame(slope) }
            }
            val shot = s.shot()
            // Inwards across the upper and the left edge; there the picture itself rises by 0.85 a pixel
            val across = listOf((6..h / 2).map { Color.green(shot[10 + w / 2, 10 + it]) }, (6..w / 2).map { Color.red(shot[10 + it, 10 + h / 2]) })
            val worst = across.maxOf { line -> line.zipWithNext { a, b -> Math.abs(a - b) }.max() }
            assertTrue("case $it: a step of $worst, bevel ${look.bevel} refraction ${look.refraction} $w x $h frost ${look.frost}", worst <= 4)
        }
    }

    /** 86bc998: after the decoder's readback left its framebuffer bound, the glass was drawn into that. */
    @Test
    @Config(shadows = [RecordingGl::class, QuietEgl::class])
    fun aLayerIsDrawnIntoItsOwnSurfaceAndLeavesNothingBehind() {
        val s = Stage()
        val random = Random(7)
        val renderer = GlassRimRenderer(handle(EGLDisplay::class.java), handle(EGLConfig::class.java), handle(EGLContext::class.java))
        val overlays = List(3) { GlassRimOverlay("o$it") }
        val readers = List(2) { android.media.ImageReader.newInstance(100, 100, android.graphics.PixelFormat.RGBA_8888, 2) }
        val surfaces = readers.map { it.surface }
        assertTrue("valid", surfaces.all { it.isValid })
        val scrims = List(3) { View(s.activity).apply { background = android.graphics.drawable.GradientDrawable() } }
        scrims.forEach { s.add(it, 0, 0, 100, 100) }
        val matrix = FloatArray(16)
        repeat(200) {
            val o = overlays[random.nextInt(3)]
            when (random.nextInt(6)) {
                0 -> o.attachToSurface(surfaces[random.nextInt(2)], 100, 100)
                1 -> { o.detachSurface(); renderer.forget(o) }
                2 -> o.move(random.nextInt(3), scrims[overlays.indexOf(o)])
                3 -> o.restoreMoved()
                4 -> GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 1 + random.nextInt(3))
                else -> renderer.render(o, 1, matrix, random.nextBoolean())
            }
        }
        assertTrue("${RecordingGl.draws} draws", RecordingGl.draws > 10)
        assertEquals("draws into another framebuffer", 0, RecordingGl.drawnElsewhere)
        overlays.forEach { it.detachSurface(); renderer.forget(it) }
        renderer.release()
        assertEquals("textures left", emptySet<Int>(), RecordingGl.textures)
        assertEquals("surfaces left", 0, QuietEgl.surfaces)
        readers.forEach { it.close() }
    }

    /** 9ff38ea: only the panes' rectangles are drawn, and every pixel of them once. */
    @Test
    fun thePictureViewDrawsEachPixelOfItsPanesOnce() {
        val s = Stage()
        val random = Random(8)
        val seen = GlassRimOverlay("a glass's lens")
        s.add(View(s.activity).apply { background = LiquidGlassDrawable().also { it.backdropUnderlay = seen } }, 0, 0, 60, 40)
        s.shot()
        val lens = seen.panes[0].p
        repeat(40) {
            val o = GlassRimOverlay("crop")
            val panes = Array(random.nextInt(1, 5)) {
                GlassRimOverlay.Pane(random.nextInt(-10, 90).toFloat(), random.nextInt(-10, 90).toFloat(), random.nextInt(1, 40).toFloat(),
                    random.nextInt(1, 40).toFloat(), lens, if (random.nextInt(5) == 0) 0f else 1f)
            }
            ReflectionHelpers.setField(o, "panes", panes)
            val v = RimPictureView(s.activity)
            v.crop = true
            v.originX = random.nextInt(10).toFloat()
            v.originY = random.nextInt(10).toFloat()
            ReflectionHelpers.setField(v, "overlay", o)
            ReflectionHelpers.setField(v, "bitmap", Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(0x80FFFFFF.toInt()) })
            v.layout(0, 0, 120, 120)
            val out = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(out))
            val m = v.cropMargin
            for (y in 0 until 120) for (x in 0 until 120) {
                val px = x + 0.5f - v.originX
                val py = y + 0.5f - v.originY
                val on = panes.any { it.alpha > 0f && RectF(it.x - m, it.y - m, it.x + it.w + m, it.y + it.h + m).contains(px, py) } && px in 0f..100f && py in 0f..100f
                assertEquals("$x, $y", if (on) 0x80 else 0, out.getPixel(x, y) ushr 24)
            }
        }
    }
}
