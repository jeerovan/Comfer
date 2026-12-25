package com.jeerovan.comfer

import android.Manifest
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import com.jeerovan.comfer.ui.theme.ComferTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ContactHomeAccessTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun permissionIsDeferredUntilContactsAndSlowReplyDoesNotBlockLeavingTab() {
        val reads = AtomicInteger()
        val mainReads = AtomicInteger()
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(30_000) { StartupCoordinator.isReady }
            lateinit var labels: List<String>
            scenario.onActivity { activity ->
                check(activity.packageName.endsWith(".notificationtest"))
                labels = listOf(R.string.home_workspace, R.string.contacts, R.string.applications,
                    R.string.requires_contact_permission).map(activity::getString)
                val context = object : ContextWrapper(activity) {
                    override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
                        if (permission != Manifest.permission.READ_CONTACTS) {
                            return super.checkPermission(permission, pid, uid)
                        }
                        reads.incrementAndGet()
                        if (Looper.myLooper() == Looper.getMainLooper()) mainReads.incrementAndGet()
                        else {
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                        return PackageManager.PERMISSION_DENIED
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
            val (workspace, contacts, applications, denied) = labels
            try {
                compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription(workspace).fetchSemanticsNodes().isNotEmpty() }
                assertEquals("Home queried contacts permission", 0, reads.get())
                compose.onNodeWithContentDescription(workspace).performClick()
                compose.onNodeWithTag("workspace-module-search").performClick()
                compose.waitUntil(8_000) { compose.onAllNodesWithText(contacts).fetchSemanticsNodes().isNotEmpty() }
                assertEquals("Apps queried contacts permission", 0, reads.get())
                compose.onNodeWithText(contacts).performClick()
                compose.waitUntil(5_000) { entered.count == 0L }
                compose.onNodeWithText(denied).assertDoesNotExist()
                compose.onNodeWithText(applications).performClick()
                compose.waitForIdle()
                compose.onNodeWithText(denied).assertDoesNotExist()
            } finally {
                release.countDown()
            }
            compose.onNodeWithText(contacts).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText(denied).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(0, mainReads.get())
            assertEquals(2, reads.get())
        }
    }
}
