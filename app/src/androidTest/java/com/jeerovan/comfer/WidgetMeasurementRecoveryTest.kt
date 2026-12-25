package com.jeerovan.comfer

import android.appwidget.AppWidgetHostView
import android.content.ComponentName
import android.content.Context
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import com.hihonor.gallery.app.widgetWonderful.WidgetWonderfulPhotoView
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WidgetMeasurementRecoveryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    // A broken provider adapter, not a synthetic exception: Android's real recycler
    // indexes beyond its declared view-type count while measuring wrap-content rows.
    private fun brokenAdapter() = object : BaseAdapter() {
        override fun getCount() = 3
        override fun getItem(position: Int) = position
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = 2
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            TextView(parent.context).apply { text = "Provider row $position"; minHeight = 40 }
    }

    private fun measure(view: View) {
        view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 400, 300)
    }

    @Test fun productionHostsContainRecyclerFailureAndAcceptHealthyUpdates() {
        check(context.packageName.endsWith(".notificationtest"))
        val manager = (context as ComferApp).widgetHostManager
        val component = ComponentName(context, AnrFixtureWidgetProvider::class.java)
        val provider = manager.appWidgetManager.installedProviders.single { it.provider == component }
        shell("appwidget grantbind --package ${context.packageName} --user ${android.os.Process.myUserHandle().hashCode()}")
        val fixtureLayout = context.resources.getIdentifier("widget_recycler_fixture", "layout", context.packageName)
        assertNotEquals(0, fixtureLayout)
        for (host in listOf(manager.mainHost, manager.leftHost, manager.rightHost)) {
            val id = host.allocateAppWidgetId()
            try {
                assertTrue(manager.appWidgetManager.bindAppWidgetIdIfAllowed(id, component))
                lateinit var view: AppWidgetHostView
                instrumentation.runOnMainSync { view = host.createView(context, id, provider) }
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    instrumentation.runOnMainSync {
                        view.layoutDirection = direction
                        view.updateAppWidget(RemoteViews(context.packageName, fixtureLayout))
                    }
                    // Preparation can be asynchronous. The fallback during measure must still
                    // be immediate, even while the host accepts asynchronous provider updates.
                    compose.waitUntil(10_000) {
                        var ready = false
                        instrumentation.runOnMainSync { ready = view.findViewById<ListView>(android.R.id.list) != null }
                        ready
                    }
                    instrumentation.runOnMainSync {
                        view.findViewById<ListView>(android.R.id.list).adapter = brokenAdapter()
                        measure(view)
                        assertNull("Broken collection must be replaced", view.findViewById<View>(android.R.id.list))
                        assertEquals(id, view.appWidgetId)
                        assertEquals(400, view.measuredWidth)
                        assertEquals(300, view.measuredHeight)
                        val error = view.getChildAt(0) as TextView
                        assertTrue("Fallback must explain failure", error.text.isNotBlank())
                        assertTrue(error.width > 0 && error.height > 0)
                        // A provider update must recover the same bound host view without re-adding it.
                        view.updateAppWidget(RemoteViews(context.packageName, android.R.layout.simple_list_item_1).apply {
                            setTextViewText(android.R.id.text1, "Recovered widget")
                        })
                    }
                    compose.waitUntil(10_000) {
                        var ready = false
                        instrumentation.runOnMainSync { ready = view.findViewById<TextView>(android.R.id.text1) != null }
                        ready
                    }
                    instrumentation.runOnMainSync {
                        measure(view)
                        assertEquals("Recovered widget", view.findViewById<TextView>(android.R.id.text1).text.toString())
                    }
                }
                assertNotNull(manager.appWidgetManager.getAppWidgetInfo(id))
            } finally { host.deleteAppWidgetId(id) }
        }
    }

    @Test fun unsafePhotoRootNeverAttachesAndHealthyReplacementRecovers() {
        check(context.packageName.endsWith(".notificationtest"))
        val manager = (context as ComferApp).widgetHostManager
        val component = ComponentName(context, AnrFixtureWidgetProvider::class.java)
        val provider = manager.appWidgetManager.installedProviders.single { it.provider == component }
        assertFalse(WidgetInflationGuard.isKnownUnsafe(component.flattenToShortString()))
        val layout = context.resources.getIdentifier("widget_photo_attach_fixture", "layout", context.packageName)
        assertNotEquals(0, layout)
        shell("appwidget grantbind --package ${context.packageName} --user ${android.os.Process.myUserHandle().hashCode()}")
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            for (host in listOf(manager.mainHost, manager.leftHost, manager.rightHost)) {
                val id = host.allocateAppWidgetId()
                try {
                    assertTrue(manager.appWidgetManager.bindAppWidgetIdIfAllowed(id, component))
                    lateinit var view: AppWidgetHostView
                    scenario.onActivity { view = host.createView(it, id, provider) }
                    fun awaitChild(check: (View) -> Boolean) {
                        compose.waitUntil(10_000) {
                            var ready = false
                            scenario.onActivity { ready = view.childCount == 1 && check(view.getChildAt(0)) }
                            ready
                        }
                    }
                    for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                        val initial = WidgetWonderfulPhotoView.inflated.get()
                        val attached = WidgetWonderfulPhotoView.attached.get()
                        scenario.onActivity {
                            view.layoutDirection = direction
                            view.updateAppWidget(RemoteViews(context.packageName, layout))
                        }
                        awaitChild { child ->
                            WidgetWonderfulPhotoView.inflated.get() > initial &&
                                (child is WidgetWonderfulPhotoView || child is TextView && child.id != android.R.id.text1)
                        }
                        // First attach a preloaded root, then deliver another while already visible.
                        scenario.onActivity { if (!view.isAttachedToWindow) it.setContentView(view) }
                        scenario.onActivity {
                            assertTrue(view.isAttachedToWindow)
                            assertEquals("Unsafe photo root reached window attachment",
                                attached, WidgetWonderfulPhotoView.attached.get())
                            val error = view.getChildAt(0) as TextView
                            assertTrue(error.text.isNotBlank() && error.isShown)
                            view.updateAppWidget(RemoteViews(context.packageName, android.R.layout.simple_list_item_1).apply {
                                setTextViewText(android.R.id.text1, "Healthy photo replacement")
                            })
                        }
                        awaitChild { it is TextView && it.text == "Healthy photo replacement" && it.isShown }
                        assertEquals(id, view.appWidgetId)
                        assertEquals(component, manager.appWidgetManager.getAppWidgetInfo(id)?.provider)
                    }
                    // Exercise the framework's add-before-remove order with two distinct
                    // photo roots (same-layout RemoteViews normally reuses the old root).
                    scenario.onActivity { activity ->
                        val healthy = view.getChildAt(0)
                        val first = activity.layoutInflater.inflate(layout, view, false)
                        val second = activity.layoutInflater.inflate(layout, view, false)
                        view.addView(first)
                        view.addView(second)
                        val newest = view.getChildAt(2)
                        view.removeView(first)
                        assertTrue(newest is TextView)
                        assertSame(newest, view.getChildAt(1))
                        view.removeView(second)
                        assertEquals(1, view.childCount)
                        assertSame(healthy, view.getChildAt(0))
                    }
                } finally { host.deleteAppWidgetId(id) }
            }
        }
    }

    @Test fun unrelatedMeasurementFailureIsNotSuppressed() {
        val manager = (context as ComferApp).widgetHostManager
        val provider = manager.appWidgetManager.installedProviders.single {
            it.provider == ComponentName(context, AnrFixtureWidgetProvider::class.java)
        }
        // Even an unbound view counts towards listener eligibility. Release it like a real ID.
        val host = manager.mainHost
        val id = host.allocateAppWidgetId()
        try {
            instrumentation.runOnMainSync {
                val view = host.createView(context, id, provider)
                val expected = ArrayIndexOutOfBoundsException("unrelated local measurement defect")
                view.addView(object : View(context) {
                    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) { throw expected }
                })
                try {
                    measure(view)
                    fail("An unrelated exception must propagate")
                } catch (actual: ArrayIndexOutOfBoundsException) { assertSame(expected, actual) }
            }
        } finally {
            host.deleteAppWidgetId(id)
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    @Test fun normalHomeRetainsPlacementAndRecoversOnProviderUpdateAndRecreation() {
        check(context.packageName.endsWith(".notificationtest"))
        val manager = (context as ComferApp).widgetHostManager
        val host = manager.mainHost
        val component = ComponentName(context, AnrFixtureWidgetProvider::class.java)
        shell("appwidget grantbind --package ${context.packageName} --user ${android.os.Process.myUserHandle().hashCode()}")
        val id = host.allocateAppWidgetId()
        val slot = "widgets_center"
        val original = runBlocking { ComferRepository.getWidgetPlacement(context, slot)?.widgetsJson }
        val keys = HomeGuideStep.entries.map { it.preferenceKey } +
            listOf(PreferenceManager.FEEDBACK_DIALOG, PreferenceManager.CUSTOM_WIDGETS)
        val preferences = keys.associateWith {
            if (PreferenceManager.hasKey(context, it)) PreferenceManager.getBoolean(context, it, false) else null
        }
        try {
            assertTrue(manager.appWidgetManager.bindAppWidgetIdIfAllowed(id, component))
            val placement = Json.encodeToString(listOf(PersistableBoundWidget(
                id, component.packageName, component.className, 0, 0, 3, 3)))
            runBlocking { ComferRepository.saveWidgetPlacement(context, slot, placement) }
            keys.forEach { PreferenceManager.setBoolean(context, it, true) }
            val fixture = context.resources.getIdentifier("widget_recycler_fixture", "layout", context.packageName)
            manager.appWidgetManager.updateAppWidget(id, RemoteViews(context.packageName, fixture))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var view: AppWidgetHostView? = null
                fun findHost() = scenario.onActivity { activity ->
                    view = descendants(activity.window.decorView).filterIsInstance<AppWidgetHostView>()
                        .firstOrNull { it.appWidgetId == id && it.isShown }
                }
                compose.waitUntil(30_000) {
                    findHost()
                    var found = false
                    scenario.onActivity { found = view?.findViewById<ListView>(android.R.id.list) != null }
                    found
                }
                // Home started before the saved widget was inflated. Verify live delivery
                // through Android without another onStart or a direct update to the view.
                manager.appWidgetManager.updateAppWidget(id, RemoteViews(context.packageName, fixture).apply {
                    setContentDescription(android.R.id.list, "Updated on first Home")
                })
                compose.waitUntil(15_000) {
                    var updated = false
                    scenario.onActivity {
                        updated = view?.findViewById<ListView>(android.R.id.list)?.contentDescription == "Updated on first Home"
                    }
                    updated
                }
                scenario.onActivity {
                    view!!.findViewById<ListView>(android.R.id.list).adapter = brokenAdapter()
                    // Normal attached-view traversal supplies measure/layout, not the test.
                }
                compose.waitUntil(15_000) {
                    var fallback = false
                    scenario.onActivity {
                        fallback = view!!.findViewById<ListView>(android.R.id.list) == null &&
                            (view!!.getChildAt(0) as? TextView)?.text?.isNotBlank() == true
                    }
                    fallback
                }
                assertEquals(placement, runBlocking { ComferRepository.getWidgetPlacement(context, slot)!!.widgetsJson })
                assertNotNull(manager.appWidgetManager.getAppWidgetInfo(id))
                // A live provider delivery must replace the recycler fallback with a new
                // photo fallback without attaching the failing root or losing the binding.
                val photoLayout = context.resources.getIdentifier("widget_photo_attach_fixture", "layout", context.packageName)
                assertNotEquals(0, photoLayout)
                val inflated = WidgetWonderfulPhotoView.inflated.get()
                val attached = WidgetWonderfulPhotoView.attached.get()
                lateinit var previous: View
                scenario.onActivity { previous = view!!.getChildAt(0) }
                manager.appWidgetManager.updateAppWidget(id, RemoteViews(context.packageName, photoLayout))
                compose.waitUntil(15_000) {
                    var replaced = false
                    scenario.onActivity {
                        val child = view!!.getChildAt(0)
                        replaced = WidgetWonderfulPhotoView.inflated.get() > inflated &&
                            view!!.childCount == 1 && child !== previous &&
                            child is TextView && child.text.isNotBlank() && child.isShown
                    }
                    replaced
                }
                assertEquals(attached, WidgetWonderfulPhotoView.attached.get())
                assertEquals(placement, runBlocking { ComferRepository.getWidgetPlacement(context, slot)!!.widgetsJson })
                compose.onNodeWithContentDescription(context.getString(R.string.home_workspace)).performClick()
                compose.onNodeWithTag("workspace-module-search").assertIsDisplayed()
                Espresso.pressBack()

                // Queue a real provider update while stopped. Default onStart/host
                // registration must deliver it; no direct updateAppWidget on the view.
                scenario.moveToState(Lifecycle.State.CREATED)
                manager.appWidgetManager.updateAppWidget(id,
                    RemoteViews(context.packageName, android.R.layout.simple_list_item_1).apply {
                        setTextViewText(android.R.id.text1, "Recovered after resume")
                    })
                scenario.moveToState(Lifecycle.State.RESUMED)
                fun awaitRecovered() = compose.waitUntil(30_000) {
                    findHost()
                    var recovered = false
                    scenario.onActivity {
                        recovered = view?.findViewById<TextView>(android.R.id.text1)?.text?.toString() == "Recovered after resume"
                    }
                    recovered
                }
                awaitRecovered()
                scenario.recreate()
                awaitRecovered()
                assertEquals(placement, runBlocking { ComferRepository.getWidgetPlacement(context, slot)!!.widgetsJson })
                assertNotNull(manager.appWidgetManager.getAppWidgetInfo(id))
            }
        } finally {
            host.deleteAppWidgetId(id)
            runBlocking { ComferRepository.saveWidgetPlacement(context, slot, original ?: "[]") }
            preferences.forEach { (key, value) ->
                if (value == null) PreferenceManager.clear(context, key)
                else PreferenceManager.setBoolean(context, key, value)
            }
        }
    }
}
