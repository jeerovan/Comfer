package com.jeerovan.comfer

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.espresso.Espresso
import com.jeerovan.comfer.data.ComferRepository
import com.jeerovan.comfer.ui.theme.ComferTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WidgetProviderRecoveryTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun widgetResultsOnlyQueryValidSuccessfulIdsOffMain() = runBlocking {
        withContext(Dispatchers.Main) {
            val lookups = mutableListOf<Pair<Int, Boolean>>()
            val provider = AppWidgetProviderInfo()
            val lookup = { id: Int ->
                lookups += id to (Looper.myLooper() == Looper.getMainLooper())
                provider
            }
            assertNull(readWidgetResultProvider(false, 31, lookup))
            assertNull(readWidgetResultProvider(true, AppWidgetManager.INVALID_APPWIDGET_ID, lookup))
            assertSame(provider, readWidgetResultProvider(true, 32, lookup))
            assertEquals(listOf(32 to false), lookups)
            assertTrue(Looper.myLooper() == Looper.getMainLooper())
        }
    }
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private class PackageContext(base: Context, val beforeRegister: () -> Unit) : ContextWrapper(base) {
        val calls = CopyOnWriteArrayList<String>()
        @Volatile private var listener: BroadcastReceiver? = null

        private fun record(action: String) {
            calls += "$action on " + if (Looper.myLooper() == Looper.getMainLooper()) "Main" else "worker"
        }

        private fun register(receiver: BroadcastReceiver?, filter: IntentFilter?, call: () -> Intent?): Intent? {
            if (filter?.hasAction(Intent.ACTION_PACKAGE_CHANGED) != true || !filter.hasDataScheme("package")) return call()
            beforeRegister()
            return call().also {
                listener = receiver
                record("register")
            }
        }

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?,
            permission: String?, scheduler: Handler?): Intent? =
            register(receiver, filter) { super.registerReceiver(receiver, filter, permission, scheduler) }

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?,
            permission: String?, scheduler: Handler?, flags: Int): Intent? =
            register(receiver, filter) { super.registerReceiver(receiver, filter, permission, scheduler, flags) }

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            super.unregisterReceiver(receiver)
            if (receiver === listener) record("remove")
        }
    }

    private fun ActivityScenario<GuideActivity>.mountPanel(queries: AtomicInteger, beforeRegister: () -> Unit = {}): PackageContext {
        check(context.packageName.endsWith(".notificationtest"))
        lateinit var observed: PackageContext
        val host = AppWidgetHost(context, 22060)
        val manager = AppWidgetManager.getInstance(context)
        onActivity { activity ->
            observed = PackageContext(activity, beforeRegister)
            activity.setContent {
                CompositionLocalProvider(LocalContext provides observed) {
                    ComferTheme {
                        WidgetHostScreen(Modifier.fillMaxSize(), manager, host, "listener-test", 4, {}, {},
                            providerInventoryLoader = {
                                getWidgetProviderInventory(it)?.also { queries.incrementAndGet() }
                            })
                    }
                }
            }
        }
        return observed
    }

    @Test fun panelRegistersAndRemovesPackageListenerOffMain() {
        val queries = AtomicInteger()
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            val observed = scenario.mountPanel(queries)
            compose.waitUntil(10_000) { queries.get() > 0 && observed.calls.isNotEmpty() }
            // Change a test-only service to get a real, system-sent PACKAGE_CHANGED.
            val pm = context.packageManager
            val component = ComponentName(context, QuotaFixtureService::class.java)
            val previous = pm.getComponentEnabledSetting(component)
            val next = if (previous == PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            val before = queries.get()
            try {
                pm.setComponentEnabledSetting(component, next, PackageManager.DONT_KILL_APP)
                compose.waitUntil(20_000) { queries.get() > before }
            } finally {
                pm.setComponentEnabledSetting(component, previous, PackageManager.DONT_KILL_APP)
            }
            scenario.onActivity { it.setContent {} }
            compose.waitUntil(10_000) { observed.calls.size >= 2 }
            assertEquals(listOf("register on worker", "remove on worker"), observed.calls)
        }
    }

    @Test fun panelClosedDuringRegistrationReleasesLateListenerWithoutRefreshing() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queries = AtomicInteger()
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            val observed = scenario.mountPanel(queries) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
            }
            try {
                compose.waitUntil(10_000) { entered.count == 0L }
                scenario.onActivity { it.setContent {} }
                compose.waitForIdle()
            } finally {
                release.countDown()
            }
            compose.waitUntil(10_000) { observed.calls.size >= 2 }
            assertEquals(listOf("register on worker", "remove on worker"), observed.calls)
            assertEquals(0, queries.get())
        }
    }

    @Test fun unavailablePackageListenerStillLoadsAndRetriesOnResume() {
        val attempts = AtomicInteger()
        val queries = AtomicInteger()
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            val observed = scenario.mountPanel(queries) {
                if (attempts.incrementAndGet() == 1) throw SecurityException("controlled listener failure")
            }
            compose.waitUntil(10_000) { queries.get() == 1 }
            assertTrue(observed.calls.isEmpty())
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(10_000) { queries.get() == 2 && observed.calls.isNotEmpty() }
            scenario.onActivity { it.setContent {} }
            compose.waitUntil(10_000) { observed.calls.size >= 2 }
            assertEquals(listOf("register on worker", "remove on worker"), observed.calls)
        }
    }

    @Test fun visiblePickerUsesLatestResumeAndReopensWithoutReloadingLabels() {
        val manager = AppWidgetManager.getInstance(context)
        val provider = manager.installedProviders.first {
            !WidgetInflationGuard.isKnownUnsafe(it.provider.flattenToShortString())
        }
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        val refreshed = AtomicInteger()
        val host = AppWidgetHost(context, 22059)
        val add = context.getString(R.string.add_widget)
        try {
            ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        ComferTheme {
                            WidgetHostScreen(Modifier.fillMaxSize(), manager, host, "picker-label-test", 4, {}, {},
                                providerInventoryLoader = {
                                    val generation = refreshed.incrementAndGet()
                                    WidgetProviderInventory(listOf(provider)) {
                                        reads.incrementAndGet()
                                        if (generation == 1) {
                                            firstRead.countDown()
                                            check(release.await(30, TimeUnit.SECONDS))
                                            "Old provider label"
                                        } else "Updated provider label"
                                    }
                                })
                        }
                    }
                }
                val hint = context.getString(R.string.long_press_to_add_edit_widgets)
                compose.onNodeWithText(hint).performTouchInput { longClick() }
                assertEquals(0, reads.get())
                compose.onNodeWithContentDescription(add).performTouchInput { click() }
                compose.onNodeWithContentDescription(context.getString(R.string.close)).assertIsDisplayed()
                compose.waitUntil(10_000) { firstRead.count == 0L }
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithText("Updated provider label").fetchSemanticsNodes().isNotEmpty()
                }
                release.countDown()
                compose.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
                compose.onNodeWithContentDescription(add).performTouchInput { click() }
                compose.onNodeWithText("Updated provider label").assertIsDisplayed()
                compose.onNodeWithText("Old provider label").assertDoesNotExist()
                assertEquals(2, reads.get())
            }
        } finally {
            release.countDown()
            host.deleteHost()
        }
    }

    @Test fun defaultHomeLoadsRealWidgetPickerAfterLaunchAndRecreation() {
        check(context.packageName.endsWith(".notificationtest"))
        val keys = HomeGuideStep.entries.map { it.preferenceKey } +
            listOf(PreferenceManager.FEEDBACK_DIALOG, PreferenceManager.CUSTOM_WIDGETS)
        val previous = keys.associateWith {
            if (PreferenceManager.hasKey(context, it)) PreferenceManager.getBoolean(context, it, false) else null
        }
        val saved = runBlocking { ComferRepository.getWidgetPlacement(context, "widgets_center")?.widgetsJson }
        val first = AppWidgetManager.getInstance(context).installedProviders.first {
            !WidgetInflationGuard.isKnownUnsafe(it.provider.flattenToShortString())
        }
        val pm = context.packageManager
        val label = pm.getApplicationInfo(first.provider.packageName, 0).loadLabel(pm).toString()
        try {
            keys.forEach { PreferenceManager.setBoolean(context, it, true) }
            runBlocking { ComferRepository.saveWidgetPlacement(context, "widgets_center", "[]") }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                repeat(2) { iteration ->
                    if (iteration > 0) scenario.recreate()
                    val hint = context.getString(R.string.long_press_to_add_edit_widgets)
                    compose.waitUntil(30_000) {
                        compose.onAllNodesWithText(hint).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                    }
                    compose.onNodeWithText(hint).performTouchInput { longClick() }
                    compose.onNodeWithContentDescription(context.getString(R.string.add_widget))
                        .performTouchInput { click() }
                    compose.waitUntil(15_000) {
                        compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onAllNodesWithText(label)[0].assertIsDisplayed()
                    compose.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
                    compose.onNodeWithContentDescription(context.getString(R.string.home_workspace)).performClick()
                    compose.onNodeWithTag("workspace-module-search").assertIsDisplayed()
                    Espresso.pressBack()
                }
            }
        } finally {
            previous.forEach { (key, value) ->
                if (value == null) PreferenceManager.clear(context, key)
                else PreferenceManager.setBoolean(context, key, value)
            }
            runBlocking { ComferRepository.saveWidgetPlacement(context, "widgets_center", saved ?: "[]") }
        }
    }

    @Test fun failedColdAndWarmRefreshPreservePlacementAndResumeRecovers() {
        check(context.packageName.endsWith(".notificationtest"))
        val manager = AppWidgetManager.getInstance(context)
        val component = ComponentName(context.packageName, AnrFixtureWidgetProvider::class.java.name)
        val provider = manager.installedProviders.single { it.provider == component }
        val views = CopyOnWriteArrayList<AppWidgetHostView>()
        val deleted = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val host = object : AppWidgetHost(context, 22058) {
            override fun onCreateView(context: Context, id: Int, info: AppWidgetProviderInfo): AppWidgetHostView =
                AppWidgetHostView(context).also(views::add)

            override fun deleteAppWidgetId(appWidgetId: Int) {
                deleted += appWidgetId to (Looper.myLooper() == Looper.getMainLooper())
                super.deleteAppWidgetId(appWidgetId)
            }
        }
        val slot = "widget-refresh-regression"
        val original = runBlocking { ComferRepository.getWidgetPlacement(context, slot)?.widgetsJson }
        val mode = AtomicInteger(0)
        val calls = AtomicInteger()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val inventory = WidgetProviderInventory(listOf(provider)) { "Fixture" }
        shell("appwidget grantbind --package ${context.packageName} --user ${android.os.Process.myUserHandle().hashCode()}")
        val id = host.allocateAppWidgetId()
        try {
            assertTrue(manager.bindAppWidgetIdIfAllowed(id, component))
            val saved = Json.encodeToString(listOf(PersistableBoundWidget(
                id, component.packageName, component.className, 0, 0, 2, 2)))
            runBlocking { ComferRepository.saveWidgetPlacement(context, slot, saved) }
            ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
                fun mount() = scenario.onActivity { activity ->
                    activity.setContent {
                        ComferTheme {
                            WidgetHostScreen(Modifier.fillMaxSize(), manager, host, slot, 4, {}, {},
                                providerInventoryLoader = {
                                    calls.incrementAndGet()
                                    when (mode.get()) {
                                        0 -> null
                                        1 -> inventory
                                        2 -> WidgetProviderInventory(emptyList()) { it }
                                        else -> withContext(Dispatchers.IO) {
                                            blocked.countDown()
                                            check(release.await(15, TimeUnit.SECONDS))
                                            returned.countDown()
                                            WidgetProviderInventory(emptyList()) { it }
                                        }
                                    }
                                })
                        }
                    }
                }
                fun resume(next: Int) {
                    scenario.moveToState(Lifecycle.State.CREATED)
                    mode.set(next)
                    val before = calls.get()
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    compose.waitUntil(15_000) { calls.get() > before }
                    compose.waitForIdle()
                }
                fun assertPreserved() {
                    assertEquals(saved, runBlocking { ComferRepository.getWidgetPlacement(context, slot)!!.widgetsJson })
                    assertNotNull("Failed discovery must not release the widget ID", manager.getAppWidgetInfo(id))
                }
                mount()
                compose.waitUntil(15_000) { calls.get() > 0 }
                assertPreserved()
                resume(1)
                compose.waitUntil(15_000) { views.any { it.isShown } }
                assertPreserved()
                resume(0)
                assertPreserved()
                assertTrue(views.any { it.isShown })

                // A blocked obsolete request must not publish an empty inventory after recovery.
                resume(3)
                assertTrue(blocked.await(5, TimeUnit.SECONDS))
                resume(1)
                release.countDown()
                assertTrue(returned.await(5, TimeUnit.SECONDS))
                compose.waitForIdle()
                assertPreserved()

                val viewsBeforeRecreation = views.size
                mode.set(0)
                scenario.recreate()
                mount()
                compose.waitForIdle()
                assertPreserved()
                resume(1)
                compose.waitUntil(15_000) { views.any { it.isShown } }
                assertPreserved()
                assertEquals("A valid widget should reuse its retained view", viewsBeforeRecreation, views.size)

                // A successful empty service snapshot really does permit orphan cleanup.
                resume(2)
                compose.waitUntil(15_000) {
                    runBlocking { ComferRepository.getWidgetPlacement(context, slot)?.widgetsJson == "[]" }
                }
                compose.waitUntil(10_000) { manager.getAppWidgetInfo(id) == null }
                assertNull(manager.getAppWidgetInfo(id))
                assertEquals("Delete each orphan once, off Main", listOf(id to false), deleted.toList())
                compose.waitForIdle()
                compose.runOnIdle {
                    // Read ownership after disposal; do not rely on nondeterministic GC timing.
                    val cache = Class.forName("com.jeerovan.comfer.WidgetHostViewCache")
                        .getDeclaredField("views").apply { isAccessible = true }.get(null) as Map<*, *>
                    val retained = cache[host] as? Map<*, *>
                    assertFalse("Automatically removed widget view must not remain cached",
                        retained?.containsKey(id) == true)
                }
            }
        } finally {
            release.countDown()
            host.deleteHost()
            runBlocking { ComferRepository.saveWidgetPlacement(context, slot, original ?: "[]") }
        }
    }

    @Test fun previewLabelMemoryFailureRemainsSelectableInBothDirections() {
        val name = "example.widget.provider.with.a.long.package.name"
        val provider = AppWidgetProviderInfo().apply {
            this.provider = ComponentName(name, "$name.MemoryFixture")
        }
        val metadataFailures = AtomicInteger()
        val failingContext = object : ContextWrapper(context) {
            override fun getPackageManager(): PackageManager {
                // Compose also queries PackageManager on Main while constructing the grid.
                // Only fail the background image/label resource boundary under test.
                if (Looper.myLooper() != Looper.getMainLooper()) {
                    metadataFailures.incrementAndGet()
                    throw OutOfMemoryError("preview metadata")
                }
                return super.getPackageManager()
            }
        }
        val selected = AtomicInteger()
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                scenario.onActivity { activity ->
                    activity.setContent {
                        ComferTheme {
                            CompositionLocalProvider(
                                LocalLayoutDirection provides direction, LocalContext provides failingContext,
                            ) {
                                WidgetPickerFullScreen({}, { selected.incrementAndGet() },
                                    listOf(WidgetProviderGroup(name, name, listOf(provider))))
                            }
                        }
                    }
                }
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithText(".MemoryFixture").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(name).assertIsDisplayed()
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(name).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                    it(layouts)
                }
                assertFalse("The package fallback must not clip in $direction", layouts.single().hasVisualOverflow)
                compose.onNodeWithText(".MemoryFixture").assertIsDisplayed().performClick()
            }
            assertEquals(2, selected.get())
            assertTrue(metadataFailures.get() >= 2)
        }
    }
}
