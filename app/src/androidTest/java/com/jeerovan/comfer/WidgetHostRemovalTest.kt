package com.jeerovan.comfer

import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.widget.RemoteViews
import android.widget.TextView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WidgetHostRemovalTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun startingWithBuiltInWidgetsDoesNotAcquireTheWidgetServiceOrCreateHosts() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var services = 0
        var hostLoopers = 0
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.APPWIDGET_SERVICE) services++
                return super.getSystemService(name)
            }

            // AppWidgetHost asks its context for the callback looper on construction.
            override fun getMainLooper(): Looper {
                hostLoopers++
                return super.getMainLooper()
            }
        }
        lateinit var hosts: WidgetHostManager
        instrumentation.runOnMainSync {
            hosts = WidgetHostManager(context).apply { initHosts() }
            hosts.startListening()
        }
        try {
            instrumentation.waitForIdleSync()
            assertEquals("Unexpected service and host setup", 0 to 0, services to hostLoopers)
            instrumentation.runOnMainSync {
                val left = hosts.leftHost
                assertSame(left, hosts.leftHost)
                assertEquals(1, hostLoopers)
                hosts.stopListening()
                hosts.startListening()
                assertSame(left, hosts.leftHost)
                assertEquals(1, hostLoopers)
                assertNotSame(left, hosts.rightHost)
                assertNotSame(left, hosts.mainHost)
                assertEquals(3, hostLoopers)
            }
        } finally {
            instrumentation.runOnMainSync { hosts.cleanup() }
        }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    @Test fun emptyPaneStaysUnregisteredAcrossHomeReturnAndReplacementReceivesUpdates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pkg = context.packageName
        check(pkg.endsWith(".notificationtest"))
        val widgets = AppWidgetManager.getInstance(context)
        val provider = ComponentName(context, AnrFixtureWidgetProvider::class.java)
        val label = widgets.installedProviders.single { it.provider == provider }.loadLabel(context.packageManager)
        val existingIds = widgets.getAppWidgetIds(provider).toSet()
        val slot = "widgets_center"
        val saved = runBlocking { ComferRepository.getWidgetPlacement(context, slot)?.widgetsJson }
        val prefs = (HomeGuideStep.entries.map { it.preferenceKey } +
            listOf(PreferenceManager.FEEDBACK_DIALOG, PreferenceManager.CUSTOM_WIDGETS)).associateWith {
            if (PreferenceManager.hasKey(context, it)) PreferenceManager.getBoolean(context, it, false) else null
        }
        val user = android.os.Process.myUserHandle().hashCode()
        val grants = shell("dumpsys appwidget").substringAfter("Grants:", "")
        val alreadyGranted = grants.lineSequence().any { it.trim().substringAfter("] ") == "user=$user package=$pkg" }
        fun listening(): Boolean {
            val hosts = shell("dumpsys appwidget").substringAfter("Hosts:").substringBefore("Grants:")
            val marker = "hostId:1025, pkg:$pkg}"
            if (marker !in hosts) return false
            val line = hosts.substringAfter(marker).trimStart().lineSequence().first()
            check(line.startsWith("callbacks=")) { "Unrecognized widget host callback record" }
            return line != "callbacks=null"
        }
        if (!alreadyGranted) shell("appwidget grantbind --package $pkg --user $user")
        try {
            prefs.keys.forEach { PreferenceManager.setBoolean(context, it, true) }
            runBlocking { ComferRepository.saveWidgetPlacement(context, slot, "[]") }
            ActivityScenario.launch(MainActivity::class.java).use { home ->
                val add = hasContentDescription(context.getString(R.string.add_widget))
                val hint = hasText(context.getString(R.string.long_press_to_add_edit_widgets))
                fun addFromPicker(): Int {
                    if (compose.onAllNodes(add).fetchSemanticsNodes().isEmpty()) {
                        compose.waitUntil(30_000) { compose.onAllNodes(hint).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNode(hint).performTouchInput { longClick() }
                    }
                    compose.onNode(add).performClick()
                    val loadedGrid = hasScrollToIndexAction() and SemanticsMatcher("has fixture provider group") {
                        (it.config.getOrNull(SemanticsProperties.IndexForKey)?.invoke(pkg) ?: -1) >= 0
                    }
                    compose.waitUntil(20_000) { compose.onAllNodes(loadedGrid).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(loadedGrid).performScrollToKey(pkg)
                    val preview = hasText(label) and hasClickAction() and isEnabled()
                    compose.waitUntil(15_000) { compose.onAllNodes(preview).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(preview).performClick()
                    var found = -1
                    compose.waitUntil(20_000) {
                        home.onActivity { activity ->
                            found = activity.window.decorView.allViews.filterIsInstance<AppWidgetHostView>()
                                .firstOrNull { it.isShown && it.appWidgetId !in existingIds && it.appWidgetInfo?.provider == provider }
                                ?.appWidgetId ?: -1
                        }
                        found > 0
                    }
                    compose.waitUntil(10_000) { listening() }
                    return found
                }
                fun checkUpdate(id: Int, text: String) {
                    widgets.updateAppWidget(id, RemoteViews("android", android.R.layout.simple_list_item_1).apply {
                        setTextViewText(android.R.id.text1, text)
                    })
                    compose.waitUntil(10_000) {
                        var visible = false
                        home.onActivity { activity ->
                            visible = activity.window.decorView.allViews.filterIsInstance<TextView>()
                                .any { it.isShown && it.text.toString() == text }
                        }
                        visible
                    }
                }
                val original = addFromPicker()
                checkUpdate(original, "First provider update")
                compose.onNodeWithContentDescription(context.getString(R.string.remove_widget)).performClick()
                compose.waitUntil(10_000) { widgets.getAppWidgetInfo(original) == null }
                compose.waitUntil(10_000) { !listening() }
                home.moveToState(Lifecycle.State.CREATED)
                compose.waitUntil(10_000) { !listening() }
                home.moveToState(Lifecycle.State.RESUMED)
                compose.onNodeWithContentDescription(context.getString(R.string.home_workspace)).assertIsDisplayed()
                val until = SystemClock.elapsedRealtime() + 1_000
                do {
                    assertFalse("Returning Home registered an empty widget pane after its last widget was removed", listening())
                } while (SystemClock.elapsedRealtime() < until)
                val replacement = addFromPicker()
                assertNotEquals(original, replacement)
                checkUpdate(replacement, "Replacement provider update")
            }
        } finally {
            val host = (context.applicationContext as ComferApp).widgetHostManager.mainHost
            (widgets.getAppWidgetIds(provider).toSet() - existingIds).forEach(host::deleteAppWidgetId)
            runBlocking { ComferRepository.saveWidgetPlacement(context, slot, saved ?: "[]") }
            prefs.forEach { (k, v) -> if (v == null) PreferenceManager.clear(context, k) else PreferenceManager.setBoolean(context, k, v) }
            if (!alreadyGranted) shell("appwidget revokebind --package $pkg --user $user")
        }
    }
}
