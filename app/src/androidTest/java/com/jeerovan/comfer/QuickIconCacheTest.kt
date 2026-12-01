package com.jeerovan.comfer

import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class QuickIconCacheTest {
    @Test fun visibleQuickIconSurvivesDrawerCachePressureOnAndroid11() {
        assumeTrue(Build.VERSION.SDK_INT == Build.VERSION_CODES.R)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppInfoViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppInfoViewModel::class.java] }
            val deadline = SystemClock.elapsedRealtime() + 60_000
            while (model.uiState.value.quickApps.isEmpty() || PerformanceTrace.appRefreshStats().active != 0) {
                assertTrue("Quick apps did not finish loading", SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(50)
            }
            val quick = model.uiState.value.quickApps.first { it.componentName != null && it.user == Process.myUserHandle() }
            val activity = context.getSystemService(LauncherApps::class.java)
                .getActivityList(quick.packageName, quick.user).first { it.componentName == quick.componentName }
            val key = AppIconCache.Key.from(activity)
            val allocation = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            try {
                // Home selected the protected keys. Give this entry a known, small cost
                // so the check does not depend on the handset vendor's artwork.
                AppIconCache.clearCache()
                AppIconCache.getOrLoad(key, context.resources) { ColorDrawable(Color.RED) }
                repeat(10) { index ->
                    val other = key.copy(packageName = "fixture.drawer.$index")
                    AppIconCache.getOrLoad(other, context.resources) { BitmapDrawable(context.resources, allocation) }
                }
                assertNotNull("Drawer loads evicted the visible Quick icon", AppIconCache.getIcon(key, context.resources))
            } finally {
                AppIconCache.clearCache()
                allocation.recycle()
            }
        }
    }

    @Test fun configurationAndPackageInvalidationPreventReusingObsoleteArt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resources = context.resources
        val key = AppIconCache.Key("fixture.quick", "fixture.quick/Home", 0)
        AppIconCache.clearCache()
        AppIconCache.preferQuick(listOf(key))
        try {
            AppIconCache.getOrLoad(key, resources) { ColorDrawable(Color.RED) }
            val changed = Configuration(resources.configuration).apply { densityDpi += 40 }
            val different = context.createConfigurationContext(changed).resources
            val refreshed = AppIconCache.getOrLoad(key, different) { ColorDrawable(Color.BLUE) }
            assertEquals(Color.BLUE, (refreshed as ColorDrawable).color)

            val otherProfile = key.copy(userHash = 12)
            AppIconCache.getOrLoad(otherProfile, different) { ColorDrawable(Color.YELLOW) }
            AppIconCache.removePackage(key.packageName, key.userHash)
            AppIconCache.getOrLoad(key, different) {
                // An update delivered during the framework lookup makes its result obsolete.
                AppIconCache.removePackage(key.packageName, key.userHash)
                ColorDrawable(Color.RED)
            }
            assertNull(AppIconCache.getIcon(key, different))
            assertEquals(Color.YELLOW, (AppIconCache.getIcon(otherProfile, different) as ColorDrawable).color)
            val next = AppIconCache.getOrLoad(key, different) { ColorDrawable(Color.GREEN) }
            assertEquals(Color.GREEN, (next as ColorDrawable).color)
        } finally {
            AppIconCache.preferQuick(emptyList())
            AppIconCache.clearCache()
        }
    }

    @Test fun oversizedDrawerIconDoesNotEvictQuickOrSmallerDrawerEntries() {
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val quick = AppIconCache.Key("fixture.quick", "fixture.quick/Home", 0)
        val regular = quick.copy(packageName = "fixture.drawer")
        val huge = quick.copy(packageName = "fixture.large")
        val allocation = Bitmap.createBitmap(1536, 1536, Bitmap.Config.ARGB_8888)
        AppIconCache.clearCache()
        AppIconCache.preferQuick(listOf(quick))
        try {
            AppIconCache.getOrLoad(quick, resources) { ColorDrawable(Color.RED) }
            AppIconCache.getOrLoad(regular, resources) { ColorDrawable(Color.BLUE) }
            AppIconCache.getOrLoad(huge, resources) { BitmapDrawable(resources, allocation) }
            assertNull(AppIconCache.getIcon(huge, resources))
            assertNotNull(AppIconCache.getIcon(quick, resources))
            assertNotNull(AppIconCache.getIcon(regular, resources))
        } finally {
            AppIconCache.preferQuick(emptyList())
            AppIconCache.clearCache()
            allocation.recycle()
        }
    }
}
