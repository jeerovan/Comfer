package com.jeerovan.comfer

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.utils.CommonUtil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class WidgetGlassPaletteTest {
    @Test fun widgetHueComesOnlyFromTheLowerHalfAndContrastFollowsTheUpperHalf() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        StartupCoordinator.awaitReady()
        val previous = paletteKeys.associateWith { PreferenceManager.getString(context, it, null) }
        val file = File.createTempFile("split-palette", ".png", context.cacheDir)
        try {
            PreferenceManager.setBoolean(context, PreferenceManager.MONOCHROME, false)
            suspend fun publish(top: Int, bottom: Int, height: Int = 257): WallpaperThemeColors {
                val image = Bitmap.createBitmap(120, height, Bitmap.Config.ARGB_8888)
                image.eraseColor(bottom)
                android.graphics.Canvas(image).drawRect(0f, 0f, 120f, (height / 2).toFloat(),
                    android.graphics.Paint().apply { color = top })
                file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
                CommonUtil.setWallpaperThemedColors(context, file)
                return PreferenceManager.getThemedColors(context)
            }
            val red = 0xfff02030.toInt()
            val blue = 0xff2050e8.toInt()
            val day = publish(0xfffcfcfc.toInt(), blue)
            val night = publish(red, blue)
            assertEquals("Changing only the sky must preserve text hue", day.textFg, night.textFg)
            assertNotEquals(day.widgetBackdrop, night.widgetBackdrop)
            assertTrue(android.graphics.Color.green(requireNotNull(day.widgetBackdrop)) > 240)
            assertTrue(android.graphics.Color.green(requireNotNull(night.widgetBackdrop)) < 50)
            val settings = SettingsUiState(autoWallpapers = true, showThemedText = true,
                widgetGlassEffect = true, themedColors = day)
            assertEquals(androidx.compose.ui.graphics.Color(requireNotNull(day.widgetBackdrop)),
                settings.glassTextBackground)
            assertNull(settings.copy(autoWallpapers = false).glassTextBackground)
            assertNull(settings.copy(monochrome = true).glassTextBackground)
            assertEquals(settings.glassTextBackground, settings.copy(showThemedText = false).glassTextBackground)
            assertNull(settings.copy(widgetGlassEffect = false).glassTextBackground)
            val swapped = publish(blue, red, 256)
            assertTrue(android.graphics.Color.blue(night.textFg) > android.graphics.Color.red(night.textFg))
            assertTrue(android.graphics.Color.red(swapped.textFg) > android.graphics.Color.blue(swapped.textFg))
            assertEquals("Single row", night.textFg, publish(red, blue, 1).textFg)
            assertEquals("Neutral lower half never borrows the sky hue",
                publish(red, -1).textFg, publish(blue, -1).textFg)
        } finally {
            file.delete()
            previous.forEach { (key, value) -> PreferenceManager.setString(context, key, value) }
        }
    }

    private val paletteKeys = listOf(PreferenceManager.WALLPAPER_LIGHT_BG, PreferenceManager.WALLPAPER_LIGHT_FG,
        PreferenceManager.WALLPAPER_DARK_BG, PreferenceManager.WALLPAPER_DARK_FG,
        PreferenceManager.WALLPAPER_TEXT_FG, PreferenceManager.WALLPAPER_TEXT_BG,
        PreferenceManager.WALLPAPER_GLASS_TINT, PreferenceManager.WALLPAPER_WIDGET_BACKDROP,
        PreferenceManager.WALLPAPER_LOCAL_PALETTE, PreferenceManager.MONOCHROME)

    @Test fun existingWallpaperPipelinePublishesTintIncludingBlackAndWhite() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        StartupCoordinator.awaitReady()
        val previous = paletteKeys.associateWith { PreferenceManager.getString(context, it, null) }
        val file = File.createTempFile("glass-palette", ".png", context.cacheDir)
        try {
            PreferenceManager.setBoolean(context, PreferenceManager.MONOCHROME, false)
            val results = mutableListOf<Int>()
            for (color in listOf(0xffaa2020.toInt(), 0xff2040aa.toInt(), 0xff000000.toInt(), 0xffffffff.toInt())) {
                val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(color)
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
                CommonUtil.setWallpaperThemedColors(context, file)
                val tint = requireNotNull(PreferenceManager.getThemedColors(context).glassTint)
                results += tint
                for (shift in listOf(0, 8, 16)) assertEquals("Palette quantization", ((color shr shift) and 255).toDouble(),
                    ((tint shr shift) and 255).toDouble(), 8.0)
            }
            assertEquals("Different wallpapers refresh the cached tint", 4, results.distinct().size)
        } finally {
            file.delete()
            previous.forEach { (key, value) -> PreferenceManager.setString(context, key, value) }
        }
    }
}
