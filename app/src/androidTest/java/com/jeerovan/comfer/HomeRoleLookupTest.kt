package com.jeerovan.comfer

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import com.jeerovan.comfer.utils.CommonUtil
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class HomeRoleLookupTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun pendingHomeCheckKeepsWorkspaceUsableAndRefreshesOncePerResume() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val calls = AtomicInteger()
        val queriedOnMain = AtomicBoolean()
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            lateinit var label: String
            lateinit var workspace: String
            try {
                scenario.onActivity { activity ->
                    check(activity.packageName.endsWith(".notificationtest"))
                    label = activity.getString(R.string.set_default_launcher)
                    workspace = activity.getString(R.string.home_workspace)
                    val context = object : ContextWrapper(activity) {
                        override fun getPackageManager(): PackageManager {
                            // Other Compose services also use PackageManager. Delay only the Home-role lookup.
                            if (Thread.currentThread().stackTrace.any {
                                it.className == CommonUtil::class.java.name && it.methodName == "isDefaultLauncher"
                            }) {
                                calls.incrementAndGet()
                                entered.countDown()
                                if (Looper.myLooper() == Looper.getMainLooper()) queriedOnMain.set(true)
                                else check(release.await(15, TimeUnit.SECONDS))
                            }
                            return super.getPackageManager()
                        }
                    }
                    val model = ViewModelProvider(activity)[SettingsViewModel::class.java]
                    val manager = AppWidgetManager.getInstance(activity)
                    val host = AppWidgetHost(activity, 9159)
                    activity.setContent {
                        CompositionLocalProvider(LocalContext provides context) {
                            MaterialTheme {
                                QuickListOverlay(emptyList(), emptyMap(), { manager }, { host }, emptyList(), model,
                                    batteryState = rememberBatteryState(false), onSwipeUp = {}, onSwipeRight = {},
                                    onSwipeLeft = {}, onShowSearch = {}, onDoubleTap = {})
                            }
                        }
                    }
                }
                compose.waitUntil(10_000) { entered.count == 0L }
                compose.onNodeWithTag("home-gesture-surface").assertIsDisplayed()
                compose.onNodeWithText(label).assertDoesNotExist()
                compose.onNodeWithContentDescription(workspace).performClick()
                compose.onNodeWithTag("workspace-module-search").assertIsDisplayed()
                Espresso.pressBack()
                release.countDown()
                // Android resolves the real Home owner. This isolated package cannot hold the role.
                compose.waitUntil(10_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(1, calls.get())
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil(10_000) {
                    calls.get() >= 2 && compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(label).assertIsDisplayed()
                assertEquals(2, calls.get())
                assertFalse(queriedOnMain.get())
            } finally {
                release.countDown()
            }
        }
    }
}
