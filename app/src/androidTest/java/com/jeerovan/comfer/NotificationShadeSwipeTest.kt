package com.jeerovan.comfer

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class NotificationShadeSwipeTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun slowUnavailableServiceLeavesHomeResponsiveAndAllowsRetry() {
        runBlocking { StartupCoordinator.awaitReady() }
        val responses = LinkedBlockingQueue<Boolean>()
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val context = object : ContextWrapper(activity) {
                    override fun getSystemService(name: String): Any? {
                        if (name != "statusbar") return super.getSystemService(name)
                        val heartbeat = CountDownLatch(1)
                        Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
                        responses.add(heartbeat.await(1, TimeUnit.SECONDS))
                        return null
                    }
                }
                val model = ViewModelProvider(activity)[SettingsViewModel::class.java]
                val manager = AppWidgetManager.getInstance(activity)
                val host = AppWidgetHost(activity, 9158)
                activity.setContent {
                    CompositionLocalProvider(LocalContext provides context) {
                        MaterialTheme {
                            QuickListOverlay(emptyList(), emptyMap(), { manager }, { host }, emptyList(), model,
                                batteryState = rememberBatteryState(enabled = false),
                                onSwipeUp = {}, onSwipeRight = {}, onSwipeLeft = {},
                                onShowSearch = {}, onDoubleTap = {})
                        }
                    }
                }
            }
            repeat(2) {
                compose.onNodeWithTag("home-gesture-surface").performTouchInput {
                    val start = Offset(width * .08f, height * .28f)
                    down(start)
                    moveBy(Offset(0f, 130f * density), 200)
                    up()
                }
                assertEquals("Home must process input while the shade service lookup is pending",
                    true, responses.poll(5, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun repeatedSwipesShareOneLookupAndPauseDiscardsItsResult() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lookups = AtomicInteger()
        val expansions = LinkedBlockingQueue<Int>()
        var swipe: () -> Unit = {}
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    activity.setContent {
                        val request = rememberNotificationShadeSwipe(activity) {
                            val number = lookups.incrementAndGet()
                            if (number == 1) {
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                            }
                            val expand: () -> Unit = { expansions.add(number) }
                            expand
                        }
                        SideEffect { swipe = request }
                    }
                }
                compose.runOnIdle { swipe() }
                assertTrue("First swipe entered the lookup", entered.await(5, TimeUnit.SECONDS))
                compose.runOnIdle { swipe() }
                scenario.moveToState(Lifecycle.State.STARTED)
                release.countDown()
                assertNull("A paused Home must discard its late expansion",
                    expansions.poll(1, TimeUnit.SECONDS))
                assertEquals("Concurrent swipes should share one lookup", 1, lookups.get())
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.runOnIdle { swipe() }
                assertEquals("A fresh swipe after resume can open the shade", 2,
                    expansions.poll(5, TimeUnit.SECONDS))
            } finally {
                release.countDown()
            }
        }
    }
}
