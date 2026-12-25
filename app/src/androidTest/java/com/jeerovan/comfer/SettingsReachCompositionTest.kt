package com.jeerovan.comfer

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class SettingsReachCompositionTest(private val direction: LayoutDirection) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun directions() = listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)
    }

    @get:Rule val compose = createComposeRule()

    @Test fun movingReachPaddingKeepsTheSameComposition() {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                SettingsNavigation(onLanguage = {}) {
                    // One tall row keeps the visible items constant while the padding moves.
                    item(key = "probe", contentType = "probe") {
                        Box(Modifier.fillMaxWidth().height(1200.dp).testTag("reach-row"))
                    }
                }
            }
        }
        val list = compose.onNodeWithTag("settings-list")
        list.performScrollToNode(hasTestTag("settings-category-HOME"))
        compose.onNodeWithTag("settings-category-HOME").performClick()
        compose.mainClock.advanceTimeBy(500)
        val navigation = compose.onNodeWithTag("settings-navigation")
        val originalBar = navigation.getUnclippedBoundsInRoot()
        val row = compose.onNodeWithTag("reach-row")
        val viewport = list.getUnclippedBoundsInRoot()
        fun top() = row.getUnclippedBoundsInRoot().top.value
        val config = InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration
        val initial = viewport.top.value + 8f
        val maxTop = if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) initial
            else maxOf(initial, viewport.bottom.value - 360f + 8f)
        assertEquals(initial, top(), 1f)
        val step = with(compose.density) { 8.dp.toPx() }
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, step * 4), 80)
        }
        try {
            // Exclude touch slop and the start of scrolling. Observe only ongoing movement.
            compose.waitForIdle()
            val start = top()
            val recomposer = Recomposer.runningRecomposers.value.single()
            val before = recomposer.changeCount
            repeat(6) {
                list.performTouchInput { moveBy(Offset(0f, step), 48) }
                compose.waitForIdle()
            }
            assertEquals("Pull moves the row up to the reach limit", minOf(start + 48f, maxTop), top(), 1f)
            assertEquals(originalBar, navigation.getUnclippedBoundsInRoot())
            assertEquals("Reach motion recomposed the list", 0L, recomposer.changeCount - before)
        } finally {
            list.performTouchInput { up() }
        }
        compose.onNodeWithTag("settings-back").performClick()
        compose.onNodeWithTag("settings-category-HOME").assertIsDisplayed()
    }
}
