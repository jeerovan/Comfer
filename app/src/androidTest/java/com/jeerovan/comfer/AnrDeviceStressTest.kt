package com.jeerovan.comfer

import android.appwidget.AppWidgetHostView
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** No production data, OEM provider, network fixture, or additional APK required. */
class AnrDeviceStressTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun isolated() {
        check(context.packageName == "com.jeerovan.comfer.notificationtest")
    }

    @Test(timeout = 240_000)
    fun launcherRecreationAndResumeRemainResponsiveInEnglishAndArabic() {
        isolated()
        await("startup ready") { StartupCoordinator.isReady }
        val keys = HomeGuideStep.entries.map { it.preferenceKey } + PreferenceManager.FEEDBACK_DIALOG
        val previous = keys.associateWith { PreferenceManager.getString(context, it, null) }
        val oldLocale = applicationLocaleTags()
        try {
            keys.forEach { PreferenceManager.setBoolean(context, it, true) }
            for (tag in listOf("en", "ar")) {
                changeLanguage(tag)
                MainThreadProbe("launcher-$tag").use { probe ->
                    repeat(6) { iteration ->
                        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                            fun verifyWindow() {
                                await("launcher window $tag/$iteration") {
                                    var ready = false
                                    scenario.onActivity { activity ->
                                        ready = activity.hasWindowFocus() &&
                                            activity.resources.configuration.locales[0].language == tag &&
                                            activity.resources.configuration.layoutDirection ==
                                            (if (tag == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR) &&
                                            activity.window.decorView.width > 0
                                    }
                                    ready
                                }
                            }
                            verifyWindow()
                            scenario.moveToState(Lifecycle.State.CREATED)
                            scenario.moveToState(Lifecycle.State.RESUMED)
                            verifyWindow()
                            scenario.recreate()
                            verifyWindow()
                        }
                    }
                    probe.assertResponsive()
                }
            }
        } finally {
            previous.forEach { (key, value) -> PreferenceManager.setString(context, key, value) }
            changeLanguage(oldLocale)
        }
    }

    @Test(timeout = 90_000)
    fun slowWallpaperPowerCheckAllowsHomeToResumeWithItsSavedImage() {
        isolated()
        await("startup ready before setting the fixture wallpaper") { StartupCoordinator.isReady }
        val keys = HomeGuideStep.entries.map { it.preferenceKey } + PreferenceManager.FEEDBACK_DIALOG
        val photoSettings = listOf(PreferenceManager.MONOCHROME, PreferenceManager.BATTERY_SAVER_MODE,
            PreferenceManager.AUTO_WALLPAPER, PreferenceManager.PREF_BACKGROUND_IMAGE)
        val saved = (keys + photoSettings).associateWith { PreferenceManager.getString(context, it, null) }
        val image = java.io.File.createTempFile("home-stop", ".png", context.cacheDir)
        val release = CountDownLatch(1)
        try {
            val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            image.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            keys.forEach { PreferenceManager.setBoolean(context, it, true) }
            PreferenceManager.setMonochrome(context, false)
            PreferenceManager.setBatterySaver(context, false)
            PreferenceManager.setAutoWallpapers(context, false)
            val path = image.absolutePath
            PreferenceManager.setBackgroundImagePath(context, path)
            assertEquals("Local photo is the effective saved wallpaper", path, PreferenceManager.getBackgroundImagePath(context))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: MainViewModel
                scenario.onActivity { model = ViewModelProvider(it)[MainViewModel::class.java] }
                await("saved wallpaper loaded") { model.uiState.value.imagePath == path }
                scenario.moveToState(Lifecycle.State.CREATED)
                await("interactive stop releases the in-memory path") { model.uiState.value.imagePath == null }

                val entered = CountDownLatch(1)
                val onMain = AtomicBoolean(true)
                lateinit var pending: Job
                instrumentation.runOnMainSync {
                    pending = model.unloadWallpaperIfInteractive {
                        onMain.set(Looper.myLooper() == Looper.getMainLooper())
                        entered.countDown()
                        if (!onMain.get()) check(release.await(20, TimeUnit.SECONDS))
                        true
                    }
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertFalse("Wallpaper power query blocked the main thread", onMain.get())
                scenario.moveToState(Lifecycle.State.RESUMED)
                await("Home restores the saved wallpaper while power service is busy") { model.uiState.value.imagePath == path }
                release.countDown()
                runBlocking { pending.join() }
                assertEquals("Late stop response cleared the resumed wallpaper", path, model.uiState.value.imagePath)
                for (readPower in listOf<() -> Boolean>({ false }, { throw IllegalStateException("service unavailable") })) {
                    instrumentation.runOnMainSync { pending = model.unloadWallpaperIfInteractive(readPower) }
                    runBlocking { pending.join() }
                    assertEquals("An off or unavailable display must retain the path", path, model.uiState.value.imagePath)
                }
                scenario.recreate()
                scenario.onActivity { model = ViewModelProvider(it)[MainViewModel::class.java] }
                await("wallpaper available after recreation") { model.uiState.value.imagePath == path }
                assertEquals(path, PreferenceManager.getBackgroundImagePath(context))
            }
        } finally {
            release.countDown()
            saved.forEach { (key, value) -> PreferenceManager.setString(context, key, value) }
            image.delete()
        }
    }

    private fun applicationLocaleTags(): String = if (Build.VERSION.SDK_INT >= 33) {
        context.getSystemService(android.app.LocaleManager::class.java).applicationLocales.toLanguageTags()
    } else AppCompatDelegate.getApplicationLocales().toLanguageTags()

    private fun changeLanguage(tag: String) {
        // On API 33+, AppCompat needs a live delegate to find LocaleManager. Calling
        // its setter between closed scenarios silently does nothing. Exercise the
        // actual picker trampoline, then verify the system's per-app locale state.
        context.startActivity(Intent(context, LanguageUpdateActivity::class.java)
            .putExtra(LanguageUpdateActivity.EXTRA_LOCALE_TAG, tag)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("language trampoline applies '$tag'") { applicationLocaleTags() == tag }
    }

    @Test(timeout = 240_000)
    fun realWidgetServiceAppliesPendingUpdatesAcrossStopStartBursts() {
        isolated()
        val manager = WidgetHostManager(context)
        val hostIds = listOf(20101, 20102, 20103)
        instrumentation.runOnMainSync { manager.initHosts(hostIds[0], hostIds[1], hostIds[2]) }
        val hosts = listOf(manager.mainHost, manager.leftHost, manager.rightHost)
        val ids = mutableListOf<Int>()
        val views = mutableListOf<AppWidgetHostView>()
        val provider = ComponentName(context.packageName, "com.jeerovan.comfer.AnrFixtureWidgetProvider")
        val user = android.os.Process.myUserHandle().hashCode()
        shell("appwidget grantbind --package ${context.packageName} --user $user")
        try {
            hosts.forEach { host ->
                val id = host.allocateAppWidgetId().also(ids::add)
                assertTrue("Fixture widget binding must succeed (not silently skipped)",
                    manager.appWidgetManager.bindAppWidgetIdIfAllowed(id, provider))
            }
            ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
                lateinit var container: LinearLayout
                scenario.onActivity { activity ->
                    container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    activity.setContentView(container)
                    manager.startListening()
                }
                instrumentation.waitForIdleSync()
                fun listeningHosts(removedHostId: Int? = null): Set<Int> {
                    val dump = shell("dumpsys appwidget").substringAfter("Hosts:").substringBefore("Grants:")
                    // All three allocated IDs have service records, even before a view exists.
                    return hostIds.filter { hostId ->
                        val marker = "hostId:$hostId, pkg:${context.packageName}}"
                        if (hostId == removedHostId && marker !in dump) return@filter false
                        assertTrue("Missing fixture host $hostId", dump.contains(marker))
                        val callbacks = dump.substringAfter(marker).trimStart().lineSequence().first()
                        assertTrue("Missing callbacks field for $hostId", callbacks.startsWith("callbacks="))
                        callbacks != "callbacks=null"
                    }.toSet()
                }
                assertEquals("Home registered widget hosts before any view existed", emptySet<Int>(), listeningHosts())
                hosts.zip(ids).forEachIndexed { index, (host, id) ->
                    val createWhileStopped = index == hosts.lastIndex
                    if (createWhileStopped) {
                        scenario.onActivity { manager.stopListening() }
                        await("widget service detached before creating the last view") { listeningHosts().isEmpty() }
                    }
                    scenario.onActivity { activity ->
                        val view = host.createView(activity, id, manager.appWidgetManager.getAppWidgetInfo(id))
                        views += view
                        container.addView(view, LinearLayout.LayoutParams(-1, 160))
                    }
                    if (createWhileStopped) {
                        instrumentation.waitForIdleSync()
                        assertTrue("Creating a view while stopped registered a listener", listeningHosts().isEmpty())
                        scenario.onActivity { manager.startListening() }
                    }
                    await("only hosts with a view listen after bind $index") {
                        listeningHosts() == hostIds.take(index + 1).toSet()
                    }
                }
                MainThreadProbe("real-widget-service").use { probe ->
                    repeat(30) { iteration ->
                        instrumentation.runOnMainSync { manager.stopListening() }
                        ids.forEach { id ->
                            val updates = RemoteViews("android", android.R.layout.simple_list_item_1)
                            updates.setTextViewText(android.R.id.text1, "widget-$id-update-$iteration")
                            manager.appWidgetManager.updateAppWidget(id, updates)
                        }
                        instrumentation.runOnMainSync {
                            // Stress conflation while retaining a final request to listen.
                            repeat(20) { manager.startListening(); manager.stopListening() }
                            manager.startListening()
                        }
                        await("all three widget hosts render update $iteration") {
                            var applied = false
                            scenario.onActivity {
                                applied = views.zip(ids).all { (view, id) ->
                                    view.findViewById<TextView>(android.R.id.text1)?.text?.toString() ==
                                        "widget-$id-update-$iteration" && view.isShown
                                }
                            }
                            applied
                        }
                    }
                    probe.assertResponsive()
                }

                // A second ID on the same host must survive both a cancelled bind
                // and removal of its sibling. Other panes remain independent.
                val main = hosts.first()
                val survivor = main.allocateAppWidgetId()
                assertTrue(manager.appWidgetManager.bindAppWidgetIdIfAllowed(survivor, provider))
                lateinit var survivorView: AppWidgetHostView
                scenario.onActivity { activity ->
                    survivorView = main.createView(activity, survivor, manager.appWidgetManager.getAppWidgetInfo(survivor))
                    container.addView(survivorView, 0, LinearLayout.LayoutParams(-1, 160))
                }
                main.deleteAppWidgetId(main.allocateAppWidgetId())
                main.deleteAppWidgetId(ids.first())
                scenario.onActivity { manager.stopListening() }
                await("all surviving providers stop") { listeningHosts().isEmpty() }
                val update = RemoteViews("android", android.R.layout.simple_list_item_1)
                update.setTextViewText(android.R.id.text1, "Second widget survived")
                manager.appWidgetManager.updateAppWidget(survivor, update)
                scenario.onActivity { manager.startListening() }
                await("surviving ID receives the pending update") {
                    var received = false
                    scenario.onActivity { received = survivorView.findViewById<TextView>(android.R.id.text1)?.text == "Second widget survived" }
                    received && listeningHosts() == hostIds.toSet()
                }
                main.deleteAppWidgetId(survivor)
                await("only the populated side panes remain registered") {
                    listeningHosts(removedHostId = hostIds.first()) == hostIds.drop(1).toSet()
                }
            }
        } finally {
            instrumentation.runOnMainSync { manager.cleanup() }
            hosts.forEach { it.stopListening(); it.deleteHost() }
            shell("appwidget revokebind --package ${context.packageName} --user $user")
        }
    }

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        do {
            if (condition()) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("Timed out: $label")
    }

    /** A responsiveness signal, not proof that Android classified an actual ANR. */
    private class MainThreadProbe(private val label: String) : AutoCloseable {
        private val running = AtomicBoolean(true)
        private val longest = AtomicLong()
        private val handler = Handler(Looper.getMainLooper())
        private val worker = Thread({
            while (running.get()) {
                val completed = CountDownLatch(1)
                val start = SystemClock.elapsedRealtime()
                val ping = Runnable { completed.countDown() }
                handler.post(ping)
                while (running.get() && !completed.await(1, TimeUnit.SECONDS)) {
                    val elapsed = SystemClock.elapsedRealtime() - start
                    longest.accumulateAndGet(elapsed, ::maxOf)
                    Log.w(TAG, "$label main unresponsive ${elapsed}ms\n" +
                        Looper.getMainLooper().thread.stackTrace.joinToString("\n"))
                }
                longest.accumulateAndGet(SystemClock.elapsedRealtime() - start, ::maxOf)
                handler.removeCallbacks(ping)
                if (running.get()) SystemClock.sleep(100)
            }
        }, "anr-test-main-probe").apply { isDaemon = true; start() }

        fun assertResponsive() {
            Log.i(TAG, "$label maxMainDispatchMs=${longest.get()}")
            assertTrue("$label blocked main >= 5 seconds; inspect AnrDeviceStress logcat",
                longest.get() < 5_000)
        }

        override fun close() { running.set(false); worker.join(2_000) }
        companion object { private const val TAG = "AnrDeviceStress" }
    }
}
