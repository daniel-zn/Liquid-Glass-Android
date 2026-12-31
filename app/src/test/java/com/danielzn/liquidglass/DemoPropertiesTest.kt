package com.danielzn.liquidglass

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.WindowInsets
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers.callInstanceMethod
import org.robolectric.util.ReflectionHelpers.getField
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import java.time.Duration

/** The demo itself: every scene opens and draws, on every pipeline, in any order. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-hdpi")
class DemoPropertiesTest {

    @Before fun nativeCode() = assumeTrue("run verify/host/build.sh and pass -PhostNative=verify/build", runCatching { System.loadLibrary("nativegauss") }.isSuccess)

    private fun frames(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun open(): ProfessionalDemoActivity {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val a = Robolectric.buildActivity(ProfessionalDemoActivity::class.java, Intent()).setup().get()
        frames(100)
        return a
    }

    private fun draw(a: ProfessionalDemoActivity): Bitmap {
        frames(32)
        val b = Bitmap.createBitmap(a.window.decorView.width, a.window.decorView.height, Bitmap.Config.ARGB_8888)
        var code = -1
        PixelCopy.request(a.window, b, { code = it }, Handler(Looper.getMainLooper()))
        frames(16)
        assertEquals("PixelCopy", PixelCopy.SUCCESS, code)
        return b
    }

    private val sceneType = ProfessionalDemoActivity::class.java.declaredClasses.first { it.simpleName == "Scene" }
    private val scenes = sceneType.enumConstants!!.toList()

    @Suppress("UNCHECKED_CAST")
    private fun show(a: ProfessionalDemoActivity, scene: Any) = callInstanceMethod<Unit>(a, "showScene", from(sceneType as Class<Any>, scene))

    /** A status bar and navigation buttons or the gesture line, which Robolectric keeps to itself. */
    private fun systemBars(navigation: String) {
        val type = Class.forName("org.robolectric.shadows.SystemUi")
        val ui = type.getMethod("systemUiForDefaultDisplay").apply { isAccessible = true }.invoke(null)
        fun set(what: String, to: String) = type.methods.first { it.name == what }.apply { isAccessible = true }
            .invoke(ui, type.getField(to).apply { isAccessible = true }.get(null))
        set("setStatusBarBehavior", "STANDARD_STATUS_BAR")
        set("setNavigationBarBehavior", navigation)
    }

    /** Was: the performance overlay lay under the status bar (a8ff465). */
    @Test
    fun controlsStayClearOfTheSystemBarsInEveryScene() {
        for (navigation in listOf("THREE_BUTTON_NAVIGATION", "GESTURAL_NAVIGATION")) {
            systemBars(navigation)
            val a = open()
            val overlay = getField<TextView>(a, "tvPerformanceOverlay")
            for (scene in scenes + scenes.reversed()) {
                show(a, scene)
                overlay.visibility = View.VISIBLE
                frames(200)
                val top = a.window.decorView.rootWindowInsets.getInsets(WindowInsets.Type.statusBars()).top
                if ("$scene" != "CONTROL_CENTER") assertTrue("$scene: a status bar", top > 0)
                val r = Rect()
                assertTrue("$scene: overlay shown", overlay.getGlobalVisibleRect(r))
                assertTrue("$scene: overlay from ${r.top}, status bar to $top", r.top >= top)
                assertEquals("$scene: all of the overlay", overlay.height, r.height())
            }
        }
    }

    /** Was: glass moved to another scene lost its displacement map, and with it the GPU path and the aberration (e228efe). */
    @Test
    fun glassKeepsItsPipelineThroughEveryScene() {
        for (cap in listOf(Int.MAX_VALUE, 31, 24)) {
            val a = open()
            val glass = getField<LiquidGlassView>(a, "glassView")
            glass.debugApiLevelCap = cap
            glass.enableChromaticAberration = true
            show(a, scenes[0])
            draw(a)
            val first = glass.lastFrameStats!!.effectName
            for (scene in scenes.drop(1).shuffled(java.util.Random(cap.toLong()))) {
                show(a, scene)
                draw(a)
                show(a, scenes[0])
                draw(a)
                assertEquals("capped at $cap, after $scene", first, glass.lastFrameStats!!.effectName)
            }
        }
    }
}
