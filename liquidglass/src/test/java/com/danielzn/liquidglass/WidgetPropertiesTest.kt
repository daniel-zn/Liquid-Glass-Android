package com.danielzn.liquidglass

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.random.Random

/** Tab bars, chips, buttons, the dialog and the toast under random use. "was:" and commit ids name fixed bugs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h600dp-hdpi")
class WidgetPropertiesTest {

    @Before fun nativeCode() = HostNative.require()
    @After fun close() = Stage.closeLast()

    private fun <T : View> T.field(name: String): Any? {
        var c: Class<*>? = javaClass
        while (c != null) {
            val f = c.declaredFields.firstOrNull { it.name == name }
            if (f != null) return f.apply { isAccessible = true }.get(this)
            c = c.superclass
        }
        throw NoSuchFieldException(name)
    }

    private fun View.touch(action: Int, x: Float, y: Float = height / 2f) {
        val now = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(now, now, action, x, y, 0)
        dispatchTouchEvent(e)
        e.recycle()
    }

    /** Horizontal range of [v] on the screen as drawn, scale included. */
    private fun drawn(v: View): ClosedFloatingPointRange<Float> {
        val at = IntArray(2)
        v.getLocationInWindow(at)
        return at[0].toFloat()..at[0] + v.width * v.scaleX
    }

    // ---- tab bar -----------------------------------------------------------------------------------

    /** Was: in right-to-left layouts the droplet was off by the row's width and every tap chose the first tab. */
    @Test
    fun aTapSelectsTheTabUnderItAndTheDropletGoesThere() {
        val random = Random(1)
        for (rtl in listOf(false, true)) for (count in 1..6) {
            val s = Stage()
            val bar = LiquidGlassTabBar(s.activity)
            bar.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            s.add(bar, 10, 40, 300, 80)
            bar.setTabs(List(count) { "T$it" })
            s.frame(2)
            val row = bar.field("tabsRow") as ViewGroup
            val droplet = bar.field("droplet") as View
            repeat(6) {
                val i = random.nextInt(count)
                val tab = row.getChildAt(i)
                val x = row.left + tab.left + tab.width * (0.1f + 0.8f * random.nextFloat())
                bar.touch(MotionEvent.ACTION_DOWN, x)
                bar.touch(MotionEvent.ACTION_UP, x)
                assertEquals("rtl $rtl, $count tabs", i, bar.selectedIndex)
                s.frame(random.nextInt(0, 90))
                if (it == 5) s.frame(120)
            }
            val tab = row.getChildAt(bar.selectedIndex)
            assertEquals(drawn(tab).start, drawn(droplet).start, 1f)
            assertEquals(1f, droplet.scaleX, 0f)
        }
    }

    /** The droplet samples the row: outside of it, it would be black. */
    @Test
    fun theDropletStaysInTheRowHoweverItIsDragged() {
        val random = Random(2)
        val s = Stage()
        val bar = LiquidGlassTabBar(s.activity)
        s.add(bar, 10, 40, 300, 80)
        bar.setTabs(listOf("One", "Two", "Three", "Four"))
        s.frame(2)
        val row = drawn(bar.field("tabsRow") as View)
        val droplet = bar.field("droplet") as View
        repeat(20) {
            var x = random.nextFloat() * 300
            bar.touch(MotionEvent.ACTION_DOWN, x)
            repeat(random.nextInt(8)) {
                x += random.nextInt(-120, 121)
                bar.touch(MotionEvent.ACTION_MOVE, x)
                s.frame(random.nextInt(3))
                val d = drawn(droplet)
                assertTrue("$d outside $row", d.start >= row.start - 1.5f && d.endInclusive <= row.endInclusive + 1.5f)
            }
            bar.touch(if (random.nextInt(4) == 0) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, x)
            repeat(random.nextInt(60)) {
                s.frame()
                val d = drawn(droplet)
                assertTrue("$d outside $row", d.start >= row.start - 1.5f && d.endInclusive <= row.endInclusive + 1.5f)
            }
        }
        s.frame(120)
        assertEquals(1f, droplet.scaleX, 0f)
        assertEquals(1f, droplet.scaleY, 0f)
    }

    // ---- tab layout ----------------------------------------------------------------------------------

    /**
     * Was: the droplet stayed stretched when a tab was selected without animation during a slide, and landed
     * on the wrong tab when one before it was removed.
     */
    @Test
    fun afterAnyUseTheIndicatorRestsOnTheSelectedTab() {
        val random = Random(3)
        repeat(25) { round ->
            val s = Stage()
            val layout = LiquidGlassTabLayout(s.activity)
            s.add(layout, 10, 40, 300, 80)
            repeat(3) { layout.addTab("T$it") }
            s.frame(2)
            val droplet = layout.field("droplet") as View
            val log = ArrayList<String>()
            repeat(15) {
                val n = (layout.field("tabs") as List<*>).size
                when (random.nextInt(6)) {
                    0 -> { layout.addTab("N$it"); log += "add" }
                    1 -> if (n > 1) { val i = random.nextInt(n); layout.removeTabAt(i); log += "remove $i" }
                    2 -> { val i = random.nextInt(n); layout.selectTab(i, animate = false); log += "jump $i" }
                    3, 4 -> { val i = random.nextInt(n); layout.selectTab(i); log += "slide $i" }
                    else -> { val k = random.nextInt(1, 20); s.frame(k); log += "wait $k" }
                }
            }
            s.frame(150)
            val tab = layout.getTabAt(layout.selectedTabPosition)!!
            val at = drawn(tab.view)
            val d = drawn(droplet)
            assertEquals("round $round $log", (at.start + at.endInclusive) / 2, (d.start + d.endInclusive) / 2, 3f)
            assertEquals("round $round $log", 1f, droplet.scaleX, 0f)
            assertEquals("round $round $log", 1f, droplet.scaleY, 0f)
        }
    }

    // ---- chips ---------------------------------------------------------------------------------------

    @Test
    fun aSingleSelectionGroupNeverHasTwoAndARequiredOneNeverNone() {
        val random = Random(4)
        for (required in listOf(false, true)) {
            val s = Stage()
            val group = LiquidGlassChipGroup(s.activity)
            s.add(group, 10, 40, 300, 200)
            group.isSingleSelection = true
            group.isSelectionRequired = required
            val chips = List(5) { i -> LiquidGlassChip(s.activity).apply { id = 100 + i; text = "Chip $i"; isCheckable = true } }
            chips.forEach { group.addView(it) }
            s.frame(2)
            chips[0].performClick()
            repeat(100) {
                chips[random.nextInt(5)].performClick()
                val on = chips.count { it.isChecked }
                assertTrue("$on checked", on <= 1 && (!required || on == 1))
                assertEquals(chips.filter { it.isChecked }.map { it.id }, group.checkedChipIds)
            }
        }
    }

    /** The group is measured and laid out by one flow: every chip fits, none overlap, for any width. */
    @Test
    fun chipsNeverOverlapOrLeaveTheirGroup() {
        val random = Random(5)
        val s = Stage()
        repeat(40) {
            val group = LiquidGlassChipGroup(s.activity)
            group.layoutDirection = random.nextInt(2)
            group.setChipSpacing(random.nextInt(20))
            repeat(random.nextInt(1, 9)) { i ->
                val c = LiquidGlassChip(s.activity).apply { text = "x".repeat(random.nextInt(1, 12)); visibility = if (random.nextInt(5) == 0) View.GONE else View.VISIBLE }
                group.addView(c, ViewGroup.MarginLayoutParams(-2, -2).apply { leftMargin = random.nextInt(8); topMargin = random.nextInt(8) })
            }
            group.measure(View.MeasureSpec.makeMeasureSpec(random.nextInt(150, 320), View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
            group.layout(0, 0, group.measuredWidth, group.measuredHeight)
            val shown = (0 until group.childCount).map { group.getChildAt(it) }.filter { it.visibility != View.GONE }
            for (c in shown) {
                assertTrue(c.left >= 0 && c.top >= 0 && c.right <= group.width && c.bottom <= group.height)
                for (o in shown) if (o !== c) {
                    assertTrue(c.right <= o.left || o.right <= c.left || c.bottom <= o.top || o.bottom <= c.top)
                }
            }
        }
    }

    // ---- press ---------------------------------------------------------------------------------------

    /** f15903b (scaling the canvas cut the edges off), f859ee4 (the range): the view itself is scaled. */
    @Test
    fun aPressScalesTheViewAndLetsGo() {
        for (wanted in listOf(-1f, 0.2f, 0.5f, 0.8f, 0.95f, 1.2f, 1.5f, 9f, Float.NaN)) {
            val s = Stage()
            val g = LiquidGlassView(s.activity).apply { isClickable = true; pressScale = wanted }
            s.add(g, 60, 80, 160, 100)
            val limit = if (wanted.isNaN()) g.pressScale else wanted.coerceIn(0.5f, 1.5f)
            assertTrue(limit in 0.5f..1.5f)
            g.touch(MotionEvent.ACTION_DOWN, 80f)
            s.frame(120)
            assertEquals(limit, g.scaleX, 0.01f)
            assertEquals(limit, g.scaleY, 0.01f)
            g.touch(MotionEvent.ACTION_UP, 80f)
            s.frame(200)
            assertEquals(1f, g.scaleX, 0.001f)
            assertEquals(1f, g.scaleY, 0.001f)
        }
    }

    /** Was: pressScale = NaN made the view vanish; coerceIn lets NaN through. */
    @Test
    fun noFloatPropertyKeepsAValueThatIsNotANumber() {
        val s = Stage()
        val bad = ArrayList<String>()
        for (o in listOf(LiquidGlassView(s.activity), LiquidGlassButton(s.activity), LiquidGlassChip(s.activity),
            LiquidGlassTabBar(s.activity), LiquidGlassTabLayout(s.activity), ScrollEdgeBlurView(s.activity), LiquidGlassDrawable())) {
            val own = generateSequence<Class<*>>(o.javaClass) { it.superclass }.takeWhile { it.name.startsWith("com.danielzn") }
            for (c in own) for (set in c.declaredMethods) {
                if (!set.name.startsWith("set") || !java.lang.reflect.Modifier.isPublic(set.modifiers) || set.name.contains('$')) continue
                if (set.parameterTypes.toList() != listOf(Float::class.javaPrimitiveType)) continue
                val get = runCatching { c.getMethod("get" + set.name.drop(3)) }.getOrNull() ?: continue
                for (x in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
                    set.invoke(o, x)
                    val now = get.invoke(o) as Float
                    if (now.isNaN() || now.isInfinite()) bad += "${c.simpleName}.${set.name.drop(3)} = $x"
                }
            }
        }
        assertEquals(emptyList<String>(), bad.distinct())
    }

    // ---- scroll edge -----------------------------------------------------------------------------------

    @Test
    fun theScrollEdgeFadesFromBlurredToSharp() {
        val s = Stage()
        val plain = s.shot()
        s.add(ScrollEdgeBlurView(s.activity), 0, 0, 320, 160)
        val p = s.shot()
        fun changed(y: Int) = p.meanDifference(plain, 0, y, 320, 20)
        assertTrue("blurred at the edge: ${changed(0)}", changed(0) > 10)
        assertTrue("sharp at the end: ${changed(140)}", changed(140) < changed(0) / 4)
        assertEquals("nothing below", 0, p.difference(plain, 0, 160, 320, 200))
    }

    // ---- dialog and toast --------------------------------------------------------------------------------

    private fun themed(s: Stage, widthDp: Int): Context {
        val c = Configuration(s.activity.resources.configuration).apply { screenWidthDp = widthDp }
        return ContextThemeWrapper(s.activity, com.google.android.material.R.style.Theme_Material3_DayNight).apply { applyOverrideConfiguration(c) }
    }

    private fun glassIn(root: View): LiquidGlassView? {
        if (root is LiquidGlassView) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) glassIn(root.getChildAt(i))?.let { return it }
        return null
    }

    /** 3024a97: on a tablet the dialog was as wide as the screen. 5c8fb69: it kept its views after closing. */
    @Test
    @Config(qualifiers = "w1200dp-h800dp-mdpi")
    fun theDialogIsNarrowOnWideScreensAndLetsGoOfItsViews() {
        for (message in listOf("Short", "Long ".repeat(200))) {
            val s = Stage(1200, 800)
            val builder = LiquidGlassDialogBuilder(themed(s, 1200))
            builder.setTitle("Title").setMessage(message).setPositiveButton("OK", null)
            val dialog: Dialog = builder.show()
            s.frame(40)
            val glass = glassIn(dialog.window!!.decorView)
            assertNotNull("the dialog has glass", glass)
            assertTrue("${glass!!.width} px", glass.width in 1..(380 * s.activity.resources.displayMetrics.density).toInt() + 1)
            dialog.dismiss()
            s.frame(60)
            for (f in listOf("glass", "alertDialog")) {
                val field = LiquidGlassDialogBuilder::class.java.getDeclaredField(f).apply { isAccessible = true }
                assertNull(f, field.get(builder))
            }
        }
    }

    /** 11a385e (issue 9): Kotlin's default arguments don't exist for Java callers without @JvmOverloads. */
    @Test
    fun everyPublicWidgetHasTheConstructorsJavaAndXmlNeed() {
        val views = listOf(
            LiquidGlassView::class, LiquidGlassButton::class, LiquidGlassChip::class, LiquidGlassChipGroup::class,
            LiquidGlassTabBar::class, LiquidGlassTabLayout::class
        )
        val attributes = android.util.AttributeSet::class.java
        for (v in views) {
            v.java.getConstructor(Context::class.java)
            v.java.getConstructor(Context::class.java, attributes)
            v.java.getConstructor(Context::class.java, attributes, Int::class.javaPrimitiveType)
        }
        ScrollEdgeBlurView::class.java.getConstructor(Context::class.java)
        ScrollEdgeBlurView::class.java.getConstructor(Context::class.java, attributes)
        LiquidGlassDialogBuilder::class.java.getConstructor(Context::class.java)
        LiquidGlassDrawable::class.java.getConstructor()
        GlassLook::class.java.getConstructor()
    }

    @Suppress("UNCHECKED_CAST")
    private fun windows(): List<View> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        return ArrayList(global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as List<View>)
    }

    /** 3e9b38b (issue 17): dialogs covered the toast; it has to go with its activity. */
    @Test
    fun theToastIsOnTopOfWhateverOpensLaterAndGoesWithItsActivity() {
        val s = Stage()
        val toast = LiquidGlassToast.makeText(s.activity, "Hello", LiquidGlassToast.LENGTH_LONG).show()
        val before = windows()
        val frame = before.last()
        val dialog = Dialog(s.activity).apply { setContentView(View(context)); show() }
        s.frame(10)
        assertTrue("the toast's window is the last one", windows().last() === frame && windows().size == before.size + 1)
        dialog.dismiss()
        s.frame(5)
        assertTrue(frame.isAttachedToWindow)
        LiquidGlassToast.makeText(s.activity, "Again", LiquidGlassToast.LENGTH_LONG).show()
        s.frame(40)
        assertEquals("one toast at a time", before.size, windows().size)
        Stage.closeLast()
        assertTrue("gone with its activity", windows().none { it is FrameLayout && it.width == frame.width && it.javaClass == frame.javaClass && it.isAttachedToWindow })
        toast.cancel()
    }
}
