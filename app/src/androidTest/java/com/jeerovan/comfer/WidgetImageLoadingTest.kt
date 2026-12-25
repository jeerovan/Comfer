package com.jeerovan.comfer

import android.appwidget.AppWidgetHostView
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RemoteViews
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.data.ComferRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@SdkSuppress(minSdkVersion = 26)
class WidgetImageLoadingTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val dir get() = File(context.cacheDir, "widget-image-test")

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun children(v: View): Sequence<View> = sequence {
        yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(children(v.getChildAt(i)))
    }

    private fun awaitFile(name: String) {
        val file = File(dir, name)
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (!file.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
        assertTrue("Provider never reached $name", file.exists())
    }

    @Test fun retryLoadsImageWithoutBlockingHomeAndLateReadCannotUndoUpdate() {
        val pkg = context.packageName
        check(pkg.endsWith(".notificationtest"))
        val manager = (context as ComferApp).widgetHostManager
        val host = manager.mainHost
        val widgets = manager.appWidgetManager
        val component = ComponentName(context, AnrFixtureWidgetProvider::class.java)
        val provider = component.flattenToShortString()
        val slot = "widgets_center"
        val original = runBlocking { ComferRepository.getWidgetPlacement(context, slot)?.widgetsJson }
        val prefs = (HomeGuideStep.entries.map { it.preferenceKey } +
            listOf(PreferenceManager.FEEDBACK_DIALOG, PreferenceManager.CUSTOM_WIDGETS)).associateWith {
            if (PreferenceManager.hasKey(context, it)) PreferenceManager.getBoolean(context, it, false) else null
        }
        val user = android.os.Process.myUserHandle().hashCode()
        val grants = shell("dumpsys appwidget").substringAfter("Grants:", "")
        val granted = grants.lineSequence().any { it.trim().substringAfter("] ") == "user=$user package=$pkg" }
        val layout = context.resources.getIdentifier("widget_image_fixture", "layout", pkg)
        fun remote(path: String) = RemoteViews(pkg, layout).apply {
            setImageViewUri(android.R.id.icon, Uri.parse("content://$pkg.widgetimage/$path"))
        }
        val id = host.allocateAppWidgetId()
        try {
            if (!granted) shell("appwidget grantbind --package $pkg --user $user")
            assertTrue(widgets.bindAppWidgetIdIfAllowed(id, component))
            val placement = Json.encodeToString(listOf(PersistableBoundWidget(
                id, component.packageName, component.className, 0, 0, 3, 3)))
            runBlocking { ComferRepository.saveWidgetPlacement(context, slot, placement) }
            prefs.keys.forEach { PreferenceManager.setBoolean(context, it, true) }
            dir.deleteRecursively()
            check(dir.mkdirs())
            val image = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
            image.eraseColor(Color.BLUE)
            File(dir, "image.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            repeat(2) { WidgetInflationGuard.recordDuration(context, provider, WidgetInflationGuard.SLOW_THRESHOLD_MS) }
            widgets.updateAppWidget(id, remote("first"))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun pixel(): Int? {
                    var color: Int? = null
                    scenario.onActivity { activity ->
                        val view = children(activity.window.decorView).filterIsInstance<AppWidgetHostView>()
                            .firstOrNull { it.appWidgetId == id && it.isShown }
                        val icon = view?.findViewById<ImageView>(android.R.id.icon)
                        if (icon != null && icon.isShown && icon.width > 0 && icon.height > 0) {
                            val bitmap = (icon.drawable as? BitmapDrawable)?.bitmap ?: return@onActivity
                            val readable = if (bitmap.config == Bitmap.Config.HARDWARE)
                                bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
                            color = readable.getPixel(0, 0)
                        }
                    }
                    return color
                }
                var retry = ""
                scenario.onActivity { retry = it.getString(R.string.ui_retry_slow_widget) }
                compose.waitUntil(25_000) {
                    compose.onAllNodes(androidx.compose.ui.test.hasText(retry)).fetchSemanticsNodes().isNotEmpty()
                }
                assertNull(pixel())
                val hold = File(dir, "hold-acquire")
                check(hold.createNewFile())
                // Observe Main independently. Never wait for the provider on the UI test thread.
                val probe = FutureTask {
                    try {
                        awaitFile("entered-acquire")
                        val main = Looper.getMainLooper()
                        val frames = main.thread.stackTrace.take(15).joinToString { it.methodName }
                        val handled = CountDownLatch(1)
                        Handler(main).post { handled.countDown() }
                        assertTrue("Home was blocked during provider acquisition: $frames",
                            handled.await(1, TimeUnit.SECONDS))
                    } finally { hold.delete() }
                }
                Thread(probe, "widget-main-observer").start()
                compose.onNodeWithText(retry).performClick()
                // WidgetInstance explicitly yields one frame before host.createView.
                compose.waitUntil(20_000) { probe.isDone }
                probe.get()
                assertFalse(File(dir, "expired-acquire").exists())
                compose.waitUntil(15_000) { pixel() == Color.BLUE }
                assertFalse(WidgetInflationGuard.isQuarantined(context, provider))

                val read = File(dir, "hold-read")
                check(read.createNewFile())
                widgets.updateAppWidget(id, remote("late"))
                awaitFile("entered-read")
                image.eraseColor(Color.GREEN)
                widgets.updateAppWidget(id, RemoteViews(pkg, layout).apply {
                    setImageViewBitmap(android.R.id.icon, image)
                })
                try {
                    compose.waitUntil(2_000) { pixel() == Color.GREEN }
                } finally { read.delete() }
                awaitFile("served-late")
                assertFalse(File(dir, "expired-read").exists())
                // Let the stale result reach the UI queue before checking again.
                val until = SystemClock.elapsedRealtime() + 500
                do {
                    assertEquals(Color.GREEN, pixel())
                    SystemClock.sleep(25)
                } while (SystemClock.elapsedRealtime() < until)
                // Reattach the same binding and confirm the latest provider state survives.
                scenario.recreate()
                compose.waitUntil(20_000) { pixel() == Color.GREEN }
                assertEquals(placement, runBlocking { ComferRepository.getWidgetPlacement(context, slot)!!.widgetsJson })
                assertNotNull(widgets.getAppWidgetInfo(id))
            }
        } finally {
            dir.deleteRecursively()
            WidgetInflationGuard.clear(context, provider)
            host.deleteAppWidgetId(id)
            runBlocking { ComferRepository.saveWidgetPlacement(context, slot, original ?: "[]") }
            prefs.forEach { (key, value) ->
                if (value == null) PreferenceManager.clear(context, key)
                else PreferenceManager.setBoolean(context, key, value)
            }
            if (!granted) shell("appwidget revokebind --package $pkg --user $user")
        }
    }
}
