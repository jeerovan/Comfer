package com.jeerovan.comfer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class Release51DrawerTest {
    @get:Rule val compose = createComposeRule()

    @Test fun editDragAndBrowseTapsSurviveModeChangesInBothDirections() {
        val icons = List(3) { i -> AppInfo(null, android.graphics.drawable.ColorDrawable(-1),
            "Grid $i", 1f, "folder_$i", null, null, null) }
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var editing by mutableStateOf(false)
        var alphabetical by mutableStateOf(false)
        val moves = mutableListOf<Pair<Int, Int>>()
        var taps = 0
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                MaterialTheme {
                    key(direction) {
                        AppDrawer(
                            isEditMode = editing, apps = icons, canReOrder = !alphabetical,
                            notificationPackages = emptyList(), onAppsReordered = { a, b -> moves += a to b },
                            initialHeight = 100.dp, initialOffsetY = 60.dp,
                            horizontalSpacing = 8.dp, verticalSpacing = 8.dp,
                            enterEditMode = {}, exitEditMode = {}, iconSize = 32.dp,
                            iconShape = CircleShape, showAppTitles = false, onTappingFolder = { taps++ },
                        )
                    }
                }
            }
        }
        fun icon(i: Int) = compose.onNodeWithContentDescription("Grid $i").assertIsDisplayed()
        fun center(i: Int) = icon(i).fetchSemanticsNode().boundsInRoot.center
        fun drag() {
            val delta = center(1) - center(0)
            icon(0).performTouchInput {
                down(center)
                advanceEventTime(600)
                repeat(20) { moveTo(center + delta * ((it + 1) / 20f), delayMillis = 20) }
                up()
            }
            compose.waitForIdle()
        }
        for (layout in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle {
                direction = layout
                moves.clear()
                taps = 0
                alphabetical = false
            }
            val start = center(0)
            assertEquals(layout == LayoutDirection.Ltr, start.x < center(1).x)
            icon(0).performTouchInput { click() }
            compose.runOnIdle {
                assertEquals(1, taps)
                editing = true
            }
            assertEquals(start, center(0))
            drag()
            compose.runOnIdle {
                assertTrue(0 to 1 in moves)
                assertEquals(1, taps)
                editing = false
            }
            icon(0).performTouchInput { click() }
            compose.runOnIdle {
                assertEquals(2, taps)
                alphabetical = true
                editing = true
                moves.clear()
            }
            drag()
            compose.runOnIdle {
                assertTrue(moves.isEmpty())
                assertEquals(2, taps)
                editing = false
            }
        }
    }

    @Test fun gridKeepsStableKeysAcrossScrollReorderAndInventoryReplacement() {
        val original = List(80) { i -> AppInfo(
            null, android.graphics.drawable.ColorDrawable(android.graphics.Color.GRAY),
            "App $i", 1f, "folder_$i", null, null, null,
        ) }
        var apps by mutableStateOf(original)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    AppDrawer(
                        isEditMode = false, apps = apps, canReOrder = true,
                        notificationPackages = emptyList(), onAppsReordered = { _, _ -> },
                        initialHeight = 180.dp, initialOffsetY = 60.dp,
                        horizontalSpacing = 8.dp, verticalSpacing = 8.dp,
                        enterEditMode = {}, exitEditMode = {}, iconSize = 32.dp,
                        iconShape = CircleShape, showAppTitles = false,
                    )
                }
            }
        }
        repeat(8) { iteration ->
            compose.onNode(hasScrollAction()).performScrollToIndex(30)
            compose.runOnIdle {
                apps = if (iteration % 2 == 0) original.reversed() else original.drop(10)
            }
            compose.waitForIdle()
            compose.onNode(hasScrollAction()).performScrollToIndex(0)
            compose.waitForIdle()
            compose.onNodeWithContentDescription(apps.first().label).assertIsDisplayed()
        }
    }
}
