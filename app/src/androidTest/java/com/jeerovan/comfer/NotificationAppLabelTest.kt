package com.jeerovan.comfer

import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notifications.WithInboxLabels
import com.jeerovan.comfer.notifications.appLabel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NotificationAppLabelTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun repeatedLabelsKeepMainResponsive() {
        val reads = AtomicInteger()
        val blocked = AtomicInteger()
        val observed = object : ContextWrapper(context) {
            override fun getPackageManager(): PackageManager {
                if (reads.incrementAndGet() == 1) {
                    val heartbeat = CountDownLatch(1)
                    Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
                    if (!heartbeat.await(1, TimeUnit.SECONDS)) blocked.incrementAndGet()
                }
                return super.getPackageManager()
            }
        }
        val expected = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        compose.setContent {
            WithInboxLabels {
                Column {
                    repeat(6) { Text(appLabel(observed, context.packageName)) }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().size == 6 }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("actionEvidence", "managerReads=${reads.get()} blocked=${blocked.get()}")
        })
        assertEquals("Label lookup stalled Main", 0, blocked.get())
        assertEquals("Rows should share the package lookup", 1, reads.get())
    }

    @Test fun lateResultCannotReplaceAnotherPackageInEitherDirection() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        val observed = object : ContextWrapper(context) {
            override fun getPackageManager(): PackageManager {
                if (reads.incrementAndGet() == 1) {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return super.getPackageManager()
            }
        }
        val expected = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        val missing = "com.jeerovan.fixture.missing"
        val target = mutableStateOf(context.packageName)
        compose.setContent {
            WithInboxLabels {
                Column {
                    for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                        CompositionLocalProvider(LocalLayoutDirection provides direction) {
                            Text(appLabel(observed, target.value))
                        }
                    }
                }
            }
        }
        try {
            compose.waitUntil(5_000) { started.count == 0L }
            compose.runOnIdle { target.value = missing }
            compose.waitUntil(5_000) { reads.get() == 2 }
            compose.onAllNodesWithText(missing).assertCountEquals(2)
        } finally {
            release.countDown()
        }
        compose.waitForIdle()
        compose.onAllNodesWithText(expected).assertCountEquals(0)
        compose.runOnIdle { target.value = context.packageName }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().size == 2 }
        compose.runOnIdle { target.value = missing }
        compose.onAllNodesWithText(missing).assertCountEquals(2)
        assertEquals(2, reads.get())
    }

    @Test fun returningToInboxRetriesUnavailablePackage() {
        val reads = AtomicInteger()
        val observed = object : ContextWrapper(context) {
            override fun getPackageManager(): PackageManager {
                if (reads.incrementAndGet() == 1) throw SecurityException("Unavailable on first read")
                return super.getPackageManager()
            }
        }
        val expected = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        compose.setContent { WithInboxLabels { Text(appLabel(observed, context.packageName)) } }
        compose.waitUntil(5_000) { reads.get() == 1 }
        compose.onAllNodesWithText(context.packageName).assertCountEquals(1)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().size == 1 }
        assertEquals(2, reads.get())
    }
}
