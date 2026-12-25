package com.jeerovan.comfer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TapHintTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pulsesOnlyChangeTheHandLayer() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            Row(Modifier.background(Color.Black)) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    DoubleTapHint(Modifier.testTag("double"))
                }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    SingleTapHint(Modifier.testTag("single"))
                }
            }
        }
        fun whitePixels(tag: String): Int {
            val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            return (0 until pixels.width).sumOf { x ->
                (0 until pixels.height).count { y -> pixels[x, y].red > .8f }
            }
        }
        fun bounds() = listOf("double", "single").map {
            compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot
        }
        compose.mainClock.advanceTimeByFrame()
        val original = bounds()
        val double = whitePixels("double")
        val single = whitePixels("single")
        val recomposer = Recomposer.runningRecomposers.value.single()
        val before = recomposer.changeCount
        compose.mainClock.advanceTimeBy(96)
        assertTrue("First double-tap pulse", whitePixels("double") in 1 until double)
        assertEquals(original, bounds())
        compose.mainClock.advanceTimeBy(112)
        assertTrue("Single-tap pulse", whitePixels("single") in 1 until single)
        compose.mainClock.advanceTimeBy(96)
        assertTrue("Second double-tap pulse", whitePixels("double") in 1 until double)
        compose.mainClock.advanceTimeBy(160)
        assertEquals(double, whitePixels("double"))
        assertEquals(single, whitePixels("single"))
        assertEquals(original, bounds())
        assertEquals("Pulses should draw without composition changes", 0L, recomposer.changeCount - before)
    }
}
