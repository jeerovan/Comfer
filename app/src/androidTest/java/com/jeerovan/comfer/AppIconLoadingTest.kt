package com.jeerovan.comfer

import android.content.pm.LauncherApps
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class AppIconLoadingTest {
    @Test fun savedGesturePackageResolvesTheSameLauncherActivity() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val user = Process.myUserHandle()
        val target = "com.android.settings"
        val inventory = context.getSystemService(LauncherApps::class.java).getActivityList(null, user)
        val expected = inventory.first { it.componentName.packageName == target }

        val app = requireNotNull(mapPackageNameToAppInfo(context, target))
        assertEquals(expected.componentName, app.componentName)
        assertEquals(user, app.user)
        assertEquals(expected.label.toString().trim(), app.label)
        assertNotNull(app.icon)
        assertNull(mapPackageNameToAppInfo(context, "com.jeerovan.comfer.missing.gesture.target"))
        val runnerPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        val runnerEntry = inventory.firstOrNull { it.componentName.packageName == runnerPackage }
        assertEquals(runnerEntry?.componentName, mapPackageNameToAppInfo(context, runnerPackage)?.componentName)
        assertNull(mapPackageNameToAppInfo(context, ""))
        assertNull(mapPackageNameToAppInfo(context, null))
    }

    @Test fun savedGestureKeepsFirstActivityOfAMultiActivityPackage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val user = Process.myUserHandle()
        val inventory = context.getSystemService(LauncherApps::class.java).getActivityList(null, user)
        val multiActivityPackages = inventory.groupBy { it.componentName.packageName }
            .filterValues { it.size > 1 }
        assumeTrue("Requires a package with multiple launcher activities", multiActivityPackages.isNotEmpty())
        for ((packageName, activities) in multiActivityPackages) {
            val app = requireNotNull(mapPackageNameToAppInfo(context, packageName))
            assertEquals(activities.first().componentName, app.componentName)
            assertEquals(user, app.user)
        }
    }

    @Test fun repeatedColdLoadsOfInstalledAppIconsRetainLabelsAndDrawables() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val activities = launcherApps.getActivityList(null, Process.myUserHandle())
        assertTrue("Installed launcher activities are required", activities.isNotEmpty())
        val colors = WallpaperThemeColors(-1, -16777216, -16777216, -1, -1, -16777216)
        repeat(3) {
            AppIconCache.clearCache()
            activities.chunked(4).forEach { batch ->
                val loaded = batch.map { activity ->
                    async {
                        activity to getAppInfo(context, activity, false, colors, true, null)
                    }
                }.awaitAll()
                loaded.forEach { (activity, app) ->
                    assertNotNull("Icon load failed for ${activity.componentName}", app)
                    assertNotNull(app!!.icon)
                    assertTrue("Missing app label", app.label.isNotBlank())
                    assertEquals(activity.componentName, app.componentName)
                    assertEquals(activity.user, app.user)
                }
            }
        }
    }
}
