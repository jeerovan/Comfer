package com.jeerovan.comfer

import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.activity.compose.LocalActivity
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class UShapeCenterSelectionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun fractionalMotionMovesTheCenterWithoutReadingTheVisibleAppsAgain() {
        val icons = countingApps(IntArray(80))
        var reads = 0
        val apps = object : AbstractList<AppInfo>() {
            override val size get() = icons.size
            override fun get(index: Int): AppInfo {
                reads++
                return icons[index]
            }
        }
        var position by mutableFloatStateOf(0f)
        var selected = -1
        var centerX = Float.NaN
        compose.setContent {
            Box(Modifier.size(360.dp, 640.dp)) {
                UshapedAppList(apps, emptyList(), { selected = it }, { position },
                    32.dp, CircleShape, { x, _, _ -> centerX = x })
            }
        }
        val initial = compose.runOnIdle {
            assertTrue(reads > 0 && selected >= 0 && centerX.isFinite())
            reads = 0
            selected
        }
        for (offset in listOf(1f, 5f, 9f, 10f, 15f, 19f, 4f)) {
            val previous = compose.runOnIdle { centerX.also { position = offset } }
            compose.runOnIdle {
                assertTrue("Center must move at $offset", centerX != previous)
                assertEquals(if (offset >= 10f) (initial + 1) % apps.size else initial, selected)
                assertEquals("No new app entered at $offset", 0, reads)
            }
        }
        compose.runOnIdle { position = 21f }
        compose.runOnIdle { assertTrue("A new app must enter at the slot boundary", reads > 0) }
    }

    @Test fun settlingAcrossListStartKeepsVisibleIconSnapshots() {
        val draws = IntArray(80)
        val apps = countingApps(draws)
        compose.setContent {
            val activity = LocalActivity.current as ComponentActivity
            val settings = remember(activity) { ViewModelProvider(activity)[SettingsViewModel::class.java] }
            Box(Modifier.size(360.dp, 640.dp).testTag("drawer")) {
                AppListOverlay(apps, emptyMap(), emptyList(), settings) {}
            }
        }
        val before = compose.runOnIdle { draws.copyOf() }
        assertTrue(before.count { it > 0 } in 2 until apps.size)
        compose.onNodeWithTag("drawer").performTouchInput { swipeLeft() }
        compose.mainClock.advanceTimeBy(8_000)
        compose.runOnIdle {
            assertTrue("Swipe must bring new icons into view", draws.indices.any { before[it] == 0 && draws[it] > 0 })
            val redrawn = draws.indices.filter { draws[it] > maxOf(before[it], 1) }
            assertTrue("Settling redrew previously visible layers: $redrawn", redrawn.isEmpty())
        }
    }

    @Test fun shortListKeepsEachVisibleCopyWhenSettlingInEitherDirection() {
        val draws = IntArray(3)
        val apps = countingApps(draws)
        lateinit var scroll: UShapeScrollState
        compose.setContent {
            scroll = rememberUShapeScrollState()
            Box(Modifier.size(360.dp, 640.dp)) {
                UshapedAppList(apps, emptyList(), {}, { -scroll.offset }, 32.dp, CircleShape,
                    { _, _, _ -> }, occurrenceOffset = -scroll.wrappedIconSteps)
            }
        }
        compose.runOnIdle { assertTrue("Each app repeats in this viewport", draws.all { it > 1 }) }
        for (velocity in listOf(-.05f, .05f)) {
            val before = compose.runOnIdle { draws.sum() }
            compose.runOnIdle { scroll.settle(apps.size, velocity, .1f) }
            compose.mainClock.advanceTimeBy(8_000)
            compose.runOnIdle { assertEquals("Only the entering occurrence needs a snapshot", before + 1, draws.sum()) }
        }
    }

    private fun countingApps(draws: IntArray) = draws.indices.map { index ->
        val layer = object : ColorDrawable(android.graphics.Color.BLUE) {
            override fun getConstantState() = null
            override fun draw(canvas: android.graphics.Canvas) {
                draws[index]++
                super.draw(canvas)
            }
        }
        AppInfo(null, layer, "App $index", 1f, "fixture.$index", null, null, null)
    }

    @Test fun tinyScrollStepsPreserveRenderedPositionAndSizeInBothDirections() {
        var position by mutableFloatStateOf(0f)
        var selected = -1
        var expected = Rect.Zero
        var tapped: String? = null
        val apps = List(30) { index ->
            AppInfo(null, ColorDrawable(android.graphics.Color.GRAY), "App $index",
                1f, "folder_$index", null, null, null)
        }
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    UshapedAppList(apps, emptyList(), { selected = it }, { position },
                        32.dp, CircleShape, { x, y, size ->
                            expected = Rect(x - size / 2, y - size / 2, x + size / 2, y + size / 2)
                        }, onTappingFolder = { tapped = it })
                }
            }
        }
        // Compare deltas so the host's window insets do not affect the assertion.
        val initial = compose.onNodeWithContentDescription("App $selected").fetchSemanticsNode().boundsInRoot
        val initialExpected = expected
        for (offset in listOf(.01f, .02f, .03f, -.01f, -.02f, -.03f, 0f, 8f, 12f, 20f, -8f, -12f)) {
            compose.runOnIdle { position = offset }
            compose.waitForIdle()
            val actual = compose.onNodeWithContentDescription("App $selected").fetchSemanticsNode().boundsInRoot
            assertEquals("Horizontal subpixel motion at $offset", expected.left - initialExpected.left,
                actual.left - initial.left, .002f)
            assertEquals("Vertical subpixel motion at $offset", expected.top - initialExpected.top,
                actual.top - initial.top, .002f)
            assertEquals("Subpixel scaling at $offset", expected.width, actual.width, .002f)
        }
        compose.onNodeWithContentDescription("App $selected").performTouchInput { click() }
        compose.runOnIdle { assertEquals("folder_$selected", tapped) }
    }

    @Test fun nearestCenterIconUpdatesThroughoutTheTransitionInBothDirections() {
        var position by mutableFloatStateOf(0f)
        var selected = -1
        val apps = List(30) { index ->
            AppInfo(null, null, "App $index", 1f, "fixture.$index", ColorDrawable(android.graphics.Color.GRAY), null, null)
        }
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    UshapedAppList(apps, emptyList(), { selected = it }, { position }, 32.dp, CircleShape, { _, _, _ -> })
                }
            }
        }
        var initial = -1
        compose.runOnIdle { initial = selected }
        fun check(offset: Float, expected: Int) {
            compose.runOnIdle { position = offset }
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(wrapAppIndex(expected.toLong(), apps.size), selected) }
        }
        check(8f, initial)
        check(12f, initial + 1)
        check(20f, initial + 1)
        check(-8f, initial)
        check(-12f, initial - 1)
    }
}
