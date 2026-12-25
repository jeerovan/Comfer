package com.jeerovan.comfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notifications.ListenerHealth
import com.jeerovan.comfer.notifications.NotificationConfiguration
import com.jeerovan.comfer.notifications.NotificationPreferences
import com.jeerovan.comfer.notifications.NotificationRule
import com.jeerovan.comfer.notifications.NotificationRuleActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run alone with -e coldListener true in a fresh isolated process, initially ungranted. */
@SdkSuppress(minSdkVersion = 27)
class NotificationListenerColdStartTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val component = "${context.packageName}/com.jeerovan.comfer.MyNotificationListenerService"

    private fun listener(allow: Boolean) {
        val command = if (allow) "allow_listener" else "disallow_listener"
        val fd = instrumentation.uiAutomation.executeShellCommand("cmd notification $command $component")
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(40)
        assertTrue(message, condition())
    }

    private fun requireColdStart() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coldListener") == "true")
        check(context.packageName.endsWith(".notificationtest"))
        check(!MyNotificationListenerService.hasAccess(context))
    }

    private fun duringFirstRead(block: () -> Unit) {
        // Hold only the cold-load monitor. Android delivers the real service callback.
        synchronized(NotificationPreferences) {
            listener(true)
            await("Android never reached cold configuration loading") {
                Thread.getAllStackTraces().values.any { stack ->
                    stack.any { it.className == NotificationPreferences::class.java.name &&
                        it.methodName == "initializeOnce" }
                }
            }
            block()
        }
    }

    @Test fun coldListenerLeavesMainResponsiveUntilConfigurationIsReady() {
        requireColdStart()
        val snapshot = MyNotificationListenerService.snapshot
        try {
            duringFirstRead {
                val ran = CountDownLatch(1)
                Handler(Looper.getMainLooper()).post { ran.countDown() }
                assertTrue("Cold configuration loading blocked Main", ran.await(1, TimeUnit.SECONDS))
                assertNotEquals(ListenerHealth.CONNECTED, snapshot.value.health)
                assertTrue(snapshot.value.items.isEmpty())
            }
            await("Listener did not reconcile after loading") { snapshot.value.health == ListenerHealth.CONNECTED }
            await("Setup was not published") { NotificationPreferences.state.value.setup }
            val firstSession = snapshot.value.sessionId
            listener(false)
            await("Listener stayed connected") { snapshot.value.health != ListenerHealth.CONNECTED }
            listener(true)
            await("Reconnect did not publish a fresh session") {
                snapshot.value.health == ListenerHealth.CONNECTED && snapshot.value.sessionId != firstSession
            }
        } finally {
            listener(false)
        }
    }

    private fun withSavedConfiguration(raw: String, block: () -> Unit) {
        requireColdStart()
        val prefs = context.getSharedPreferences("notification_configuration", 0)
        val original = prefs.getString("config", null)
        try {
            check(prefs.edit().putString("config", raw).commit())
            block()
        } finally {
            listener(false)
            check(prefs.edit().putString("config", original).commit())
        }
    }

    @Test fun liveSnapshotAdvancesWhenCpuWorkersAreBusy() {
        val config = NotificationConfiguration(setup = true, historyEnabled = false)
        withSavedConfiguration(Json { encodeDefaults = true }.encodeToString(config)) {
            val manager = context.getSystemService(NotificationManager::class.java)
            val snapshot = MyNotificationListenerService.snapshot
            val channel = "listener-worker-test"
            val id = 74102
            manager.createNotificationChannel(NotificationChannel(channel, "Listener test", NotificationManager.IMPORTANCE_LOW))
            try {
                listener(true)
                await("Initial listener reconciliation failed") { snapshot.value.health == ListenerHealth.CONNECTED }
                val session = snapshot.value.sessionId
                fun post(title: String) {
                    manager.notify(id, Notification.Builder(context, channel)
                        .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(title)
                        .setContentText("Test only").setOnlyAlertOnce(true).build())
                }
                post("Initial")
                await("Android did not post the test notification") { manager.activeNotifications.any { it.id == id } }
                val key = manager.activeNotifications.single { it.id == id }.key
                fun visible(title: String) = snapshot.value.items.any { it.key == key && it.title == title }
                await("Listener missed the initial post") { visible("Initial") }

                // Hold Default's CPU permits without spinning or blocking Android's callback thread.
                val workers = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
                val entered = CountDownLatch(workers)
                val release = CountDownLatch(1)
                val advanced = runBlocking {
                    repeat(workers) {
                        launch(Dispatchers.Default) {
                            entered.countDown()
                            check(release.await(20, TimeUnit.SECONDS))
                        }
                    }
                    try {
                        assertTrue("CPU fixture did not start", entered.await(5, TimeUnit.SECONDS))
                        post("Updated")
                        await("Android did not publish the update") {
                            manager.activeNotifications.any { it.key == key &&
                                it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Updated" }
                        }
                        val start = SystemClock.elapsedRealtime()
                        while (!visible("Updated") && SystemClock.elapsedRealtime() - start < 3000) Thread.sleep(20)
                        val elapsed = SystemClock.elapsedRealtime() - start
                        val updated = visible("Updated") && elapsed <= 3000
                        instrumentation.sendStatus(2, android.os.Bundle().apply {
                            putString("listenerEvidence", "workers=$workers updated=$updated elapsedMs=$elapsed")
                        })
                        updated
                    } finally {
                        release.countDown()
                    }
                }
                await("Update missing after releasing CPU workers") { visible("Updated") }
                manager.cancel(id)
                await("Listener retained the cancelled post") { snapshot.value.items.none { it.key == key } }
                assertEquals(session, snapshot.value.sessionId)
                assertTrue("Live notification stayed stale while CPU workers were busy", advanced)
            } finally {
                manager.cancel(id)
                manager.deleteNotificationChannel(channel)
            }
        }
    }

    @Test @SdkSuppress(minSdkVersion = 27, maxSdkVersion = 32)
    fun queuedPostsUseSavedRulesInOrder() {
        val names = listOf("cold-first-fixture", "cold-second-fixture")
        val config = NotificationConfiguration(setup = true, generation = 37, rules = names.map {
            NotificationRule(it, it, terms = listOf(it), enabled = true, observeOnly = true)
        })
        withSavedConfiguration(Json { encodeDefaults = true }.encodeToString(config)) {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = "cold-listener-test"
            manager.createNotificationChannel(NotificationChannel(channel, "Listener test", NotificationManager.IMPORTANCE_LOW))
            try {
                duringFirstRead {
                    names.forEachIndexed { index, title ->
                        manager.notify(74100 + index, Notification.Builder(context, channel)
                            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(title)
                            .setContentText("Test only").build())
                        await("Test notification not posted") { manager.activeNotifications.any { it.id == 74100 + index } }
                    }
                    assertTrue(NotificationRuleActivity.state.value.isEmpty())
                }
                await("Saved rules did not process both posts") { NotificationRuleActivity.state.value.size >= 2 }
                assertEquals(names.reversed(), NotificationRuleActivity.state.value.map { it.ruleId })
                assertEquals(config, NotificationPreferences.state.value)
            } finally {
                names.indices.forEach { manager.cancel(74100 + it) }
                manager.deleteNotificationChannel(channel)
            }
        }
    }

    @Test fun invalidSettingsRemainPausedAndRecoverable() {
        withSavedConfiguration("{invalid") {
            listener(true)
            await("Listener did not recover") {
                MyNotificationListenerService.snapshot.value.health == ListenerHealth.CONNECTED
            }
            assertTrue(NotificationPreferences.recoveryNeeded.value)
            assertTrue(NotificationPreferences.state.value.paused)
            assertFalse(NotificationPreferences.state.value.historyEnabled)
            assertEquals("{invalid", context.getSharedPreferences("notification_configuration", 0).getString("config", null))
        }
    }
}
