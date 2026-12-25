package com.jeerovan.comfer

import android.content.pm.LauncherApps
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PrimaryIconLoadingTest {
    private fun await(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (!ready()) {
            assertTrue(message, SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(40)
        }
    }

    @Test fun cachedReadsProceedWhileCpuWorkersAreBusy() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppInfoViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppInfoViewModel::class.java] }
            await("Home did not finish loading") {
                model.uiState.value.primaryApps.isNotEmpty() && PerformanceTrace.appRefreshStats().active == 0
            }
            val before = model.uiState.value
            // Folder previews legitimately need CPU work after their member icons load.
            val hasPreview = (before.quickApps + before.primaryApps).any { it.packageName in before.folders }
            RenderedIconCache.releaseMemory()
            val hits = RenderedIconCache.diskHits.get()
            val renders = RenderedIconCache.renders.get()
            val previous = PerformanceTrace.appRefreshStats().total
            fun finished() = PerformanceTrace.appRefreshStats().let { it.total > previous && it.active == 0 }
            val workers = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
            val entered = CountDownLatch(workers)
            val release = CountDownLatch(1)
            // Hold the CPU permits without burning CPU or blocking Android's main thread.
            val jobs = List(workers) {
                launch(Dispatchers.Default) {
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
            }
            try {
                assertTrue("CPU fixture did not start", entered.await(5, TimeUnit.SECONDS))
                val start = SystemClock.elapsedRealtime()
                model.reloadList()
                while (!finished() && SystemClock.elapsedRealtime() - start < 5_000) {
                    if (hasPreview && RenderedIconCache.diskHits.get() > hits) break
                    SystemClock.sleep(20)
                }
                val elapsed = SystemClock.elapsedRealtime() - start
                val reads = RenderedIconCache.diskHits.get() - hits
                val stats = PerformanceTrace.appRefreshStats()
                val report = "workers=$workers hits=$reads elapsedMs=$elapsed finished=${finished()} " +
                    "started=${stats.total > previous} preview=$hasPreview"
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("cacheEvidence", report)
                })
                assertTrue(report, stats.total > previous && elapsed <= 5_000)
                assertTrue(report, if (hasPreview) reads > 0 else finished() && reads >= 8)
            } finally {
                release.countDown()
                jobs.joinAll()
            }
            await("Refresh did not finish after CPU release", ::finished)
            assertTrue(RenderedIconCache.diskHits.get() - hits >= 8)
            assertEquals(renders, RenderedIconCache.renders.get())
            val after = model.uiState.value
            assertEquals(before.quickApps.map { it.packageName }, after.quickApps.map { it.packageName })
            assertEquals(before.primaryApps.map { it.packageName }, after.primaryApps.map { it.packageName })
            assertEquals(before.restApps.map { it.packageName }, after.restApps.map { it.packageName })
            assertEquals(before.folderApps.mapValues { it.value.map { app -> app.packageName } },
                after.folderApps.mapValues { it.value.map { app -> app.packageName } })
        }
    }

    @Test fun agedDiskHitsRefreshUsageInBatchesWithoutRerendering() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppInfoViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppInfoViewModel::class.java] }
            await("Home did not finish loading") {
                model.uiState.value.primaryApps.isNotEmpty() && PerformanceTrace.appRefreshStats().active == 0
            }
            val before = model.uiState.value
            val file = File(context.cacheDir, "launcher-icons-v1.db")
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { observer ->
                // Simulate a cold cache after an hour without changing artwork or the device clock.
                observer.execSQL("UPDATE icons SET used=0")
                fun stale() = observer.rawQuery("SELECT count(*) FROM icons WHERE used=0", null).use {
                    check(it.moveToFirst())
                    it.getInt(0)
                }
                val rows = stale()
                assertTrue("Need a populated isolated cache", rows >= 8)
                RenderedIconCache.releaseMemory()
                val renders = RenderedIconCache.renders.get()
                val hits = RenderedIconCache.diskHits.get()
                val previous = PerformanceTrace.appRefreshStats().total
                val visible = mutableSetOf(rows)
                model.reloadList()
                // A separate connection can see only committed updates. Sampling can miss
                // commits, so this detects excessive intermediate states, not exact timings.
                val deadline = SystemClock.elapsedRealtime() + 60_000
                while (true) {
                    visible += stale()
                    val stats = PerformanceTrace.appRefreshStats()
                    if (stats.total > previous && stats.active == 0) break
                    check(SystemClock.elapsedRealtime() < deadline) { "Refresh did not finish" }
                    SystemClock.sleep(2)
                }
                val remaining = stale()
                visible += remaining
                val updated = rows - remaining
                assertEquals(renders, RenderedIconCache.renders.get())
                assertEquals(updated.toLong(), RenderedIconCache.diskHits.get() - hits)
                assertTrue("Too few aged hits to exercise batching", updated >= 8)
                val after = model.uiState.value
                assertEquals(before.primaryApps.map { it.packageName }, after.primaryApps.map { it.packageName })
                assertEquals(before.quickApps.map { it.packageName }, after.quickApps.map { it.packageName })
                val report = "aged hits=$updated visible changes=${visible.size - 1}"
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("usageEvidence", report)
                })
                assertTrue(report, visible.size - 1 <= (updated + 31) / 32)
            }
        }
    }

    @Test fun refreshingPrimaryUsesResidentArtworkAndKeepsPlacementOrder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppInfoViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppInfoViewModel::class.java] }
            await("Home did not finish loading") {
                model.uiState.value.primaryApps.isNotEmpty() && PerformanceTrace.appRefreshStats().active == 0
            }
            assumeTrue(PreferenceManager.getIconPack(context) == null)
            val initial = model.uiState.value
            val quickMembers = initial.quickApps.flatMap { initial.folderApps[it.packageName] ?: listOf(it) }
            val quickPackages = quickMembers.map { it.packageName }.toSet()
            val direct = initial.primaryApps.filter { it.componentName != null && it.packageName !in quickPackages }
            assumeTrue("Requires a populated drawer", direct.size >= 4)
            val target = direct.last()
            val launcher = context.getSystemService(LauncherApps::class.java)
            fun key(app: AppInfo): AppIconCache.Key {
                val info = launcher.getActivityList(app.packageName, app.user).first { it.componentName == app.componentName }
                return AppIconCache.Key.from(info)
            }

            // Each seeded ColorDrawable costs one KiB. Fill the remaining 8 MiB
            // budget to within one bitmap row so the next ordinary miss evicts the target.
            val availableKib = 8 * 1024 - 1 - quickPackages.size
            val bitmap = Bitmap.createBitmap(1024, availableKib / 4, Bitmap.Config.ARGB_8888)
            try {
                kotlinx.coroutines.runBlocking { RenderedIconCache.remove(context, setOf(target.packageName), target.user?.hashCode()) }
                AppIconCache.clearCache()
                val targetKey = key(target)
                AppIconCache.getOrLoad(targetKey, context.resources) { ColorDrawable(Color.MAGENTA) }
                quickMembers.filter { it.componentName != null }.forEach { app ->
                    AppIconCache.getOrLoad(key(app), context.resources) { ColorDrawable(Color.BLUE) }
                }
                val filler = targetKey.copy(packageName = "fixture.pressure")
                AppIconCache.getOrLoad(filler, context.resources) { BitmapDrawable(context.resources, bitmap) }
                val previous = PerformanceTrace.appRefreshStats().total
                model.reloadList()
                await("Requested inventory refresh did not complete") {
                    PerformanceTrace.appRefreshStats().let { it.total > previous && it.active == 0 }
                }
                val primary = model.uiState.value.primaryApps
                assertEquals(initial.primaryApps.map { it.packageName }, primary.map { it.packageName })
                val refreshed = primary.single { it.packageName == target.packageName }
                assertEquals(target.label, refreshed.label)
                val artwork = (refreshed.icon as BitmapDrawable).bitmap
                assertEquals("Cached Primary artwork was discarded during the scan", Color.MAGENTA,
                    artwork.getPixel(artwork.width / 2, artwork.height / 2))
            } finally {
                AppIconCache.clearCache()
                kotlinx.coroutines.runBlocking { RenderedIconCache.remove(context, quickPackages + target.packageName, null) }
                bitmap.recycle()
            }
        }
    }
}
