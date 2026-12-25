package com.jeerovan.comfer

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notifications.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

class NotificationInboxKeyguardTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    private fun ActivityScenario<GuideActivity>.mount(
        direction: LayoutDirection = LayoutDirection.Ltr,
        wrap: (Context) -> Context = { it },
        beforeCheck: () -> Unit,
    ) {
        onActivity { activity ->
            check(activity.packageName.endsWith(".notificationtest"))
            val observed = object : ContextWrapper(activity) {
                override fun getSystemService(name: String): Any? {
                    if (name == Context.KEYGUARD_SERVICE) beforeCheck()
                    return super.getSystemService(name)
                }
            }
            val wrapped = wrap(observed)
            activity.setContent {
                // Resolve Compose's scrolling policy against the original Activity. Its TV feature
                // check also reads PackageManager and must not receive the launch test's delay.
                CompositionLocalProvider(
                    LocalBringIntoViewSpec provides LocalBringIntoViewSpec.current,
                    LocalContext provides wrapped,
                    LocalLayoutDirection provides direction,
                ) {
                    MaterialTheme { NotificationInbox(onBack = {}) }
                }
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("saved-tab").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun withSavedCopy(
        app: String = context.packageName,
        profile: Int = android.os.Process.myUserHandle().hashCode(),
        block: (String) -> Unit,
    ) = runBlocking {
        check(context.packageName.endsWith(".notificationtest"))
        NotificationHistory.initialize(context)
        val previous = NotificationPreferences.state.value
        val item = NotificationItem("lock-check", app, profile, "Delivery check", "Fixture only",
            System.currentTimeMillis(), null, false, true, false)
        val id = savedNotificationId(item)
        try {
            NotificationPreferences.update { it.copy(historyEnabled = true, historySince = System.currentTimeMillis(),
                chronological = true, historyExcludedApps = emptySet(), protectedApps = emptySet()) }
            NotificationHistory.offer(item, canCapture = true)
            NotificationHistory.refresh()
            assertTrue(NotificationHistory.records.value.any { it.id == id })
            block(id)
        } finally {
            NotificationHistory.delete(id)
            NotificationPreferences.update { previous }
        }
    }

    private val settings = "com.android.settings"

    private fun ActivityScenario<GuideActivity>.showCopy(
        id: String,
        onLookup: () -> Unit,
        onLaunch: (Intent) -> Unit,
    ) {
        val armed = AtomicBoolean()
        mount(wrap = { base ->
            object : ContextWrapper(base) {
                override fun getPackageManager(): PackageManager {
                    if (armed.get()) onLookup()
                    return super.getPackageManager()
                }
                override fun startActivity(intent: Intent) = onLaunch(intent)
            }
        }) {}
        compose.onNodeWithTag("saved-tab").performClick()
        val list = compose.onNodeWithTag("notification-inbox-list")
        list.performScrollToNode(hasTestTag("saved-copy:$id"))
        // Wait for the independent display-name lookup before measuring the tap.
        val pm = context.packageManager
        val label = pm.getApplicationLabel(pm.getApplicationInfo(settings, 0)).toString()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        armed.set(true)
    }

    @Test fun openingSavedCopyKeepsMainResponsive() = withSavedCopy(settings) { id ->
        val blocked = AtomicInteger()
        val launches = AtomicInteger()
        val reads = AtomicInteger()
        val expected = requireNotNull(context.packageManager.getLaunchIntentForPackage(settings)?.component)
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.showCopy(id, onLookup = {
                reads.incrementAndGet()
                val heartbeat = CountDownLatch(1)
                Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
                if (!heartbeat.await(1, TimeUnit.SECONDS)) blocked.incrementAndGet()
            }) { intent ->
                assertEquals(expected, intent.component)
                assertEquals(Looper.getMainLooper(), Looper.myLooper())
                launches.incrementAndGet()
            }
            compose.onNodeWithTag("saved-copy:$id").performClick()
            compose.waitUntil(5_000) { launches.get() != 0 }
            assertEquals(1, launches.get())
            assertTrue(NotificationHistory.records.value.any { it.id == id })
            assertEquals("Saved package lookup stalled Main", 0, blocked.get())
            assertEquals("Expected one package lookup", 1, reads.get())
        }
    }

    @Test fun repeatedTapDuringLookupOpensOnlyOnce() = withSavedCopy(settings) { id ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val launches = AtomicInteger()
        val reads = AtomicInteger()
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.showCopy(id, onLookup = {
                reads.incrementAndGet()
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }) { launches.incrementAndGet() }
            val card = compose.onNodeWithTag("saved-copy:$id")
            try {
                card.performClick()
                compose.waitUntil(5_000) { entered.count == 0L }
                card.assertIsNotEnabled().performTouchInput { click() }
            } finally {
                release.countDown()
            }
            compose.waitUntil(5_000) { launches.get() > 0 }
            card.assertIsEnabled()
            assertEquals(1, reads.get())
            assertEquals(1, launches.get())
        }
    }

    @Test fun leavingSavedOrPausingCancelsLookupAndAllowsRetry() = withSavedCopy(settings) { id ->
        for (pause in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val launches = AtomicInteger()
            ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
                scenario.showCopy(id, onLookup = {
                    if (entered.count != 0L) {
                        entered.countDown()
                        check(release.await(20, TimeUnit.SECONDS))
                        returned.countDown()
                    }
                }) { launches.incrementAndGet() }
                val card = compose.onNodeWithTag("saved-copy:$id")
                try {
                    card.performClick()
                    compose.waitUntil(5_000) { entered.count == 0L }
                    if (pause) {
                        scenario.moveToState(Lifecycle.State.CREATED)
                        scenario.moveToState(Lifecycle.State.RESUMED)
                    } else {
                        compose.onNodeWithContentDescription(context.getString(R.string.notification_all)).performClick()
                        card.assertDoesNotExist()
                        compose.onNodeWithTag("saved-tab").performClick()
                    }
                    compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasTestTag("saved-copy:$id"))
                    card.assertIsEnabled()
                } finally {
                    release.countDown()
                }
                assertTrue(returned.await(5, TimeUnit.SECONDS))
                compose.waitForIdle()
                assertEquals(0, launches.get())
                card.performClick()
                compose.waitUntil(5_000) { launches.get() > 0 }
                assertEquals(1, launches.get())
            }
        }
    }

    @Test fun otherProfileIsRejectedBeforeLookup() =
        withSavedCopy(settings, android.os.Process.myUserHandle().hashCode() + 1) { id ->
            val reads = AtomicInteger()
            val launches = AtomicInteger()
            ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
                scenario.showCopy(id, onLookup = { reads.incrementAndGet() }) { launches.incrementAndGet() }
                compose.onNodeWithTag("saved-copy:$id").performClick()
                val message = context.getString(R.string.notification_saved_app_open_failed)
                compose.onNodeWithTag("notification-inbox-list").performScrollToNode(hasText(message))
                compose.onNodeWithText(message).assertIsDisplayed()
                assertEquals(0, reads.get())
                assertEquals(0, launches.get())
                assertTrue(NotificationHistory.records.value.any { it.id == id })
            }
        }

    @Test fun unavailableAppPreservesCopyAndShowsFailure() = withSavedCopy("com.jeerovan.fixture.missing") { id ->
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.mount {}
            compose.onNodeWithTag("saved-tab").performClick()
            val list = compose.onNodeWithTag("notification-inbox-list")
            list.performScrollToNode(hasTestTag("saved-copy:$id"))
            val card = compose.onNodeWithTag("saved-copy:$id")
            card.performClick()
            val message = context.getString(R.string.notification_saved_app_open_failed)
            compose.waitUntil(5_000) { compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
            list.performScrollToNode(hasText(message))
            compose.onNodeWithText(message).assertIsDisplayed()
            assertTrue(NotificationHistory.records.value.any { it.id == id })
        }
    }

    @Test fun pausedReadCannotRevealHistoryAndFailedCheckRetries() = withSavedCopy { id ->
        for (direction in LayoutDirection.entries) {
            val first = CountDownLatch(1)
            val release = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val denied = CountDownLatch(1)
            val retry = CountDownLatch(1)
            val allow = CountDownLatch(1)
            val prompt = context.getString(R.string.ui_unlock_your_device_to_view_saved_notifications)
            val copy = compose.onNodeWithTag("saved-copy:$id")
            ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
                scenario.mount(direction) {
                    if (first.count != 0L) {
                        first.countDown()
                        check(release.await(20, TimeUnit.SECONDS))
                        returned.countDown()
                    } else if (denied.count != 0L) {
                        denied.countDown()
                        throw SecurityException("Controlled lock lookup failure")
                    } else {
                        retry.countDown()
                        check(allow.await(20, TimeUnit.SECONDS))
                    }
                }
                try {
                    compose.onNodeWithTag("saved-tab").performClick()
                    compose.waitUntil(5_000) { first.count == 0L }
                    val list = compose.onNodeWithTag("notification-inbox-list")
                    list.performScrollToNode(hasTestTag("saved-search"))
                    copy.assertDoesNotExist()
                    compose.onNodeWithText(prompt).assertDoesNotExist()
                    scenario.moveToState(Lifecycle.State.CREATED)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    compose.waitUntil(5_000) { retry.count == 0L }
                    // Return the old, unlocked answer while the current retry is still held.
                    release.countDown()
                    compose.waitUntil(5_000) { returned.count == 0L }
                    list.performScrollToNode(hasText(prompt))
                    compose.onNodeWithText(prompt).assertIsDisplayed()
                    copy.assertDoesNotExist()
                    allow.countDown()
                    compose.waitUntil(10_000) { compose.onAllNodesWithTag("saved-copy:$id").fetchSemanticsNodes().isNotEmpty() }
                    copy.assertIsDisplayed()
                    compose.onNodeWithText(prompt).assertDoesNotExist()
                } finally {
                    release.countDown()
                    allow.countDown()
                }
            }
        }
    }

    @Test fun returningToAnUnlockedSavedRuleKeepsTheDraft() = withSavedCopy { id ->
        val hold = AtomicBoolean(false)
        val pending = CountDownLatch(1)
        val release = CountDownLatch(1)
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.mount {
                if (hold.get()) {
                    pending.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
            }
            compose.onNodeWithTag("saved-tab").performClick()
            val list = compose.onNodeWithTag("notification-inbox-list")
            list.performScrollToNode(hasTestTag("saved-copy:$id"))
            compose.onNodeWithTag("saved-copy:$id").performTouchInput { longClick() }
            compose.onNodeWithText(context.getString(R.string.notification_more)).performClick()
            val create = context.getString(R.string.ui_create_content_rule)
            list.performScrollToNode(hasText(create))
            compose.onNodeWithText(create).performClick()
            val name = context.getString(R.string.ui_rule_name)
            list.performScrollToNode(hasText(name))
            compose.onNodeWithText(name).performTextReplacement("Unsaved edit")
            compose.onNodeWithText("Unsaved edit").assertExists()
            scenario.moveToState(Lifecycle.State.CREATED)
            hold.set(true)
            try {
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil(5_000) { pending.count == 0L }
                compose.onNodeWithText("Unsaved edit").assertDoesNotExist()
            } finally {
                release.countDown()
            }
            list.performScrollToNode(hasText(name))
            compose.onNodeWithText("Unsaved edit").assertExists()
        }
    }

    @Test fun savedHistoryChecksLeaveMainResponsive() {
        val main = Handler(Looper.getMainLooper())
        val checks = AtomicInteger()
        val blocked = AtomicInteger()
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.mount {
                // Hold the service lookup until Main services a message, with a bounded fallback.
                val heartbeat = CountDownLatch(1)
                main.post { heartbeat.countDown() }
                if (!heartbeat.await(1, TimeUnit.SECONDS)) blocked.incrementAndGet()
                checks.incrementAndGet()
            }
            val liveChecks = checks.get()
            compose.onNodeWithTag("saved-tab").performClick()
            compose.waitUntil(10_000) { checks.get() >= 2 }
            assertEquals("Keyguard lookup stalled Main", 0, blocked.get())
            assertEquals("Live inbox should not poll the history lock", 0, liveChecks)
        }
    }
}
