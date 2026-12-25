package com.jeerovan.comfer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class GestureGuideLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun swipeHandsMoveAndFadeWithoutRecomposing() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            Column(Modifier.background(Color.White)) {
                for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        SwipeHelper(
                            start = SwipeDirection.LEFT, end = SwipeDirection.RIGHT,
                            modifier = Modifier.size(180.dp, 80.dp).testTag("track-$direction"),
                            handModifier = Modifier.testTag("hand-$direction")
                        )
                    }
                }
                SwipeHelper(
                    start = SwipeDirection.BOTTOM, end = SwipeDirection.TOP,
                    modifier = Modifier.size(180.dp, 100.dp).testTag("quick"),
                    remainVisibleInsideTarget = true,
                    handModifier = Modifier.testTag("quick-hand")
                )
            }
        }
        fun bounds(tag: String) = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        fun darkest(tag: String): Float {
            val pixels = composeRule.onNodeWithTag(tag).captureToImage().toPixelMap()
            return (0 until pixels.width).minOf { x ->
                (0 until pixels.height).minOf { y -> pixels[x, y].red }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        val left = bounds("hand-Ltr")
        val right = bounds("hand-Rtl")
        val quick = bounds("quick-hand")
        assertEquals(bounds("track-Ltr").left, left.left, BOUNDS_TOLERANCE_PX)
        assertEquals(bounds("track-Rtl").right, right.right, BOUNDS_TOLERANCE_PX)
        assertEquals(bounds("quick").bottom, quick.bottom, BOUNDS_TOLERANCE_PX)
        assertTrue(darkest("track-Ltr") < .02f)
        val recomposer = Recomposer.runningRecomposers.value.single()
        val before = recomposer.changeCount
        composeRule.mainClock.advanceTimeBy(912)
        val moved = bounds("hand-Ltr").left - left.left
        assertTrue(moved > left.width)
        assertEquals(moved, right.right - bounds("hand-Rtl").right, BOUNDS_TOLERANCE_PX)
        assertTrue(bounds("quick-hand").top in bounds("quick").top..<quick.top)
        assertTrue(darkest("track-Ltr") in 0.1f..0.4f)
        assertTrue(darkest("track-Rtl") in 0.1f..0.4f)
        assertTrue("Quick hand stays opaque", darkest("quick") < .02f)
        assertEquals("Swipe motion must not recompose the guides", 0L, recomposer.changeCount - before)
    }

    @Test
    fun swipeGuideMatchesPortraitTargetBounds() {
        verifyTargetBounds(width = 240, height = 480)
    }

    @Test
    fun swipeGuideMatchesLandscapeTargetBounds() {
        verifyTargetBounds(width = 480, height = 240)
    }

    @Test
    fun horizontalDrawerGuideIsFiftyDpAboveBottom() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            Box(
                modifier = Modifier
                    .size(width = 240.dp, height = 480.dp)
                    .testTag(TARGET_TAG),
            ) {
                SwipeHelper(
                    start = SwipeDirection.LEFT,
                    end = SwipeDirection.RIGHT,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(HORIZONTAL_GUIDE_REGION_HEIGHT)
                        .align(androidx.compose.ui.Alignment.BottomCenter)
                        .testTag(GUIDE_TAG),
                    handModifier = Modifier.testTag(HAND_TAG),
                )
            }
        }

        composeRule.onNodeWithTag(GUIDE_TAG)
            .assertHeightIsEqualTo(HORIZONTAL_GUIDE_REGION_HEIGHT)
        val targetBounds = composeRule.onNodeWithTag(TARGET_TAG)
            .fetchSemanticsNode().boundsInRoot
        val guideBounds = composeRule.onNodeWithTag(GUIDE_TAG)
            .fetchSemanticsNode().boundsInRoot
        val handBounds = composeRule.onNodeWithTag(HAND_TAG)
            .fetchSemanticsNode().boundsInRoot

        assertEquals(targetBounds.bottom, guideBounds.bottom, BOUNDS_TOLERANCE_PX)
        assertEquals(guideBounds.center.y, handBounds.center.y, BOUNDS_TOLERANCE_PX)
    }

    @Test
    fun portraitContactSwipeGuideOffsetsByHalfKeyboardWidth() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            Box(
                modifier = Modifier
                    .size(width = KEYBOARD_WIDTH, height = 240.dp)
                    .testTag(TARGET_TAG),
            ) {
                SwipeHelper(
                    start = SwipeDirection.BOTTOM,
                    end = SwipeDirection.TOP,
                    modifier = Modifier
                        .matchParentSize()
                        .offset(x = -(KEYBOARD_WIDTH / 2f))
                        .testTag(GUIDE_TAG),
                    handModifier = Modifier.testTag(HAND_TAG),
                )
            }
        }

        val targetBounds = composeRule.onNodeWithTag(TARGET_TAG)
            .fetchSemanticsNode().boundsInRoot
        val guideBounds = composeRule.onNodeWithTag(GUIDE_TAG)
            .fetchSemanticsNode().boundsInRoot
        val handBounds = composeRule.onNodeWithTag(HAND_TAG)
            .fetchSemanticsNode().boundsInRoot

        assertEquals(
            targetBounds.left - targetBounds.width / 2f,
            guideBounds.left,
            BOUNDS_TOLERANCE_PX,
        )
        assertEquals(targetBounds.top, guideBounds.top, BOUNDS_TOLERANCE_PX)
        assertEquals(targetBounds.bottom, guideBounds.bottom, BOUNDS_TOLERANCE_PX)
        assertEquals(targetBounds.left, handBounds.center.x, BOUNDS_TOLERANCE_PX)
    }

    private fun verifyTargetBounds(width: Int, height: Int) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            Box(
                modifier = Modifier
                    .size(width.dp, height.dp)
                    .testTag(TARGET_TAG),
            ) {
                SwipeHelper(
                    start = SwipeDirection.BOTTOM,
                    end = SwipeDirection.TOP,
                    modifier = Modifier
                        .matchParentSize()
                        .testTag(GUIDE_TAG),
                    remainVisibleInsideTarget = true,
                    handModifier = Modifier.testTag(HAND_TAG),
                )
            }
        }

        val targetBounds = composeRule.onNodeWithTag(TARGET_TAG)
            .fetchSemanticsNode().boundsInRoot
        val guideBounds = composeRule.onNodeWithTag(GUIDE_TAG)
            .fetchSemanticsNode().boundsInRoot
        val handBounds = composeRule.onNodeWithTag(HAND_TAG)
            .fetchSemanticsNode().boundsInRoot

        assertEquals(targetBounds.left, guideBounds.left, BOUNDS_TOLERANCE_PX)
        assertEquals(targetBounds.top, guideBounds.top, BOUNDS_TOLERANCE_PX)
        assertEquals(targetBounds.right, guideBounds.right, BOUNDS_TOLERANCE_PX)
        assertEquals(targetBounds.bottom, guideBounds.bottom, BOUNDS_TOLERANCE_PX)
        assertEquals(targetBounds.center.x, handBounds.center.x, BOUNDS_TOLERANCE_PX)
        assertEquals(targetBounds.bottom, handBounds.bottom, BOUNDS_TOLERANCE_PX)
    }

    private companion object {
        const val TARGET_TAG = "gesture-target"
        const val GUIDE_TAG = "target-bound-swipe-guide"
        const val HAND_TAG = "swipe-guide-hand"
        const val BOUNDS_TOLERANCE_PX = 1f
        val HORIZONTAL_GUIDE_REGION_HEIGHT = 100.dp
        val KEYBOARD_WIDTH = 240.dp
    }
}
