package com.jeerovan.comfer

import android.content.ComponentCallbacks2
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.Assert.assertTrue
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RenderedIconStoreTest {
    @androidx.test.filters.SdkSuppress(minSdkVersion = 30, maxSdkVersion = 30)
    @Suppress("DEPRECATION")
    @Test fun android11FreshInventoryReusesLabelAfterMemoryTrim() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val launcher = context.getSystemService(android.content.pm.LauncherApps::class.java)
        val profile = android.os.Process.myUserHandle()
        val fixture = "comfer.test.label.resources"
        fun settings() = launcher.getActivityList("com.android.settings", profile)
            .minBy { it.componentName.flattenToString() }
        fun appearance() = IconAppearance(context, null, false, PreferenceManager.getThemedColors(context), true)
        try {
            val activity = settings()
            val style = appearance()
            val key = style.key(activity, 0, 32).copy(pkg = fixture)
            val scope = checkNotNull(style.labelScope(activity))
            RenderedIconCache.remove(context, setOf(fixture), null)
            RenderedIconCache.obtain(context, key, 32) { Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888) }
            val label = RenderedIconCache.resolveLabel(context, key, scope, RenderedIconCache.revision, null) {
                activity.label.toString().trim()
            }
            assertTrue(label.isNotBlank())
            instrumentation.runOnMainSync {
                (context.applicationContext as ComferApp).onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            }
            val nextActivity = settings()
            val nextStyle = appearance()
            val nextKey = nextStyle.key(nextActivity, 0, 32).copy(pkg = fixture)
            assertEquals(label, RenderedIconCache.resolveLabel(context, nextKey, nextStyle.labelScope(nextActivity),
                RenderedIconCache.revision, null) { error("Reopened unchanged package resources") })
        } finally {
            RenderedIconCache.remove(context, setOf(fixture), null)
        }
    }

    @Suppress("DEPRECATION")
    @Test fun pressureTrimReleasesIconsWithoutDiscardingVisibleOrPersistedArtwork() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val app = context.applicationContext as ComferApp
        val pkg = "comfer.test.trim.fixture"
        val key = RenderedIconKey(pkg, 0, "trim")
        val rawKey = AppIconCache.Key(pkg, "$pkg/.Main", 0)
        val held = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        suspend fun read() = checkNotNull(RenderedIconCache.obtain(context, key, 64) {
            error("A memory trim must preserve the on-disk icon")
        })
        RenderedIconCache.remove(context, setOf(pkg), null)
        try {
            AppIconCache.getOrLoad(rawKey, context.resources) { BitmapDrawable(context.resources, held) }
            assertSame(held, RenderedIconCache.obtain(context, key, 64) { held })
            instrumentation.runOnMainSync { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
            assertNotNull(AppIconCache.getIcon(rawKey, context.resources))
            assertSame(held, read())

            // ActivityManager rejects BACKGROUND for foreground instrumentation.
            // Confirm actual dispatch independently of either cache.
            val delivered = CountDownLatch(1)
            val observer = object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit
                override fun onLowMemory() = Unit
                override fun onTrimMemory(level: Int) {
                    if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) delivered.countDown()
                }
            }
            app.registerComponentCallbacks(observer)
            try {
                val result = instrumentation.uiAutomation.executeShellCommand(
                    "am send-trim-memory ${context.packageName} RUNNING_CRITICAL")
                val output = ParcelFileDescriptor.AutoCloseInputStream(result).bufferedReader().use { it.readText() }
                assertTrue(output, output.isBlank())
                assertTrue("Android did not deliver trim", delivered.await(3, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
            } finally {
                app.unregisterComponentCallbacks(observer)
            }
            assertTrue("Drawable cache survived trim", AppIconCache.getIcon(rawKey, context.resources) == null)
            val restored = read()
            assertNotSame(held, restored)
            assertEquals(Color.BLUE, held.getPixel(0, 0))
            assertEquals(Color.BLUE, restored.getPixel(0, 0))
            assertSame(restored, read())
            AppIconCache.getOrLoad(rawKey, context.resources) { BitmapDrawable(context.resources, restored) }
            instrumentation.runOnMainSync { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) }
            assertTrue(AppIconCache.getIcon(rawKey, context.resources) == null)
            assertNotSame(restored, read())
            assertEquals(Color.BLUE, restored.getPixel(0, 0))
        } finally {
            AppIconCache.removePackage(pkg, 0)
            RenderedIconCache.remove(context, setOf(pkg), null)
        }
    }

    @Test fun pendingUsageSurvivesCancellationAndPrecedesEvictionWithoutRevivingRemovedIcons() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val pkg = "comfer.test.usage.fixture"
        val key = RenderedIconKey(pkg, 0, "original")
        val other = key.copy(profile = 1)
        suspend fun seed(id: RenderedIconKey) {
            checkNotNull(RenderedIconCache.obtain(context, id, 32) {
                Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            })
        }
        suspend fun hit() = checkNotNull(RenderedIconCache.obtain(context, key, 32) {
            error("Usage accounting must not require new artwork")
        })
        RenderedIconCache.remove(context, setOf(pkg), null)
        try {
            seed(key)
            val file = File(context.cacheDir, "launcher-icons-v1.db")
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                fun age() {
                    db.execSQL("UPDATE icons SET used=0 WHERE pkg=? AND profile=0", arrayOf(pkg))
                    RenderedIconCache.releaseMemory()
                }
                fun used(profile: Int = 0) = db.rawQuery(
                    "SELECT used FROM icons WHERE pkg=? AND profile=?", arrayOf(pkg, profile.toString())
                ).use { if (it.moveToFirst()) it.getLong(0) else null }

                age()
                RenderedIconCache.batchUsage(context) {
                    hit()
                    assertEquals(0L, used())
                    seed(other)
                    assertTrue("Prior disk hit must count before insertion", checkNotNull(used()) > 0)
                }
                val otherTime = used(1)
                age()
                val staged = CompletableDeferred<Unit>()
                val scan = launch {
                    RenderedIconCache.batchUsage(context) {
                        hit()
                        staged.complete(Unit)
                        awaitCancellation()
                    }
                }
                withTimeout(10_000) { staged.await() }
                scan.cancelAndJoin()
                assertTrue("Cancelled scan lost usage", checkNotNull(used()) > 0)
                age()
                hit()
                assertTrue("Standalone read was left buffered", checkNotNull(used()) > 0)
                age()
                RenderedIconCache.batchUsage(context) {
                    hit()
                    RenderedIconCache.remove(context, setOf(pkg), 0)
                }
                assertTrue(used() == null)
                assertEquals(otherTime, used(1))
            }
        } finally {
            RenderedIconCache.remove(context, setOf(pkg), null)
        }
    }

    @Test fun usageWriteFailureKeepsBothIconsAndRetriesAfterTrim() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val pkg = "comfer.test.usage.failure"
        val keys = (0..1).map { RenderedIconKey(pkg, it, "art") }
        RenderedIconCache.remove(context, setOf(pkg), null)
        try {
            for (key in keys) {
                checkNotNull(RenderedIconCache.obtain(context, key, 32) {
                    Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                })
            }
            suspend fun readBoth() {
                RenderedIconCache.releaseMemory()
                RenderedIconCache.batchUsage(context) {
                    for (key in keys) {
                        assertNotNull(RenderedIconCache.obtain(context, key, 32) {
                            error("A timestamp failure must not invalidate cached artwork")
                        })
                    }
                }
            }
            val file = File(context.cacheDir, "launcher-icons-v1.db")
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                fun touched() = db.rawQuery(
                    "SELECT count(*) FROM icons WHERE pkg=? AND used>0", arrayOf(pkg)
                ).use { check(it.moveToFirst()); it.getInt(0) }
                db.execSQL("UPDATE icons SET used=0 WHERE pkg=?", arrayOf(pkg))
                db.execSQL("CREATE TRIGGER fail_fixture_usage BEFORE UPDATE OF used ON icons " +
                    "WHEN OLD.pkg='$pkg' AND OLD.profile=1 BEGIN SELECT RAISE(ABORT, 'fixture'); END")
                try {
                    readBoth()
                    assertEquals("Both touches must roll back", 0, touched())
                } finally {
                    db.execSQL("DROP TRIGGER fail_fixture_usage")
                }
                readBoth()
                assertEquals(2, touched())
            }
        } finally {
            RenderedIconCache.remove(context, setOf(pkg), null)
        }
    }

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
