package com.jeerovan.comfer

import android.content.ContextWrapper
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import com.jeerovan.comfer.ui.theme.ComferTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class RecentsRequestTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val unblocked = CountDownLatch(1)
    private val checks = AtomicInteger()
    private lateinit var disclosure: String
    private lateinit var cancel: String
    private lateinit var workspace: String
    private lateinit var homePrompt: String

    private fun doubleTap() {
        // Stay above the Quick icons even when the Home gesture surface is short.
        compose.onNodeWithTag("home-gesture-surface").performTouchInput {
            doubleClick(Offset(width * .08f, height * .28f))
        }
    }

    private fun disclosed() = compose.onAllNodesWithText(disclosure).fetchSemanticsNodes().isNotEmpty()

    private fun awaitAndCancel() {
        compose.waitUntil(8_000) { disclosed() }
        compose.onNodeWithText(cancel).performClick()
        compose.waitUntil(5_000) { !disclosed() }
        compose.onNodeWithTag("home-gesture-surface").assertIsDisplayed()
    }

    private fun delayedCheck(test: (ActivityScenario<MainActivity>) -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(30_000) { StartupCoordinator.isReady }
            scenario.onActivity { activity ->
                check(activity.packageName.endsWith(".notificationtest"))
                check(!isAccessibilityServiceEnabled(activity, RecentsAccessibilityService::class.java))
                disclosure = activity.getString(R.string.recent_apps_permission_title)
                cancel = activity.getString(R.string.cancel_text)
                workspace = activity.getString(R.string.home_workspace)
                homePrompt = activity.getString(R.string.set_default_launcher)
                // Delay only the first worker check. Android still supplies the actual grant.
                val context = object : ContextWrapper(activity) {
                    override fun getPackageName(): String {
                        if (Thread.currentThread().stackTrace.any { it.methodName == "isAccessibilityServiceEnabled" }) {
                            check(Looper.myLooper() != Looper.getMainLooper())
                            if (checks.incrementAndGet() == 1) {
                                entered.countDown()
                                check(release.await(20, TimeUnit.SECONDS))
                                unblocked.countDown()
                            }
                        }
                        return super.getPackageName()
                    }
                }
                val models = ViewModelProvider(activity)
                val hosts = (activity.application as ComferApp).widgetHostManager
                activity.setContent {
                    CompositionLocalProvider(LocalContext provides context) {
                        ComferTheme {
                            LauncherScreen(models[AppInfoViewModel::class.java], models[SettingsViewModel::class.java],
                                models[MainViewModel::class.java], models[ContactsViewModel::class.java], hosts)
                        }
                    }
                }
            }
            try {
                compose.waitUntil(20_000) {
                    // Wait for the isolated launcher’s asynchronous Home role result.
                    compose.onAllNodesWithText(homePrompt).fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithTag("home-gesture-surface").fetchSemanticsNodes().isNotEmpty()
                }
                doubleTap()
                compose.waitUntil(5_000) { entered.count == 0L }
                test(scenario)
            } finally {
                release.countDown()
            }
        }
    }

    private fun checkNoDisclosure() {
        val deadline = android.os.SystemClock.elapsedRealtime() + 1_000
        compose.waitUntil(5_000) { disclosed() || android.os.SystemClock.elapsedRealtime() >= deadline }
        assertFalse("Unexpected Recents disclosure", disclosed())
    }

    private fun releaseObsoleteCheck() {
        release.countDown()
        assertTrue(unblocked.await(5, TimeUnit.SECONDS))
        checkNoDisclosure()
    }

    @Test fun repeatDoubleTapSharesPendingCheckAndCancelAllowsRetry() = delayedCheck {
        doubleTap()
        checkNoDisclosure()
        assertEquals("Only one pending permission check", 1, checks.get())
        release.countDown()
        awaitAndCancel()
        doubleTap()
        awaitAndCancel()
        assertEquals("Cancel permits a fresh check", 2, checks.get())
    }

    @Test fun pauseInvalidatesCheckEvenAfterResume() = delayedCheck { scenario ->
        scenario.moveToState(Lifecycle.State.STARTED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        releaseObsoleteCheck()
        doubleTap()
        awaitAndCancel()
    }

    @Test fun openingWorkspaceInvalidatesCheckAndHomeCanRetry() = delayedCheck {
        compose.onNodeWithContentDescription(workspace).performClick()
        compose.onNodeWithTag("workspace-module-search").assertIsDisplayed()
        releaseObsoleteCheck()
        Espresso.pressBack()
        compose.onNodeWithTag("home-gesture-surface").assertIsDisplayed()
        doubleTap()
        awaitAndCancel()
    }
}
