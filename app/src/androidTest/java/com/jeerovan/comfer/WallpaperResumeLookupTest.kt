package com.jeerovan.comfer

import android.app.Application
import android.content.pm.PackageManager
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class WallpaperResumeLookupTest {
    @Test fun onlyPendingWallpaperAsksAndroidForTheHomeOwner() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ComferApp>()
        check(app.packageName.endsWith(".notificationtest"))
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val lookups = AtomicInteger()
        val queriedOnMain = AtomicBoolean()
        val observed = object : Application() {
            init { attachBaseContext(app) }

            override fun getPackageManager(): PackageManager {
                lookups.incrementAndGet()
                if (Looper.myLooper() == Looper.getMainLooper()) queriedOnMain.set(true)
                return app.packageManager
            }
        }
        val desired = app.filesDir.resolve("resume-lookup.jpg").absolutePath
        val keys = listOf(PreferenceManager.MONOCHROME, PreferenceManager.BATTERY_SAVER_MODE,
            PreferenceManager.PREF_BACKGROUND_IMAGE, PreferenceManager.APPLIED_WALLPAPER_IMAGE)
        val saved = keys.associateWith { PreferenceManager.getString(app, it, null) }
        // Hold unrelated startup wallpaper work out of this controlled preference sequence.
        withTimeout(30_000) {
            WallpaperWorkCoordinator.runExclusive {
                val model = withContext(Dispatchers.Main) { MainViewModel(observed) }
                suspend fun resumeWith(path: String?, applied: String?, expectedLookups: Int) {
                    PreferenceManager.setString(app, PreferenceManager.PREF_BACKGROUND_IMAGE, path)
                    PreferenceManager.setAppliedWallpaperImage(app, applied)
                    lookups.set(0)
                    val completion = withContext(Dispatchers.Main) { model.reloadImagePath() }
                    completion.join()
                    assertFalse(completion.isCancelled)
                    assertEquals("Home-owner queries for desired=$path applied=$applied", expectedLookups, lookups.get())
                    assertEquals(applied, PreferenceManager.getAppliedWallpaperImage(app))
                }
                try {
                    PreferenceManager.setMonochrome(app, false)
                    PreferenceManager.setBatterySaver(app, false)
                    resumeWith(desired, desired, 0)
                    assertEquals(desired, model.uiState.value.imagePath)
                    resumeWith(null, desired, 0)
                    // The isolated package genuinely lacks the Home role. Keep this path pending.
                    resumeWith(desired, null, 1)
                    assertFalse(queriedOnMain.get())
                } finally {
                    model.viewModelScope.coroutineContext.job.cancelAndJoin()
                    saved.forEach { (key, value) -> PreferenceManager.setString(app, key, value) }
                }
            }
        }
    }
}
