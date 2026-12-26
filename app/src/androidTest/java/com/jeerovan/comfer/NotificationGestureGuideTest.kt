package com.jeerovan.comfer

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notifications.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NotificationGestureGuideTest {
    @get:Rule val compose = createComposeRule()
    private val prefs get() = InstrumentationRegistry.getInstrumentation().targetContext.getSharedPreferences(NOTIFICATION_GUIDE_PREFERENCES, Context.MODE_PRIVATE)
    private var previous: Map<String, *> = emptyMap<String, Any>()
    @Before fun setup() { previous = prefs.all; prefs.edit().clear().commit(); compose.mainClock.autoAdvance = false }
    @After fun cleanup() { prefs.edit().clear().also { e -> previous.forEach { (k, v) -> if (v is Boolean) e.putBoolean(k, v) } }.commit() }

    // The animation clock is paused, but guide reads and writes run on real IO.
    private fun awaitGuide(kind: NotificationGuide, visible: Boolean = true) {
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("notification-guide-${kind.name}")
                .fetchSemanticsNodes().isNotEmpty() == visible
        }
    }

    @Test fun cardRemainsInteractiveDuringColdGuideRead() {
        val callsOnMain = CopyOnWriteArrayList<Boolean>()
        val release = CountDownLatch(1)
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                if (name == NOTIFICATION_GUIDE_PREFERENCES) {
                    val onMain = Looper.myLooper() == Looper.getMainLooper()
                    callsOnMain += onMain
                    if (!onMain) check(release.await(10, TimeUnit.SECONDS))
                }
                return super.getSharedPreferences(name, mode)
            }
        }
        var taps = 0
        var direction by mutableStateOf(LayoutDirection.Ltr)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalContext provides context, LocalLayoutDirection provides direction) {
                    NotificationGuideTarget(listOf(NotificationGuide.RULE_SWIPE), true) {
                        Box(Modifier.fillMaxWidth().height(100.dp).testTag("card").clickable { taps++ })
                    }
                }
            }
            compose.mainClock.advanceTimeBy(80)
            compose.waitUntil(5_000) { callsOnMain.isNotEmpty() }
            assertFalse("Guide preferences opened on Main", callsOnMain.contains(true))
            for (layout in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                compose.runOnIdle { direction = layout }
                compose.mainClock.advanceTimeBy(48)
                compose.onNodeWithTag("card").performTouchInput { click() }
                compose.onNodeWithTag("notification-guide-RULE_SWIPE").assertDoesNotExist()
            }
            compose.runOnIdle { assertEquals(2, taps) }
        } finally { release.countDown() }
        awaitGuide(NotificationGuide.RULE_SWIPE)
        compose.onNodeWithTag("notification-guide-RULE_SWIPE").assertIsDisplayed()
    }

    @Test fun guidesRequireSuccessfulActionsAndPersistAcrossRemount() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var show by mutableStateOf(true)
        var acceptSwipe = false
        var swipes = 0
        compose.setContent { MaterialTheme { if (show) NotificationGuideTarget(listOf(NotificationGuide.CARD_HOLD, NotificationGuide.CARD_SWIPE), true) {
            NotificationSwipeContainer(enabled = true, onDismiss = {
                swipes++
                if (acceptSwipe) finishNotificationGuide(context, NotificationGuide.CARD_SWIPE)
                acceptSwipe
            }) {
                Card(Modifier.fillMaxWidth().height(160.dp).testTag("target").combinedClickable(
                    onClick = {}, onLongClick = { finishNotificationGuide(context, NotificationGuide.CARD_HOLD) },
                )) { Text("Notification") }
            }
        } } }
        compose.mainClock.advanceTimeBy(10000)
        awaitGuide(NotificationGuide.CARD_HOLD)
        compose.onNodeWithTag("notification-guide-CARD_HOLD").assertIsDisplayed()
        compose.onNodeWithTag("target").performTouchInput { click() }
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithTag("notification-guide-CARD_HOLD").assertIsDisplayed()
        val earlySwipe = compose.runOnIdle { finishNotificationGuide(context, NotificationGuide.CARD_SWIPE) }
        runBlocking { withTimeout(5_000) { earlySwipe.join() } }
        assertFalse(prefs.getBoolean("CARD_SWIPE", false))
        compose.onNodeWithTag("target").performTouchInput { longClick() }
        compose.mainClock.advanceTimeBy(100)
        awaitGuide(NotificationGuide.CARD_SWIPE)
        compose.onNodeWithTag("notification-guide-CARD_SWIPE").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(10000)
        compose.runOnIdle { show = false }; compose.mainClock.advanceTimeBy(32)
        compose.runOnIdle { show = true }; compose.mainClock.advanceTimeBy(100)
        awaitGuide(NotificationGuide.CARD_SWIPE)
        compose.onNodeWithTag("notification-guide-CARD_SWIPE").assertIsDisplayed()
        compose.onNodeWithTag("target").performTouchInput {
            swipe(center, center.copy(x = center.x - 20f), durationMillis = 1000)
        }
        compose.mainClock.advanceTimeBy(2000)
        assertEquals(0, swipes)
        compose.onNodeWithTag("notification-guide-CARD_SWIPE").assertIsDisplayed()
        compose.onNodeWithTag("target").performTouchInput { swipeLeft() }
        compose.mainClock.advanceTimeBy(2000)
        assertEquals(1, swipes)
        compose.onNodeWithTag("notification-guide-CARD_SWIPE").assertIsDisplayed()
        compose.runOnIdle { acceptSwipe = true }
        compose.onNodeWithTag("target").performTouchInput { swipeRight() }
        compose.mainClock.advanceTimeBy(2000)
        assertEquals(2, swipes)
        awaitGuide(NotificationGuide.CARD_SWIPE, visible = false)
        compose.onNodeWithTag("notification-guide-CARD_SWIPE").assertDoesNotExist()
        assertTrue(prefs.getBoolean("CARD_HOLD", false)); assertTrue(prefs.getBoolean("CARD_SWIPE", false))
        compose.runOnIdle { show = false }; compose.mainClock.advanceTimeBy(32)
        compose.runOnIdle { show = true }; compose.mainClock.advanceTimeBy(32)
        compose.onNodeWithTag("notification-guide-CARD_HOLD").assertDoesNotExist()
        compose.onNodeWithTag("notification-guide-CARD_SWIPE").assertDoesNotExist()
    }

    @Test fun disabledTargetDoesNotTeachAndSwipeMovesWithoutConsumingTap() {
        var enabled by mutableStateOf(false)
        var taps = 0
        compose.setContent { MaterialTheme { NotificationGuideTarget(listOf(NotificationGuide.RULE_SWIPE), enabled) {
            Card(Modifier.fillMaxWidth().height(160.dp).testTag("target").clickable { taps++ }) { Text("Rule") }
        } } }
        compose.mainClock.advanceTimeBy(6500)
        assertFalse(prefs.getBoolean("RULE_SWIPE", false))
        compose.onNodeWithTag("notification-guide-RULE_SWIPE").assertDoesNotExist()
        compose.runOnIdle { enabled = true }; compose.mainClock.advanceTimeBy(100)
        awaitGuide(NotificationGuide.RULE_SWIPE)
        val before = compose.onNodeWithTag("notification-guide-RULE_SWIPE").getUnclippedBoundsInRoot().left
        compose.mainClock.advanceTimeBy(1000)
        val after = compose.onNodeWithTag("notification-guide-RULE_SWIPE").getUnclippedBoundsInRoot().left
        assertTrue(after < before)
        compose.onNodeWithTag("target").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, taps) }
    }
}
