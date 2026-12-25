package com.jeerovan.comfer.spatial

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.jeerovan.comfer.*
import com.jeerovan.comfer.ui.theme.ComferTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class HomeWallpaperSubscriptionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun dateUsesWallpaperInkOnlyOnceTheFirstPhotoIsVisible() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ComferApp>()
        check(app.packageName.endsWith(".notificationtest"))
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        WallpaperWorkCoordinator.runExclusive {
            val photo = File.createTempFile("comfer_", ".jpg", app.cacheDir)
            val keys = with(PreferenceManager) {
                listOf(AUTO_WALLPAPER, BATTERY_SAVER_MODE, MONOCHROME, PREF_BACKGROUND_IMAGE,
                    CUSTOM_WIDGETS, WALLPAPER_TEXT_FG, WALLPAPER_WIDGET_BACKDROP,
                    "show_themed_text", "widget_glass_effect")
            }
            val previous = keys.associateWith { PreferenceManager.getString(app, it, null) }
            try {
                val bitmap = Bitmap.createBitmap(64, 128, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.BLUE)
                photo.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
                bitmap.recycle()
                with(PreferenceManager) {
                    setBatterySaver(app, false)
                    setMonochrome(app, false)
                    setAutoWallpapers(app, true)
                    clear(app, PREF_BACKGROUND_IMAGE)
                    setBoolean(app, CUSTOM_WIDGETS, false)
                    setBoolean(app, "show_themed_text", true)
                    setBoolean(app, "widget_glass_effect", false)
                    setInt(app, WALLPAPER_TEXT_FG, Color.MAGENTA)
                    setInt(app, WALLPAPER_WIDGET_BACKDROP, Color.BLACK)
                }
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    compose.waitUntil(20_000) {
                        compose.onAllNodesWithTag("quick-widget-date").fetchSemanticsNodes().isNotEmpty()
                    }
                    fun magentaPixels(): Int {
                        val date = compose.onNodeWithTag("quick-widget-date").captureToImage().asAndroidBitmap()
                        val pixels = IntArray(date.width * date.height)
                        date.getPixels(pixels, 0, date.width, 0, 0, date.width, date.height)
                        return pixels.count { Color.red(it) > 200 && Color.blue(it) > 200 && Color.green(it) < 60 }
                    }
                    assertEquals("Palette appeared on the date before any photo", 0, magentaPixels())
                    PreferenceManager.setBackgroundImagePath(app, photo.path)
                    scenario.onActivity { ViewModelProvider(it)[MainViewModel::class.java].reloadImagePath() }
                    compose.waitUntil(10_000) {
                        val screen = compose.onRoot().captureToImage().asAndroidBitmap()
                        val center = screen.getPixel(screen.width / 2, screen.height / 2)
                        Color.blue(center) > 220 && Color.red(center) < 30 && Color.green(center) < 30
                    }
                    assertTrue("Date must use its palette with the visible photo", magentaPixels() > 20)
                }
            } finally {
                previous.forEach { (key, value) -> PreferenceManager.setString(app, key, value) }
                photo.delete()
            }
        }
    }

    @Test fun homeSharesOneSpatialListenerAndReleasesItWhenAutoWallpapersStop() {
        val app = ApplicationProvider.getApplicationContext<ComferApp>()
        check(app.packageName.endsWith(".notificationtest"))
        runBlocking { withTimeout(20_000) { StartupCoordinator.awaitReady() } }
        val active = AtomicInteger()
        val registrations = AtomicInteger()
        val delegate = spatialPreferences(app)
        val counted = object : SharedPreferences by delegate {
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
                delegate.registerOnSharedPreferenceChangeListener(listener)
                registrations.incrementAndGet()
                active.incrementAndGet()
            }

            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
                delegate.unregisterOnSharedPreferenceChangeListener(listener)
                active.decrementAndGet()
            }
        }
        val observed = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == "spatial_wallpapers") counted else super.getSharedPreferences(name, mode)
        }
        val keys = listOf(PreferenceManager.AUTO_WALLPAPER, PreferenceManager.BATTERY_SAVER_MODE)
        val previous = keys.associateWith { PreferenceManager.getString(app, it, null) }
        try {
            PreferenceManager.setBatterySaver(app, false)
            PreferenceManager.setAutoWallpapers(app, false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var settings: SettingsViewModel
                scenario.onActivity { activity ->
                    val models = ViewModelProvider(activity)
                    settings = models[SettingsViewModel::class.java]
                    val context = object : ContextWrapper(activity) {
                        // Route only this preference lookup through the counter. Other Home
                        // components need their real ComferApp, widget hosts and services.
                        override fun getApplicationContext(): Context =
                            if (Thread.currentThread().stackTrace.any { it.methodName == "rememberLocalWallpaperChoice" })
                                observed else app
                    }
                    activity.setContent {
                        CompositionLocalProvider(LocalContext provides context) {
                            ComferTheme {
                                LauncherScreen(models[AppInfoViewModel::class.java], settings,
                                    models[MainViewModel::class.java], models[ContactsViewModel::class.java],
                                    app.widgetHostManager)
                            }
                        }
                    }
                }
                compose.waitUntil(20_000) {
                    compose.onAllNodesWithTag("home-gesture-surface").fetchSemanticsNodes().isNotEmpty()
                }
                // The orbit requests every frame when motion is enabled. Drive frames
                // explicitly so a continuously animated Home can reach test idle.
                compose.mainClock.autoAdvance = false
                fun restore(auto: Boolean) {
                    // Reload a saved choice without scheduling a network refresh from the picker.
                    PreferenceManager.setAutoWallpapers(app, auto)
                    runBlocking(Dispatchers.Main) { settings.refreshRestoredHome() }
                    compose.waitUntil(15_000) { settings.launcherSettingsState.value.autoWallpapers == auto }
                    compose.mainClock.advanceTimeBy(64)
                    compose.waitForIdle()
                }
                restore(true)
                compose.waitUntil(10_000) { active.get() >= 1 }
                val enabled = active.get()
                restore(false)
                compose.waitUntil(10_000) { active.get() < enabled }
                assertEquals("Home spatial listeners while enabled", 1, enabled)
                assertEquals("Home spatial listeners while disabled", 0, active.get())
                restore(true)
                compose.waitUntil(10_000) { active.get() == 1 }
            }
            compose.waitUntil(10_000) { active.get() == 0 }
            assertEquals("One registration per enabled session", 2, registrations.get())
        } finally {
            previous.forEach { (key, value) -> PreferenceManager.setString(app, key, value) }
        }
    }
}
