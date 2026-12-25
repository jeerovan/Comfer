package com.jeerovan.comfer

import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.provider.AlarmClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ClockLaunchTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val editing = mutableStateOf(false)
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val unblocked = CountDownLatch(1)
    private val lookups = AtomicInteger()
    private val starts = CopyOnWriteArrayList<String>()
    private val guides = CopyOnWriteArrayList<String>()
    @Volatile private var armed = false

    private fun tap() = compose.onNodeWithTag("clock").performTouchInput { click() }
    private fun hold() = compose.onNodeWithTag("clock").performTouchInput { longClick() }

    // Only delay the first worker lookup. Android resolves the real implicit intents.
    // Capture the dispatch and guide completion without opening another app.
    private fun delayedAlarm(test: (ActivityScenario<GuideActivity>) -> Unit) {
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                check(activity.packageName.endsWith(".notificationtest"))
                checkNotNull(Intent(AlarmClock.ACTION_SHOW_ALARMS).resolveActivity(activity.packageManager))
                checkNotNull(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
                    .resolveActivity(activity.packageManager))
                val recording = object : ContextWrapper(activity) {
                    override fun getPackageManager(): PackageManager {
                        if (armed && Looper.myLooper() != Looper.getMainLooper() &&
                            lookups.incrementAndGet() == 1) {
                            entered.countDown()
                            check(release.await(12, TimeUnit.SECONDS))
                            unblocked.countDown()
                        }
                        return super.getPackageManager()
                    }

                    override fun startActivity(intent: Intent) {
                        check(Looper.myLooper() == Looper.getMainLooper())
                        check(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
                        starts.add(when {
                            intent.action == AlarmClock.ACTION_SHOW_ALARMS -> "alarm"
                            intent.action == Intent.ACTION_MAIN &&
                                intent.hasCategory(Intent.CATEGORY_APP_CALENDAR) -> "calendar"
                            else -> error("Unexpected clock intent")
                        })
                    }
                }
                activity.setContent {
                    CompositionLocalProvider(LocalContext provides recording) {
                        ProvideHomeWidgetTime {
                            Box(Modifier.testTag("clock")) {
                                WidgetClock(SettingsUiState(showAnalog = true), Color.White, editing.value,
                                    onTap = { guides.add("alarm") }, onLongPress = { guides.add("calendar") })
                            }
                        }
                    }
                }
            }
            compose.waitForIdle()
            armed = true
            try {
                tap()
                assertTrue("Worker lookup never started", entered.await(4, TimeUnit.SECONDS))
                test(scenario)
            } finally {
                release.countDown()
            }
        }
    }

    private fun releaseAndCheck(vararg expected: String) {
        release.countDown()
        assertTrue("Delayed lookup was never released", unblocked.await(4, TimeUnit.SECONDS))
        if (expected.isNotEmpty()) compose.waitUntil(5_000) { guides.isNotEmpty() }
        // Keep pumping the Compose dispatcher even when Calendar completed first.
        val deadline = android.os.SystemClock.elapsedRealtime() + 900
        compose.waitUntil(4_000) {
            starts.size > expected.size || android.os.SystemClock.elapsedRealtime() >= deadline
        }
        assertEquals("Unexpected clock launches", expected.toList(), starts)
        assertEquals(starts, guides)
    }

    private fun checkCancelledThenRetry() {
        releaseAndCheck()
        hold()
        compose.waitUntil(5_000) { guides.contains("calendar") }
        assertEquals(listOf("calendar"), starts)
        assertEquals(starts, guides)
    }

    @Test fun repeatedTapSharesLookupAndFreshTapStillWorks() = delayedAlarm {
        tap()
        releaseAndCheck("alarm")
        assertEquals(1, lookups.get())
        tap()
        compose.waitUntil(5_000) { guides.size == 2 }
        assertEquals(listOf("alarm", "alarm"), starts)
        assertEquals(starts, guides)
    }

    @Test fun calendarSupersedesPendingAlarm() = delayedAlarm {
        hold()
        compose.waitUntil(5_000) { guides.contains("calendar") }
        releaseAndCheck("calendar")
    }

    @Test fun pauseResumeInvalidatesPendingAlarm() = delayedAlarm { scenario ->
        scenario.moveToState(Lifecycle.State.STARTED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        checkCancelledThenRetry()
    }

    @Test fun enteringEditModeInvalidatesPendingAlarm() = delayedAlarm {
        compose.runOnIdle { editing.value = true }
        compose.waitForIdle()
        tap()
        assertEquals(1, lookups.get())
        compose.runOnIdle { editing.value = false }
        compose.waitForIdle()
        checkCancelledThenRetry()
    }
}
