package com.jeerovan.comfer

import android.app.WallpaperManager
import android.graphics.Bitmap
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.jeerovan.comfer.spatial.sha256
import com.jeerovan.comfer.utils.CommonUtil
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackgroundPaletteTest {
    private fun withLocalPhoto(checkPhoto: suspend (ComferApp, File) -> Unit) = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ComferApp>()
        check(app.packageName.endsWith(".notificationtest"))
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val update = PreferenceKeys.WALLPAPER_UPDATE
        val originalEvent = app.dataStore.data.first()
        val commands = listOf(PreferenceKeys.WALLPAPER_CHANGE, PreferenceKeys.WALLPAPER_RESET)
        val previous = WallpaperWorkCoordinator.runExclusive { PreferenceManager.snapshotForBackup() }
        val image = File.createTempFile("palette-test-", ".png", app.cacheDir)
        var owned: File? = null
        try {
            // Isolate pending manual actions from unrelated test sessions, then restore them.
            app.dataStore.edit { prefs -> commands.forEach { prefs.remove(it) } }
            val bitmap = Bitmap.createBitmap(96, 128, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(0xff2467bd.toInt())
                image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            val local = File(app.filesDir, "local-${sha256(image)}.image")
            if (!local.exists()) owned = image.copyTo(local)
            WallpaperWorkCoordinator.runExclusive {
                // A local folder does not supply cloud ImageData. Keep system wallpaper untouched.
                PreferenceManager.setAutoWallpapers(app, false)
                PreferenceManager.setBatterySaver(app, false)
                PreferenceManager.setMonochrome(app, false)
                PreferenceManager.clear(app, PreferenceManager.KEY_IMAGE_DATA)
                PreferenceManager.setBackgroundImagePath(app, local.absolutePath)
                PreferenceManager.setAppliedWallpaperImage(app, local.absolutePath)
                CommonUtil.setWallpaperThemedColors(app, local)
            }
            checkPhoto(app, local)
        } finally {
            WallpaperWorkCoordinator.runExclusive {
                for (key in with(PreferenceManager) {
                    listOf(AUTO_WALLPAPER, BATTERY_SAVER_MODE, MONOCHROME, KEY_IMAGE_DATA,
                        PREF_BACKGROUND_IMAGE, APPLIED_WALLPAPER_IMAGE, WALLPAPER_SET, WALLPAPER_LOCAL_PALETTE,
                        WALLPAPER_LIGHT_BG, WALLPAPER_LIGHT_FG, WALLPAPER_DARK_BG, WALLPAPER_DARK_FG,
                        WALLPAPER_TEXT_FG, WALLPAPER_TEXT_BG, WALLPAPER_WIDGET_BACKDROP, WALLPAPER_GLASS_TINT)
                }) {
                    if (PreferenceManager.getString(app, key, null) != previous[key]) {
                        PreferenceManager.setString(app, key, previous[key])
                    }
                }
                app.dataStore.edit { prefs ->
                    for (key in commands + update) {
                        originalEvent[key]?.let { prefs[key] = it } ?: prefs.remove(key)
                    }
                }
                owned?.delete()
                image.delete()
            }
        }
    }

    private suspend fun openHome(app: ComferApp, local: File) {
        val model = withContext(Dispatchers.Main) { MainViewModel(app) }
        try {
            withTimeout(15_000) { model.uiState.first { it.imagePath == local.absolutePath } }
            assertEquals(local.absolutePath, PreferenceManager.getAppliedWallpaperImage(app))
        } finally {
            model.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun reopeningHomeWithAnUnchangedLocalImageDoesNotPublishAnotherPalette() = withLocalPhoto { app, local ->
        val update = PreferenceKeys.WALLPAPER_UPDATE
        val published = requireNotNull(app.dataStore.data.first()[update])
        openHome(app, local)
        assertEquals("Unchanged local wallpaper published another update",
            published, app.dataStore.data.first()[update])
        val key = stringPreferencesKey(PreferenceManager.WALLPAPER_LOCAL_PALETTE)
        try {
            withTimeout(10_000) { app.settingsDataStore.data.first { it[key] == local.name } }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            val stored = app.settingsDataStore.data.first()[key]
            val current = PreferenceManager.getString(app, PreferenceManager.WALLPAPER_LOCAL_PALETTE, null)
            throw AssertionError("Local palette persisted=${stored != null} current=${current == local.name} " +
                "match=${stored == current} file=${local.isFile}", timeout)
        }
    }

    @Test fun homeStillFinishesPendingApplyWithoutRepublishingColors() = withLocalPhoto { app, local ->
        // The isolated launcher completes the pipeline without owning the system wallpaper.
        check(!CommonUtil.isDefaultLauncher(app))
        val wallpaper = WallpaperManager.getInstance(app)
        val systemId = wallpaper.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
        val published = app.dataStore.data.first()[PreferenceKeys.WALLPAPER_UPDATE]
        PreferenceManager.setAppliedWallpaperImage(app, null)
        PreferenceManager.setWallpaperApplied(app, false)
        val completed = stringPreferencesKey(PreferenceManager.WALLPAPER_SET)
        withTimeout(10_000) { app.settingsDataStore.data.first { it[completed] == "false" } }
        ActivityScenario.launch(MainActivity::class.java).use {
            withTimeout(20_000) { app.settingsDataStore.data.first { it[completed] == "true" } }
            assertEquals(published, app.dataStore.data.first()[PreferenceKeys.WALLPAPER_UPDATE])
            assertEquals(local.absolutePath, PreferenceManager.getBackgroundImagePath(app))
            assertNull(PreferenceManager.getAppliedWallpaperImage(app))
            assertEquals(systemId, wallpaper.getWallpaperId(WallpaperManager.FLAG_SYSTEM))
        }
    }

    @Test fun incompletePaletteIsRepairedAndThenReused() = withLocalPhoto { app, local ->
        val backdrop = PreferenceManager.WALLPAPER_WIDGET_BACKDROP
        val original = requireNotNull(PreferenceManager.getString(app, backdrop, null))
        PreferenceManager.clear(app, backdrop)
        openHome(app, local)
        assertEquals(original, PreferenceManager.getString(app, backdrop, null))
        val repaired = app.dataStore.data.first()[PreferenceKeys.WALLPAPER_UPDATE]
        openHome(app, local)
        assertEquals(repaired, app.dataStore.data.first()[PreferenceKeys.WALLPAPER_UPDATE])
    }

    @Test fun oldOrMismatchedPaletteCannotSupplyColorsForAnotherPhoto() = withLocalPhoto { app, local ->
        val key = PreferenceManager.WALLPAPER_LOCAL_PALETTE
        val tint = PreferenceManager.WALLPAPER_GLASS_TINT
        val correct = requireNotNull(PreferenceManager.getString(app, tint, null))
        assertNotEquals("0", correct)
        for (origin in listOf(null, "local-" + "0".repeat(64) + ".image")) {
            PreferenceManager.setString(app, key, origin)
            PreferenceManager.setString(app, tint, "0")
            openHome(app, local)
            assertEquals(correct, PreferenceManager.getString(app, tint, null))
            assertEquals(local.name, PreferenceManager.getString(app, key, null))
        }
    }

    @Test fun aReplaceableFileInvalidatesThePreviousLocalIdentity() = withLocalPhoto { app, local ->
        val other = File.createTempFile("local-", ".image", app.filesDir)
        try {
            local.copyTo(other, overwrite = true)
            WallpaperWorkCoordinator.runExclusive { CommonUtil.setWallpaperThemedColors(app, other) }
            assertNull(PreferenceManager.getString(app, PreferenceManager.WALLPAPER_LOCAL_PALETTE, null))
        } finally {
            other.delete()
        }
    }
}
