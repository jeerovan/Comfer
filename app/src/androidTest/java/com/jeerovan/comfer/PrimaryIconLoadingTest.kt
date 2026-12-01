package com.jeerovan.comfer

import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PrimaryIconLoadingTest {
    private fun await(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (!ready()) {
            assertTrue(message, SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(40)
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
