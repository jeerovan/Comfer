package com.jeerovan.comfer

import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class IconLaunchTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val lookups = AtomicInteger()
    private val launches = AtomicInteger()
    private val unexpected = CountDownLatch(1)
    @Volatile private var armed = false

    private fun tap() = compose.onNodeWithContentDescription("Test Settings")
        .performTouchInput { click() }

    private fun withSlowLookup(checkLaunch: (ActivityScenario<GuideActivity>) -> Unit) {
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                check(activity.packageName.endsWith(".notificationtest"))
                val target = "com.android.settings"
                checkNotNull(activity.packageManager.getLaunchIntentForPackage(target))
                // Delay the real lookup and capture dispatch without leaving the test Activity.
                val recording = object : ContextWrapper(activity) {
                    override fun getPackageManager(): PackageManager {
                        if (armed && Looper.myLooper() != Looper.getMainLooper()) {
                            if (lookups.incrementAndGet() == 1) {
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                            }
                        }
                        return super.getPackageManager()
                    }

                    override fun startActivity(intent: Intent) = startActivity(intent, null)
                    override fun startActivity(intent: Intent, options: Bundle?) {
                        check(Looper.myLooper() == Looper.getMainLooper())
                        check(intent.component?.packageName == target)
                        if (launches.incrementAndGet() > 1) unexpected.countDown()
                    }
                }
                val app = AppInfo(null, ColorDrawable(Color.BLUE), "Test Settings", 1f,
                    target, null, null, null)
                activity.setContent {
                    CompositionLocalProvider(LocalContext provides recording) {
                        AppIcon(app, emptyList(), CircleShape, iconSize = 48.dp)
                    }
                }
            }
            compose.waitForIdle()
            armed = true
            try {
                tap()
                assertTrue("Lookup never started", entered.await(4, TimeUnit.SECONDS))
                checkLaunch(scenario)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun repeatTapDuringLookupStartsOnceThenAllowsAnotherLaunch() = withSlowLookup {
        tap()
        release.countDown()
        compose.waitUntil(4_000) { launches.get() > 0 }
        assertFalse("Two starts for the same pending icon", unexpected.await(750, TimeUnit.MILLISECONDS))
        assertEquals(1, lookups.get())
        tap()
        compose.waitUntil(4_000) { launches.get() == 2 }
    }

    @Test fun pauseInvalidatesLookupEvenAfterImmediateResume() = withSlowLookup { scenario ->
        scenario.moveToState(Lifecycle.State.STARTED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        release.countDown()
        tap()
        compose.waitUntil(4_000) { launches.get() > 0 }
        assertFalse("A launch survived pause", unexpected.await(750, TimeUnit.MILLISECONDS))
        assertEquals(2, lookups.get())
    }
}
