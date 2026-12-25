package com.jeerovan.comfer

import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ClockTextCacheTest {
    @get:Rule val compose = createComposeRule()

    @Test fun minuteTicksReuseInkMetricsAndKeepDifferentNumeralsIndependent() {
        var bounds = 0
        var advances = 0
        val paint = object : Paint(Paint.ANTI_ALIAS_FLAG) {
            override fun getTextBounds(text: String, start: Int, end: Int, out: android.graphics.Rect) {
                bounds++
                super.getTextBounds(text, start, end, out)
            }
            override fun measureText(text: String): Float {
                advances++
                return super.measureText(text)
            }
        }.apply { textSize = 72f }
        val measurer = ClockLineMeasurer(paint)
        fun measure(text: String) = measurer.measure(text, 2f, 160f, 8f)
        for ((index, value) in listOf("11:20", "١١:٢٠").withIndex()) {
            measure(value)
            val initial = bounds to advances
            assertTrue(initial.first >= (index + 1) * 10)
            val next = if (index == 0) "11:39" else "١١:٣٩"
            val plan = measure(next)
            assertEquals(initial, bounds to advances)
            val fresh = ClockLineMeasurer(Paint(paint)).measure(next, 2f, 160f, 8f)
            assertEquals(fresh.geometry, plan.geometry)
            assertEquals(fresh.inkTop, plan.inkTop, 0f)
            assertEquals(fresh.inkBottom, plan.inkBottom, 0f)
        }
    }

    @Test fun transformedGlassReusesEachLinesLightingAndRefreshesAfterChanges() {
        val time = mutableStateOf("12:34")
        val tint = mutableStateOf(Color(0xff8b42ad))
        val wallpaper = mutableStateOf(Color.Black)
        val angle = mutableStateOf(15f)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            ClockText(time.value, 3, 48.sp, tint.value, angle = angle.value, radius = 190f,
                glass = true, glassBackground = wallpaper.value)
        }
        val image = compose.runOnIdle { Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888) }
        val shaders = mutableListOf<Shader>()
        val canvas = object : Canvas(image) {
            override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                paint.shader?.let { shaders.add(it) }
                super.drawText(text, x, y, paint)
            }
        }
        fun redraw(): List<Shader> = compose.runOnIdle {
            shaders.clear()
            view.draw(canvas)
            assertEquals("Two lines, two digits, fill and rim", 8, shaders.size)
            shaders.distinct().also { assertEquals("Each line owns its fill and rim", 4, it.size) }
        }
        try {
            var previous = redraw()
            assertEquals(previous, redraw())
            fun verifyChange(change: () -> Unit) {
                compose.runOnIdle { change() }
                val next = redraw()
                assertTrue(previous.none { it in next })
                assertEquals(next, redraw())
                previous = next
            }
            verifyChange { time.value = "12:35" }
            verifyChange { angle.value = -20f }
            verifyChange { wallpaper.value = Color.White }
            verifyChange { tint.value = Color.Cyan }
        } finally {
            image.recycle()
        }
    }

    @Test fun colonDrawingRequestsTheOutlineOnlyWhenScaleChangesDotSpacing() {
        val canvas = Canvas()
        var measurements = 0
        var draws = 0
        val outline = lazy {
            measurements++
            ColonGap(-10f, -4f)
        }
        drawWithFixedColonGap(canvas, outline, 1f, 0f, 0f) { draws++ }
        assertEquals(0, measurements)
        assertEquals(1, draws)

        for (scale in listOf(.6f, 1.7f)) {
            drawWithFixedColonGap(canvas, outline, scale, 0f, 0f) { draws++ }
        }
        assertEquals(1, measurements)
        assertEquals(5, draws)
    }

    @Test fun minuteChangesReuseBothNumeralSizesAndConfigurationChangesStayFresh() {
        lateinit var measurer: TextMeasurer
        val density = mutableStateOf(Density(2f, 1f))
        val direction = mutableStateOf(LayoutDirection.Ltr)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides density.value,
                LocalLayoutDirection provides direction.value) {
                val current = rememberClockTextMeasurer()
                SideEffect { measurer = current }
                Box(Modifier.testTag("clock-cache-host"))
            }
        }
        fun layout(text: String, size: Float, family: FontFamily = FontFamily.Default) =
            measurer.measure(text, style = TextStyle(fontSize = size.sp,
                fontFamily = family, fontWeight = FontWeight.Normal),
                softWrap = false, overflow = TextOverflow.Visible)
        for (rtl in listOf(false, true)) {
            compose.runOnIdle { direction.value = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr }
            compose.runOnIdle {
                val digits = if (rtl) "٠١٢٣٤٥٦٧٨٩" else "0123456789"
                // Across minute ticks either row can use any numeral. Revisit the earliest
                // paragraph after all glyphs: repeated shaping here is avoidable churn.
                val warmed = listOf(80f, 80f * CLOCK_MINUTE_SCALE).flatMap { size ->
                    (digits + ":").map { glyph -> Triple(glyph.toString(), size, layout(glyph.toString(), size)) }
                }
                for ((text, size, first) in warmed) {
                    val again = layout(text, size)
                    assertSame("Reuse shaped $text at $size in $direction", first.multiParagraph, again.multiParagraph)
                    assertEquals(first.size, again.size)
                }
                val original = layout("8", 80f)
                val changed = layout("8", 80f, FontFamily.Serif)
                assertNotSame("Font changes must not reuse old paragraphs", original.multiParagraph, changed.multiParagraph)
            }
        }
        lateinit var oldLayout: TextLayoutResult
        val oldMeasurer = measurer
        compose.runOnIdle { oldLayout = layout("8", 80f); density.value = Density(2f, 1.5f) }
        // Wait for the changed composition locals to be committed, not just the old
        // empty fixture's idle state, before measuring through the published helper.
        compose.waitUntil(5_000) { measurer !== oldMeasurer }
        compose.runOnIdle {
            val updated = layout("8", 80f)
            val uncached = measurer.measure("8", style = TextStyle(fontSize = 80.sp,
                fontFamily = FontFamily.Default, fontWeight = FontWeight.Normal),
                softWrap = false, overflow = TextOverflow.Visible, skipCache = true)
            assertEquals(1.5f, updated.layoutInput.density.fontScale)
            assertNotSame("Config changes must discard the old paragraph", oldLayout.multiParagraph, updated.multiParagraph)
            assertEquals("Cache must match fresh SDK layout at the new scale", uncached.size, updated.size)
            assertEquals(uncached.firstBaseline, updated.firstBaseline, .01f)
            println("Clock scale probe: old=${oldLayout.size}, updated=${updated.size}, uncached=${uncached.size}")
        }
    }
}
