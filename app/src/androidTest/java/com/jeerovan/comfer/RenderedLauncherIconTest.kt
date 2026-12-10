package com.jeerovan.comfer

import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class RenderedLauncherIconTest {
    @Test fun homePublishesSizedDisplayArtworkBeforeTheDrawerOpens() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppInfoViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppInfoViewModel::class.java] }
            val start = SystemClock.elapsedRealtime()
            val end = start + 60000
            while (model.uiState.value.primaryApps.isEmpty()) {
                assertTrue("Home did not publish Primary", SystemClock.elapsedRealtime() < end)
                SystemClock.sleep(40)
            }
            val app = model.uiState.value.primaryApps.first { it.componentName != null }
            val art = (app.foreground as? BitmapDrawable)?.bitmap
            assertTrue("Home must supply a ready-to-display bitmap without a separate background", art != null && app.background == null && app.scale == 1f)
            val pixels = (PreferenceManager.getIconSize(context) + 30) * context.resources.displayMetrics.density
            assertTrue("Drawer artwork must cover the enlarged icon", art!!.width >= pixels.coerceAtMost(512f))
            assertTrue("Drawer artwork exceeds its display size bucket", art.width < pixels + 32)
            assertEquals(art.width, art.height)
            assertTrue(app.label.isNotBlank())
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("iconEvidence", "pid=${android.os.Process.myPid()} primary=${model.uiState.value.primaryApps.size} " +
                    "edge=${art.width} diskHits=${RenderedIconCache.diskHits.get()} renders=${RenderedIconCache.renders.get()} " +
                    "waitAfterLaunchMs=${SystemClock.elapsedRealtime() - start}")
            })
        }
    }

    @Test fun publishedLauncherLabelsMatchTheCurrentActivityInItsProfile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val launcher = context.getSystemService(android.content.pm.LauncherApps::class.java)
        val users = context.getSystemService(android.os.UserManager::class.java)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppInfoViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppInfoViewModel::class.java] }
            val deadline = SystemClock.elapsedRealtime() + 60_000
            while (model.uiState.value.primaryApps.isEmpty() || PerformanceTrace.appRefreshStats().active != 0) {
                assertTrue("Home did not publish its inventory", SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(50)
            }
            val state = model.uiState.value
            val apps = (state.quickApps + state.primaryApps + state.restApps + state.folderApps.values.flatten())
                .filter { it.componentName != null }.distinctBy { it.componentName to it.user }
            val expected = users.userProfiles.flatMap { launcher.getActivityList(null, it) }
                .associateBy { it.componentName to it.user }
            assertTrue(apps.isNotEmpty())
            for (app in apps) {
                val activity = expected.getValue(app.componentName to app.user)
                assertEquals(activity.label.toString().trim(), app.label)
            }
        }
    }

    @Test fun renderingPreservesLayerColorsAndScaleWithoutMutatingBounds() {
        val bg = android.graphics.drawable.ColorDrawable(android.graphics.Color.BLUE)
        val fg = android.graphics.drawable.ColorDrawable(android.graphics.Color.RED)
        fg.setBounds(1, 2, 3, 4)
        val model = AppInfo(bg, fg, "example", 0.5f, "example", fg, null, null)
        val bitmap = model.renderIcon(96)
        assertEquals(android.graphics.Color.BLUE, bitmap.getPixel(5, 5))
        assertEquals(android.graphics.Color.RED, bitmap.getPixel(48, 48))
        assertEquals(android.graphics.Rect(1, 2, 3, 4), fg.bounds)
    }
}
