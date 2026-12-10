package com.jeerovan.comfer

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notifications.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NotificationInboxLayoutTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var previous: NotificationConfiguration
    @Before fun setup() = runBlocking {
        NotificationPreferences.initialize(InstrumentationRegistry.getInstrumentation().targetContext)
        previous = NotificationPreferences.state.value
        NotificationPreferences.update { NotificationConfiguration(setup = true) }
        Unit
    }
    @After fun cleanup() = runBlocking { NotificationPreferences.update { previous }; Unit }
    @Test fun homeEntryRemainsAvailable() {
        compose.setContent { MaterialTheme { NotificationHomeEntry(24.dp, true) } }
        compose.onNodeWithContentDescription("Notification inbox").assertIsDisplayed().assertHasClickAction()
    }
    @Test fun homeEntryShowsCommittedSetupWhilePreferenceWriteIsInFlight() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val inbox = hasContentDescription(context.getString(R.string.notification_inbox))
        val editing = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val writer = async(Dispatchers.Default) {
            NotificationPreferences.update {
                editing.countDown()
                check(allowCommit.await(5, TimeUnit.SECONDS)) { "Home waited for the preference writer" }
                it.copy(setup = false)
            }
        }
        try {
            assertTrue("Edit must be in progress", editing.await(5, TimeUnit.SECONDS))
            compose.setContent { MaterialTheme { NotificationHomeEntry(24.dp, hasAccess = false) } }
            compose.onNode(inbox).assertIsDisplayed().assertHasClickAction()
        } finally {
            allowCommit.countDown()
        }
        assertTrue(writer.await())
        assertFalse(NotificationPreferences.state.value.setup)
        compose.waitUntil(5_000) { compose.onAllNodes(inbox).fetchSemanticsNodes().isEmpty() }
    }
    @Test fun globalPauseLivesBelowViewChoicesAndNotOnContextPages() {
        compose.setContent { MaterialTheme { NotificationInbox(onBack = {}) } }
        compose.onNodeWithContentDescription("Settings").performClick()
        val list = compose.onNodeWithTag("notification-inbox-list")
        val pause = "Pause rules, schedules and timers"
        val resume = "Resume rules, schedules and timers"
        list.performScrollToNode(hasText(pause))
        assertTrue(compose.onNodeWithText(pause).getUnclippedBoundsInRoot().top >=
            compose.onNodeWithText("Chronological").getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText(pause).performClick()
        compose.waitUntil(5000) { NotificationPreferences.state.value.paused }
        compose.onNodeWithText(resume).assertExists()
        for (destination in listOf("Quiet hours", "Filters")) {
            list.performScrollToNode(hasText(destination))
            compose.onNodeWithText(destination).performClick()
            compose.onNodeWithText(pause).assertDoesNotExist()
            compose.onNodeWithText(resume).assertDoesNotExist()
            androidx.test.espresso.Espresso.pressBack()
        }
        list.performScrollToNode(hasText(resume))
        compose.onNodeWithText(resume).performClick()
        compose.waitUntil(5000) { !NotificationPreferences.state.value.paused }
        compose.onNodeWithText(pause).assertExists()
    }
    @Test fun bottomNavigationAndConfigurationFitCompactPortrait() {
        compose.setContent { MaterialTheme { NotificationInbox(onBack = {}) } }
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        val heading = compose.onNodeWithText("Notification inbox").getUnclippedBoundsInRoot()
        val back = compose.onNodeWithContentDescription("All apps").getUnclippedBoundsInRoot()
        assertTrue("Inbox starts at the top", heading.top.value < 100f)
        assertTrue("Navigation must be below content", back.top > heading.bottom)
        compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasText("Pause rules, schedules and timers"))
        compose.onNodeWithText("Pause rules, schedules and timers").assertIsDisplayed().performClick()
        compose.onNodeWithText("Resume rules, schedules and timers").assertIsDisplayed()
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { bitmap ->
            val file = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "notification-portrait.png")
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun headersStayPinnedAcrossSettingsAndHistoryPages() {
        compose.setContent { MaterialTheme { NotificationInbox(onBack = {}) } }
        fun checkPinned() {
            val title = compose.onNodeWithText("Notification inbox").getUnclippedBoundsInRoot()
            val header = compose.onNodeWithTag("notification-fixed-header").getUnclippedBoundsInRoot()
            val list = compose.onNodeWithTag("notification-inbox-list")
            list.performTouchInput { swipeUp() }
            assertEquals(title, compose.onNodeWithText("Notification inbox").getUnclippedBoundsInRoot())
            assertEquals(header, compose.onNodeWithTag("notification-fixed-header").getUnclippedBoundsInRoot())
            list.performTouchInput { swipeDown() }
            assertEquals(header, compose.onNodeWithTag("notification-fixed-header").getUnclippedBoundsInRoot())
        }
        checkPinned()
        compose.onNodeWithContentDescription("Settings").performClick()
        checkPinned()
        for (page in listOf("Quiet hours", "Filters", "History", "Connection and privacy")) {
            compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasText(page))
            compose.onNodeWithText(page).performClick()
            checkPinned()
            androidx.test.espresso.Espresso.pressBack()
        }
        compose.onNodeWithContentDescription("Saved").performClick()
        checkPinned()
    }

    @Test fun enlargedTextKeepsControlsInsideFullHeightViewport() {
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, 2f),
            ) { MaterialTheme { NotificationInbox(onBack = {}) } }
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasText("Pause rules, schedules and timers"))
        val panel = compose.onNodeWithTag("notification-inbox-panel").fetchSemanticsNode().boundsInRoot
        compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().forEach { node ->
            val bounds = node.boundsInRoot
            if (bounds.width > 0 && bounds.height > 0) {
                assertTrue("Action outside safe viewport", bounds.top >= panel.top)
                assertTrue("Action below panel", bounds.bottom <= panel.bottom)
            }
        }
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        compose.onNodeWithText("Pause rules, schedules and timers").performClick()
        compose.onNodeWithText("Resume rules, schedules and timers").assertIsDisplayed()
    }

    @Test fun fullHeightViewportStartsAtTopAndPullsIntoReach() {
        compose.setContent { MaterialTheme { NotificationInbox(onBack = {}) } }
        compose.onNodeWithContentDescription("Settings").performClick()
        val panel = compose.onNodeWithTag("notification-inbox-panel").getUnclippedBoundsInRoot()
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        assertTrue("Portrait fills safe height", (panel.bottom - panel.top).value > (root.bottom - root.top).value * .8f)
        val heading = compose.onNodeWithText("Notification inbox").getUnclippedBoundsInRoot()
        val content = compose.onNodeWithText("Chronological").getUnclippedBoundsInRoot()
        val listBounds = compose.onNodeWithTag("notification-inbox-list").getUnclippedBoundsInRoot()
        val boundary = listBounds.bottom.value - reachableHeightDp((listBounds.bottom - listBounds.top).value)
        val canPullIntoReach = root.bottom - root.top >= root.right - root.left && boundary > listBounds.top.value + 1f
        assertTrue("Header starts at top", heading.top.value < boundary)
        compose.onNodeWithTag("notification-inbox-list").performTouchInput { swipeDown(startY = height * .1f, endY = height * .9f, durationMillis = 600) }
        assertEquals("Module title stays pinned during thumb reach", heading, compose.onNodeWithText("Notification inbox").getUnclippedBoundsInRoot())
        val lowered = compose.onNodeWithText("Chronological").getUnclippedBoundsInRoot()
        if (canPullIntoReach) assertTrue("Body controls move into thumb reach", lowered.top > content.top)
        else assertEquals("A landscape or already reachable viewport adds no pull-down gap", content.top, lowered.top)
        val back = compose.onNodeWithContentDescription("All apps").getUnclippedBoundsInRoot()
        compose.onNodeWithTag("notification-inbox-list").performTouchInput {
            swipeUp(startY = height * .8f, endY = height * .65f, durationMillis = 500)
        }
        val moved = compose.onNodeWithText("Chronological").getUnclippedBoundsInRoot()
        if (canPullIntoReach) assertTrue("Content moves back upward", moved.top < lowered.top)
        else assertTrue("The list can scroll without adding a reach gap", moved.top <= lowered.top)
        assertEquals(heading, compose.onNodeWithText("Notification inbox").getUnclippedBoundsInRoot())
        assertEquals(back, compose.onNodeWithContentDescription("All apps").getUnclippedBoundsInRoot())
        compose.onNodeWithContentDescription("All apps").performClick()
        compose.waitUntil(5000) {
            compose.onNodeWithText("Notification inbox").getUnclippedBoundsInRoot().top.value < boundary
        }
    }

}
