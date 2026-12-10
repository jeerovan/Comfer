package com.jeerovan.comfer

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertTrue
import java.io.File

class RenderedIconStoreTest {
    @Test fun onDiskAppearanceIsProfileScopedAndDamagedArtworkCanBeRebuilt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val pkg = "comfer.test.cache.fixture"
        val personal = RenderedIconKey(pkg, 0, "default")
        val work = personal.copy(profile = 10)
        val themed = personal.copy(signature = "themed")
        val edge = 64
        suspend fun read(key: RenderedIconKey, expected: Int, generate: Boolean) {
            val image = RenderedIconCache.obtain(context, key, edge) {
                check(generate) { "Lost valid cached artwork" }
                Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888).also { it.eraseColor(expected) }
            }
            assertEquals(expected, requireNotNull(image).getPixel(0, 0))
        }

        RenderedIconCache.remove(context, setOf(pkg), null)
        try {
            read(personal, Color.BLUE, true)
            read(work, Color.RED, true)
            read(themed, Color.GREEN, true)
            RenderedIconCache.releaseMemory()
            read(work, Color.RED, false)
            read(themed, Color.GREEN, false)

            // A damaged disposable thumbnail should cost one new render.
            val file = File(context.cacheDir, "launcher-icons-v1.db")
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("UPDATE icons SET art=? WHERE pkg=? AND profile=?",
                    arrayOf(byteArrayOf(0, 1, 2), pkg, themed.profile))
            }
            RenderedIconCache.releaseMemory()
            read(themed, Color.YELLOW, true)
            RenderedIconCache.releaseMemory()
            read(themed, Color.YELLOW, false)
            RenderedIconCache.remove(context, setOf(pkg), personal.profile)
            read(work, Color.RED, false)
        } finally {
            RenderedIconCache.remove(context, setOf(pkg), null)
        }
    }

    @Test fun matchingArtworkReusesOnlyTheLabelForItsCurrentResourceScope() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val pkg = "comfer.test.label.scope"
        val key = RenderedIconKey(pkg, 0, "asset")
        suspend fun label(scope: String?, read: () -> String) =
            RenderedIconCache.resolveLabel(context, key, scope, RenderedIconCache.revision, null) { read() }
        try {
            RenderedIconCache.obtain(context, key, 32) { Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888) }
            assertEquals("Clock", label("en") { "Clock" })
            RenderedIconCache.releaseMemory()
            assertEquals("Clock", label("en") { error("Unexpected package resource read") })
            assertEquals("Horloge", label("fr") { "Horloge" })
            assertEquals("Current profile label", label(null) { "Current profile label" })
            assertEquals("Long label".repeat(130), label("large") { "Long label".repeat(130) })
            assertEquals("Fresh", label("large") { "Fresh" })
        } finally {
            RenderedIconCache.remove(context, setOf(pkg), null)
        }
    }

    @Test fun packageInvalidationPreventsAnOlderLabelReadFromRepopulatingTheRow() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val pkg = "comfer.test.label.invalidation"
        val key = RenderedIconKey(pkg, 0, "asset")
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        suspend fun prepare() {
            RenderedIconCache.obtain(context, key, 32) { Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888) }
        }
        try {
            prepare()
            val older = async {
                RenderedIconCache.resolveLabel(context, key, "en", RenderedIconCache.revision, null) {
                    started.complete(Unit)
                    resume.await()
                    "Old"
                }
            }
            started.await()
            RenderedIconCache.remove(context, setOf(pkg), null)
            prepare()
            resume.complete(Unit)
            older.await()
            assertEquals("Renamed", RenderedIconCache.resolveLabel(context, key, "en", RenderedIconCache.revision, null) { "Renamed" })
        } finally {
            resume.complete(Unit)
            RenderedIconCache.remove(context, setOf(pkg), null)
        }
    }

    @Test fun changingThemedIconsRefreshesHomeAndRestoresTheOriginalArtwork() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val monochrome = PreferenceManager.getMonochrome(context)
        val themed = PreferenceManager.getThemedIcons(context)
        fun await(label: String, condition: () -> Boolean) {
            val until = SystemClock.elapsedRealtime() + 60_000
            while (!condition()) {
                assertTrue(label, SystemClock.elapsedRealtime() < until)
                SystemClock.sleep(50)
            }
        }
        try {
            // The icon-theme switch takes effect only with a Comfer wallpaper mode.
            PreferenceManager.setMonochrome(context, true)
            PreferenceManager.setThemedIcons(context, false)
            ActivityScenario.launch(MainActivity::class.java).use { home ->
                lateinit var model: AppInfoViewModel
                lateinit var settings: SettingsViewModel
                home.onActivity {
                    val provider = ViewModelProvider(it)
                    model = provider[AppInfoViewModel::class.java]
                    settings = provider[SettingsViewModel::class.java]
                }
                fun artwork() = model.uiState.value.primaryApps.take(8).associate { app ->
                    app.packageName to (app.foreground as BitmapDrawable).bitmap
                }
                await("Initial Primary artwork") { model.uiState.value.primaryApps.isNotEmpty() }
                val original = artwork()
                home.onActivity { settings.setThemedIcons(true) }
                await("Home did not recolor its icons") {
                    val current = artwork()
                    current.keys == original.keys && original.any { (pkg, old) -> !old.sameAs(current[pkg]) }
                }
                home.onActivity { settings.setThemedIcons(false) }
                await("Home did not restore the default artwork") {
                    val current = artwork()
                    current.keys == original.keys && original.all { (pkg, old) -> old.sameAs(current[pkg]) }
                }
            }
        } finally {
            PreferenceManager.setThemedIcons(context, themed)
            PreferenceManager.setMonochrome(context, monochrome)
        }
    }
}
